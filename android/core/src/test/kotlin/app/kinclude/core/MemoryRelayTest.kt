package app.kinclude.core

import dev.forgesworn.kithmoot.protocol.NostrEvent
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Test

class MemoryRelayTest {
    @Test fun ephemeralEventSentBeforeReplayRunsIsDeliveredAfterEose() = runBlocking {
        val transport = MemoryRelay(this).connect()
        fun event(kind: Int, id: String) = NostrEvent(kind, 1L, emptyList(), "", "", id, "")
        transport.publish(event(1, "stored"))
        val received = mutableListOf<String>()
        val off = transport.subscribe(listOf(Filter.of(1, 24133)), { received += it.id }, { received += "EOSE" })
        // The replay coroutine cannot start on this thread until we yield.
        transport.publish(event(24133, "ephemeral"))
        yield()
        off()
        assertEquals(listOf("stored", "EOSE", "ephemeral"), received)
    }
}
