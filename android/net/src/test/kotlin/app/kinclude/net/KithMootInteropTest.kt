package app.kinclude.net

import app.kinclude.core.Household
import app.kinclude.core.LocalSigner
import app.kinclude.core.MemoryStore
import app.kinclude.core.Role
import dev.forgesworn.kithmoot.crypto.Entropy
import dev.forgesworn.kithmoot.crypto.Schnorr
import dev.forgesworn.kithmoot.crypto.toHex
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Kinclude against the real KithMoot: its own agent (`kithmoot-agent`,
 * built from a KithMoot checkout named by `KITHMOOT_DIR`), over real
 * sockets to test/ws-relay.mjs. Skipped when there is no checkout.
 *
 * - A Kinclude phone joins a room KithMoot made, from its link, and the
 *   two talk.
 * - An adult approved into a family room joins it from the KithMoot app's
 *   link, and the two talk.
 * - A bot that proves whose it is shows as theirs.
 */
class KithMootInteropTest {
    private var relay: Process? = null
    private val agents = ArrayList<Agent>()
    private val port = 20000 + (Math.random() * 1000).toInt()
    private val url = "ws://localhost:$port"
    private val root = File(System.getProperty("kinclude.root") ?: "../..")
    private val kithmoot = System.getenv("KITHMOOT_DIR")?.let(::File)
    private val work = kotlin.io.path.createTempDirectory("kithmoot-interop").toFile()

    @Before fun start() {
        assumeTrue("set KITHMOOT_DIR to a built KithMoot checkout", kithmoot != null && File(kithmoot, "dist/src/node/cli.js").isFile)
        val script = File(root, "test/ws-relay.mjs")
        assumeTrue("needs npm ci at the repository root", File(root, "node_modules/ws").isDirectory)
        relay = ProcessBuilder("node", script.absolutePath, port.toString()).directory(root).redirectErrorStream(true).start()
        repeat(100) {
            if (runCatching { Socket("127.0.0.1", port).close() }.isSuccess) return
            Thread.sleep(50)
        }
        error("relay did not start")
    }

    @After fun stop() { agents.forEach { it.stop() }; relay?.destroy(); work.deleteRecursively() }

    /** One kithmoot-agent with the stdio brain: JSON lines out, commands in. */
    inner class Agent(vararg args: String) {
        val lines = CopyOnWriteArrayList<JsonObject>()
        private val p = ProcessBuilder(listOf("node", File(kithmoot, "bin/kithmoot-agent.mjs").absolutePath) + args.toList())
            .directory(work).redirectError(File(work, "agent-${agents.size}.err")).start()
        init {
            Thread {
                p.inputStream.bufferedReader().forEachLine { line ->
                    runCatching { lines += Json.parseToJsonElement(line).jsonObject }
                }
            }.apply { isDaemon = true }.start()
        }
        fun say(text: String) {
            val line = kotlinx.serialization.json.buildJsonObject { put("op", kotlinx.serialization.json.JsonPrimitive("say")); put("text", kotlinx.serialization.json.JsonPrimitive(text)) }
            p.outputStream.write("$line\n".toByteArray())
            p.outputStream.flush()
        }
        fun saw(text: String) = lines.any { it.str("type") == "chat" && it.str("text") == text }
        fun ready() = lines.firstOrNull { it.str("type") == "ready" }
        fun stop() { p.destroy() }
        fun err() = File(work, "agent-${agents.indexOf(this)}.err").takeIf { it.isFile }?.readText()?.takeLast(3000)
    }

    private fun JsonObject.str(k: String) = this[k]?.jsonPrimitive?.contentOrNull

    private fun agent(vararg args: String) = Agent(*args).also { agents += it }

    private fun keyFile(name: String, sk: ByteArray) = File(work, name).apply { writeText(sk.toHex()); setReadable(false, false); setReadable(true, true) }.absolutePath

    private suspend fun until(what: String, timeoutMs: Long = 60_000, check: suspend () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) { if (check()) return; delay(200) }
        throw AssertionError("timed out waiting for $what\n${agents.joinToString("\n---\n") { (it.err() ?: "") + "\n" + it.lines.takeLast(10).joinToString("\n") }}")
    }

    @Test fun aKincludePhoneJoinsARoomKithMootMade() = runBlocking {
        val keeper = agent("create", "--base", "https://kithmoot.app/j/", "--name", "Keeper", "--relays", url,
            "--identity", keyFile("keeper.key", Entropy.bytes(32)), "--state", File(work, "keeper.json").absolutePath)
        until("the room's link") { keeper.ready()?.str("url") != null }
        val store = MemoryStore()
        val mum = Household.open(RelayPool(listOf(url)), LocalSigner(Entropy.bytes(32)), store, "Mum", relaysFor = { RelayPool(it + url) })
        mum.start()
        val room = mum.joinKithMoot(keeper.ready()!!.str("url")!!)
        until("Mum let in") { room.view().reading }
        room.send("Hello from Kinclude")
        until("Mum's message at KithMoot") { keeper.saw("Hello from Kinclude") }
        keeper.say("Hello from KithMoot")
        until("KithMoot's message at Mum's") { room.view().messages.any { it.text == "Hello from KithMoot" } }
        until("Keeper on Mum's list") { room.view().people.any { it.name == "Keeper" } }
        mum.save()
        assertEquals("the room is kept for the next start", room.secrets().secret, store.data!!.kithmoot.single().secret)
        mum.close()
    }

    @Test fun anAdultOnKithMootJoinsAFamilyRoom() = runBlocking {
        val mum = Household.open(RelayPool(listOf(url)), LocalSigner(Entropy.bytes(32)), MemoryStore(), "Mum")
        mum.start()
        val granSk = Entropy.bytes(32)
        val gran = Schnorr.publicKeyHex(granSk)
        val home = mum.createRoom("Home")
        home.propose(gran, Role.ADULT, "Gran")
        var link: String? = null
        until("a KithMoot link for Gran") { link = home.kithMootLinkFor(gran, listOf(url)); link != null }

        val app = agent("join", link!!, "--name", "Gran", "--relays", url, "--identity", keyFile("gran.key", granSk))
        until("Gran let in") { home.view().state?.readers?.contains(gran) == true }
        home.send("Welcome, Gran")
        until("Mum's message at Gran's KithMoot") { app.saw("Welcome, Gran") }
        app.say("Thank you, love")
        until("Gran's message at Mum's") { home.view().messages.any { it.text == "Thank you, love" && it.from == gran } }
        mum.close()
    }

    @Test fun aBotThatProvesWhoseItIsShowsAsTheirs() = runBlocking {
        val mumSk = Entropy.bytes(32)
        val mum = Household.open(RelayPool(listOf(url)), LocalSigner(mumSk), MemoryStore(), "Mum")
        mum.start()
        val botSk = Entropy.bytes(32)
        val bot = Schnorr.publicKeyHex(botSk)
        val proof = ProcessBuilder("node", File(kithmoot, "bin/kithmoot-agent.mjs").absolutePath, "attest", "--agent", bot,
            "--identity", keyFile("mum.key", mumSk), "--label", "Homework helper").directory(work).start()
        val proofJson = proof.inputStream.bufferedReader().readText()
        proof.waitFor()
        val proofFile = File(work, "proof.json").apply { writeText(proofJson) }

        val home = mum.createRoom("Home")
        home.propose(bot, Role.ADULT, "Helper")
        var link: String? = null
        until("a KithMoot link for the bot") { link = home.kithMootLinkFor(bot, listOf(url)); link != null }
        val helper = agent("join", link!!, "--name", "Helper", "--relays", url, "--identity", keyFile("bot.key", botSk),
            "--owner-proof", proofFile.absolutePath)
        until("the bot let in") { home.view().state?.readers?.contains(bot) == true }
        helper.say("Ready to help")
        until("the bot's message") { home.view().messages.any { it.text == "Ready to help" } }
        assertEquals(mum.me, home.view().messages.first { it.text == "Ready to help" }.ownedBy)
        mum.close()
    }
}
