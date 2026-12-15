package app.kinclude.net

import app.kinclude.core.RoomSpry
import app.kinclude.core.SPRY_DROPPED
import app.kinclude.core.SharedCallServer
import app.kinclude.core.SpryClient
import app.kinclude.core.SpryException
import app.kinclude.core.SpryPairLink
import app.kinclude.core.SpryPairing
import app.kinclude.core.SpryRosterRow
import dev.forgesworn.kithmoot.crypto.Entropy
import dev.forgesworn.kithmoot.crypto.Schnorr
import dev.forgesworn.kithmoot.protocol.SpryOffer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit

/**
 * Kinclude's call-server client against the real Spry node (`spry-node` from
 * forgesworn/spry-turn, with its relay `spry-turn`), started here on this
 * machine's loopback only. `SpryTest` runs the same logic against a fake
 * written from the node's source; this is the check that the fake is right.
 *
 * What is real: the node's own program, its request signatures, pairing,
 * grants, device keys, sealing, credentials, removal and refusals, reached
 * through Kinclude's own `SpryHttpClient`.
 *
 * What is not: TLS and DNS (the node believes it is `https://node.example.org`
 * and the request is handed to its loopback port, as a reverse proxy would),
 * any phone, and any call. No media is relayed.
 *
 * Skipped unless `KINCLUDE_SPRY_NODE` and `KINCLUDE_SPRY_RELAY` name the two
 * built programs.
 */
class RealSpryNodeTest {
    private val endpoint = "https://node.example.org"
    private var node: Process? = null
    private var dir: File? = null
    private var port = 0
    private val ownerSk = Entropy.bytes(32)
    @Volatile private var down = false

    /** Kinclude's own HTTP client, with the node's public address handed to its loopback port. */
    private val http by lazy {
        SpryHttpClient(OkHttpClient.Builder().callTimeout(6, TimeUnit.SECONDS).followRedirects(false).followSslRedirects(false)
            .addInterceptor { chain ->
                if (down) throw IOException("unreachable")
                val to = chain.request().url.newBuilder().scheme("http").host("127.0.0.1").port(port).build()
                chain.proceed(chain.request().newBuilder().url(to).build())
            }.build())
    }
    private val client by lazy { SpryClient(http) }

    @Before fun startNode() {
        val program = System.getenv("KINCLUDE_SPRY_NODE")?.let(::File)
        val relay = System.getenv("KINCLUDE_SPRY_RELAY")?.let(::File)
        assumeTrue("needs KINCLUDE_SPRY_NODE and KINCLUDE_SPRY_RELAY", program?.canExecute() == true && relay?.canExecute() == true)
        // Five neighbouring ports, free now: the node's HTTP, its TURN, TLS, and a relay range.
        port = (0 until 64).firstNotNullOf {
            val base = 15_000 + (Math.random() * 1_000).toInt() * 8
            runCatching { listOf(base, base + 1, base + 2, base + 4, base + 5).map { ServerSocket(it, 1, java.net.InetAddress.getLoopbackAddress()) }.forEach { it.close() }; base }.getOrNull()
        }
        dir = kotlin.io.path.createTempDirectory("kinclude-spry").toFile()
        val builder = ProcessBuilder(program!!.absolutePath).redirectErrorStream(true).redirectOutput(File(dir, "node.log"))
        builder.environment().apply {
            clear()
            put("PATH", "/usr/bin:/bin"); put("HOME", dir!!.absolutePath)
            put("SPRY_PUBLIC_URL", endpoint); put("SPRY_KITHMOOT_URL", "https://calls.example/j/")
            put("SPRY_OWNER_KEYS", Schnorr.publicKeyHex(ownerSk))
            put("SPRY_TURN_SECRET", "synthetic-local-test-secret-not-for-deployment")
            put("SPRY_HTTP_PORT", port.toString()); put("SPRY_RELAY_IP", "127.0.0.1"); put("SPRY_LOCAL_TEST", "true")
            put("SPRY_RELAY_BINARY", relay!!.absolutePath); put("SPRY_STATE_FILE", File(dir, "pairings.json").absolutePath)
            put("SPRY_TURN_PORT", (port + 1).toString()); put("SPRY_TLS_PORT", (port + 2).toString())
            put("SPRY_RELAY_PORTS", "${port + 4}:${port + 5}"); put("SPRY_BYTES_PER_SECOND", "8388608")
        }
        node = builder.start()
        repeat(100) {
            if (runCatching { Socket("127.0.0.1", port).close() }.isSuccess) { Thread.sleep(300); return }
            Thread.sleep(50)
        }
        error("the node did not start: " + File(dir, "node.log").readText().take(400))
    }

    @After fun stopNode() {
        node?.let { n -> n.descendants().forEach { it.destroy() }; n.destroy(); n.waitFor(5, TimeUnit.SECONDS) }
        dir?.deleteRecursively()
    }

    /** A request the node's owner signs, as its own screen would send it. */
    private suspend fun owner(path: String, body: JsonObject = buildJsonObject {}): JsonObject {
        val bytes = body.toString().toByteArray()
        val (status, text) = http.post(endpoint + path, bytes, client.authorization(endpoint + path, bytes, ownerSk))
        assertEquals("$path: $text", 200, status)
        return Json.parseToJsonElement(text).jsonObject
    }
    private suspend fun link(): String = owner("/v1/pairings").getValue("url").jsonPrimitive.content
    private suspend fun pairings(): Int = owner("/v1/pairings/list").getValue("pairings").jsonArray.size

    private val mumPk = "aa".repeat(32); private val kidPk = "bb".repeat(32)
    private val allowed = HashSet<String>()
    private var chosen = false
    private var dropped = 0
    private fun room(pair: SpryPairing?, roomId: String, made: Boolean, who: String, rows: List<SpryRosterRow>, published: MutableList<SpryOffer>,
                     sk: ByteArray = Entropy.bytes(32)): RoomSpry {
        return RoomSpry(client, { pair }, roomId, sk, who, Schnorr.publicKeyHex(sk), made, { chosen }, { rows }, { emptySet() }, { published += it },
            mayUse = { host, _ -> host != null && host in allowed }, onDropped = { dropped++ })
    }

    /** A descriptor arriving from [device] of member [from], newer than anything that device sent before. */
    private var heard = 0L
    private fun RoomSpry.hear(offer: dev.forgesworn.kithmoot.protocol.SpryOffer, from: String, device: String = from) =
        onSharedOffer(dev.forgesworn.kithmoot.protocol.SpryDescriptor(offer, from, ++heard, kotlinx.serialization.json.JsonArray(emptyList()),
            kotlinx.serialization.json.JsonArray(emptyList()), device), "")

    @Test fun pairingGrantsLoginsWithdrawalAndRefusalsAgainstTheRealNode() = runBlocking {
        assertEquals(0, pairings())

        // A link is claimed once; the node answers a second claim with 401.
        val first = link()
        val pair = client.pair(SpryPairLink.parse(first, System.currentTimeMillis() / 1000))
        assertEquals(endpoint, pair.endpoint)
        assertEquals(1, pairings())
        try { client.pair(SpryPairLink.parse(first, System.currentTimeMillis() / 1000)); fail("a spent link was accepted") }
        catch (e: SpryException) { assertEquals("a spent pairing link", 401, e.status) }

        // The maker of a room shares: a grant, both phones' keys registered, the offer published, a login for a call.
        val roomId = "11".repeat(32)
        val rows = ArrayList<SpryRosterRow>(); val published = ArrayList<SpryOffer>()
        val mum = room(pair, roomId, made = true, mumPk, rows, published)
        val kid = room(null, roomId, made = false, kidPk, rows, ArrayList())
        rows += SpryRosterRow(mumPk, "d1", mum.publicKey, false)
        rows += SpryRosterRow(kidPk, "d2", kid.publicKey, false)
        val servers = mum.prepare()
        assertTrue("a login from the node: ${mum.problem}", servers.isNotEmpty() && servers.all { it.username != null && it.credential != null })
        assertEquals(1, published.size)

        // A member who never paired: not used, and nothing asked, until the phone may use the maker's server.
        kid.hear(published.single(), mumPk)
        assertEquals(listOf(SharedCallServer(mumPk, "node.example.org", false)), kid.offered())
        assertTrue(kid.prepare().isEmpty())
        allowed += mumPk
        assertTrue("the shared server gives the member a login: ${kid.problem}", kid.prepare().isNotEmpty())

        // A key nobody registered is refused by the sealed grant.
        val stranger = room(null, roomId, made = false, "cc".repeat(32), rows, ArrayList())
        stranger.hear(published.single(), mumPk)
        assertTrue(stranger.prepare().isEmpty())

        // Stop sharing with the node away: off on the phone, not confirmed, and not locked out of its own server after.
        chosen = true
        val dad = room(pair, "22".repeat(32), made = false, mumPk, rows, published)
        dad.maintain()
        val shared = published.last()
        down = true
        chosen = false
        assertFalse("not confirmed while the node cannot be reached", dad.stopSharing())
        try { client.unpair(pair); fail("unpaired without the node") } catch (_: SpryException) {}
        down = false
        assertTrue("its own server still carries its calls: ${dad.problem}", dad.prepare().isNotEmpty())
        assertFalse("the removal owed was settled first", dad.removalOwed())
        // Shared again, a member given a login on it; then off with the node there: confirmed, and the node refuses that member.
        val memberSk = Entropy.bytes(32)
        val member = room(null, "22".repeat(32), made = false, "dd".repeat(32), rows, ArrayList(), memberSk)
        rows += SpryRosterRow("dd".repeat(32), "d3", member.publicKey, false)
        chosen = true; dad.maintain(); chosen = false
        val reshared = published.last()
        assertTrue("a fresh grant, not the one withdrawn", reshared.token != shared.token)
        member.hear(reshared, mumPk)
        assertTrue("the member has a login: ${member.problem}", member.prepare().isNotEmpty())
        assertTrue(dad.stopSharing())
        assertTrue(dad.prepare().isNotEmpty())
        val later = room(null, "22".repeat(32), made = false, "dd".repeat(32), rows, ArrayList(), memberSk)
        later.hear(reshared, mumPk)
        assertTrue("the node no longer gives the member a login", later.prepare().isEmpty())

        // The owner removes the pairing at the node: the phone is told it was dropped, and can then unpair.
        owner("/v1/pairings/remove", buildJsonObject { put("id", pair.id) })
        assertEquals(0, pairings())
        val after = room(pair, "33".repeat(32), made = true, mumPk, rows, ArrayList())
        assertTrue(after.prepare().isEmpty())
        assertEquals(SPRY_DROPPED, after.problem)
        assertEquals(1, dropped)
        client.unpair(pair) // the node no longer holds it (403): done

        // A second phone pairs and unpairs for itself: the node forgets it.
        val second = client.pair(SpryPairLink.parse(link(), System.currentTimeMillis() / 1000))
        assertEquals(1, pairings())
        client.unpair(second)
        assertEquals(0, pairings())
    }
}
