package app.kinclude.net

import dev.forgesworn.kithmoot.crypto.Entropy
import dev.forgesworn.kithmoot.protocol.Events
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * A relay that says this phone is going too fast is left alone for a while,
 * rather than sent every event and refusing each, as relay.damus.io did
 * ("banned: too many rate-limit violations") all through a three-phone test.
 */
class RelayBackOffTest {
    /** A relay that answers the first [refusing] events with [why] and accepts the rest, counting the events it is sent. */
    private class FakeRelay(why: String?, refusing: Int = Int.MAX_VALUE) {
        val server = MockWebServer()
        val events = AtomicInteger()
        init {
            val listener = object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    val msg = Json.parseToJsonElement(text).jsonArray
                    if (msg[0].jsonPrimitive.content != "EVENT") return
                    val n = events.incrementAndGet()
                    val id = msg[1].jsonObject["id"]!!.jsonPrimitive.content
                    webSocket.send(if (why == null || n > refusing) """["OK","$id",true,""]""" else """["OK","$id",false,"$why"]""")
                }
                override fun onOpen(webSocket: WebSocket, response: Response) {}
            }
            repeat(4) { server.enqueue(MockResponse().withWebSocketUpgrade(listener)) }
            server.start()
        }
        val url get() = server.url("/").toString().replace("http://", "ws://")
    }

    private val relays = mutableListOf<FakeRelay>()
    private fun relay(why: String?, refusing: Int = Int.MAX_VALUE) = FakeRelay(why, refusing).also { relays += it }
    @After fun stop() { relays.forEach { runCatching { it.server.shutdown() } } }

    private val sk = Entropy.bytes(32)
    private fun event(n: Int) = Events.sign(sk, 1, 1_700_000_000L + n, emptyList(), "event $n")

    @Test fun aRelayThatBansThisPhoneIsSentNothingMoreForAWhile() = runBlocking {
        val good = relay(null)
        val banning = relay("banned: too many rate-limit violations, try again later")
        val pool = RelayPool(listOf(good.url, banning.url), backOff = RelayBackOff(), log = {})
        // Publish until both relays are up and the banning one has had an event.
        var n = 0
        while (banning.events.get() == 0 && n < 50) { pool.publish(event(n++)); delay(100) }
        assertEquals(1, banning.events.get())
        // Give the refusal time to come back before sending more.
        delay(300)
        repeat(5) { pool.publish(event(n++)); delay(100) }
        assertEquals(n, good.events.get())
        assertEquals("the banning relay was sent only the event it refused", 1, banning.events.get())
        pool.close()
    }

    @Test fun theOnlyRelayIsNeverSilenced() = runBlocking {
        val only = relay("rate-limited: slow down", refusing = 1)
        val pool = RelayPool(listOf(only.url), publishTimeoutMs = 3_000, backOff = RelayBackOff(), log = {})
        assertTrue(runCatching { pool.publish(event(0)) }.exceptionOrNull() is RelayRefused)
        // Backed off, but the only relay up: the next event still goes to it, and is taken.
        pool.publish(event(1))
        assertEquals(2, only.events.get())
        pool.close()
    }

    @Test fun onlyPaceRefusalsCount() {
        assertEquals(RelayBackOff.RATE_LIMITED_MS, RelayBackOff.waitFor("rate-limited: slow down"))
        assertEquals(RelayBackOff.BANNED_MS, RelayBackOff.waitFor("blocked: you are sending too fast"))
        assertEquals(RelayBackOff.BANNED_MS, RelayBackOff.waitFor("banned: too many rate-limit violations, try again later"))
        assertNull(RelayBackOff.waitFor("invalid: too many tags"))
        assertNull(RelayBackOff.waitFor("duplicate: already have this event"))
    }

    @Test fun backOffLastsItsTimeDoublesWhenItRecursAndResetsOnAcceptance() {
        var clock = 0L
        val b = RelayBackOff { clock }
        val url = "wss://relay.example"
        assertNull("an ordinary refusal changes nothing", b.refused(url, "invalid: bad signature"))
        assertFalse(b.quiet(url))
        assertEquals(RelayBackOff.RATE_LIMITED_MS, b.refused("$url/", "rate-limited: slow down"))
        assertTrue(b.quiet(url))
        // Refusals of events already on their way do not stretch it.
        assertNull(b.refused(url, "rate-limited: slow down"))
        clock += RelayBackOff.RATE_LIMITED_MS
        assertFalse(b.quiet(url))
        assertEquals(2 * RelayBackOff.RATE_LIMITED_MS, b.refused(url, "rate-limited: slow down"))
        clock += 2 * RelayBackOff.RATE_LIMITED_MS
        b.accepted(url)
        assertEquals("accepted since: back to the first wait", RelayBackOff.BANNED_MS, b.refused(url, "banned: too many rate-limit violations"))
        repeat(10) { clock += RelayBackOff.MAX_MS; b.refused(url, "banned: again") }
        clock += RelayBackOff.MAX_MS
        assertEquals("never longer than an hour", RelayBackOff.MAX_MS, b.refused(url, "banned: again"))
    }
}
