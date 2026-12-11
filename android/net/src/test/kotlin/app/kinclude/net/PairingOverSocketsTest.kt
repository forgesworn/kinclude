package app.kinclude.net

import app.kinclude.core.Household
import app.kinclude.core.LocalSigner
import app.kinclude.core.MemoryStore
import app.kinclude.core.Tier
import dev.forgesworn.kithmoot.crypto.Entropy
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.Socket

/**
 * A parent and a child pair over real sockets, as two phones do. Against
 * test/ws-relay.mjs always; against a public relay too when
 * KINCLUDE_LIVE_RELAY names one (for example wss://relay.damus.io).
 */
class PairingOverSocketsTest {
    private var relay: Process? = null
    private val port = 20000 + (Math.random() * 1000).toInt()
    private val root = File(System.getProperty("kinclude.root") ?: "../..")

    @Before fun startRelay() {
        val script = File(root, "test/ws-relay.mjs")
        assumeTrue("needs npm ci at the repository root", File(root, "node_modules/ws").isDirectory && script.isFile)
        relay = ProcessBuilder("node", script.absolutePath, port.toString()).directory(root).redirectErrorStream(true).start()
        repeat(100) {
            if (runCatching { Socket("127.0.0.1", port).close() }.isSuccess) return
            Thread.sleep(50)
        }
        error("relay did not start")
    }

    @After fun stopRelay() { relay?.destroy() }

    private fun pairOver(urls: List<String>) = runBlocking {
        val parent = Household.open(RelayPool(urls), LocalSigner(Entropy.bytes(32)), MemoryStore(), "Parent", false)
        parent.start()
        val child = Household.open(RelayPool(urls), LocalSigner(Entropy.bytes(32), dependant = true), MemoryStore(), "Child", true)
        child.start()
        val offer = parent.offerPairing(Tier.GROWING_UP, "Child")
        withTimeout(30_000) { child.acceptPairing(offer.code) }
        assertEquals(child.me, withTimeout(30_000) { offer.paired.await() }.pk)
        parent.close(); child.close()
    }

    @Test fun pairsOverALocalRelay() = pairOver(listOf("ws://127.0.0.1:$port"))

    @Test fun pairsWhenOneRelayCannotBeReached() =
        pairOver(listOf("ws://127.0.0.1:$port", "ws://10.255.255.1:9"))

    @Test fun pairsOverALiveRelay() {
        val live = System.getenv("KINCLUDE_LIVE_RELAY")
        assumeTrue("set KINCLUDE_LIVE_RELAY to try a public relay", !live.isNullOrBlank())
        pairOver(listOf(live!!))
    }
}
