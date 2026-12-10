package app.kinclude

import app.kinclude.call.parseIceLine
import app.kinclude.call.withStunServers
import app.kinclude.core.IceServer
import org.junit.Assert.assertEquals
import org.junit.Test

class IceLineTest {
    @Test fun replacesOnlyStunLines() {
        val relay = "turn:private.example:3478 family example-pass"
        val stun = "stun:stun.cloudflare.com:3478"
        assertEquals(relay, withStunServers("$stun\n$relay", emptyList()))
        assertEquals("$stun\n$relay", withStunServers("stun:custom.example\n$relay", listOf(stun)))
        assertEquals("", withStunServers(stun, emptyList()))
    }

    @Test fun readsStunAndTurnLines() {
        assertEquals(IceServer("stun:stun.cloudflare.com:3478"), parseIceLine("  stun:stun.cloudflare.com:3478 "))
        assertEquals(IceServer("turn:turn.example.org:3478", "sam", "s3cret"), parseIceLine("turn:turn.example.org:3478 sam s3cret"))
    }
}
