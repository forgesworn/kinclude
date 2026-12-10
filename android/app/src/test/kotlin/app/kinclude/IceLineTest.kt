package app.kinclude

import app.kinclude.call.parseIceLine
import app.kinclude.call.savedIceLines
import app.kinclude.core.IceServer
import org.junit.Assert.assertEquals
import org.junit.Test

class IceLineTest {
    @Test fun readsStunAndTurnLines() {
        assertEquals(IceServer("stun:relay.example.org:3478"), parseIceLine("  stun:relay.example.org:3478 "))
        assertEquals(IceServer("turn:turn.example.org:3478", "sam", "s3cret"), parseIceLine("turn:turn.example.org:3478 sam s3cret"))
    }

    @Test fun dropsTheOldFallbackButKeepsAConfiguredRelay() {
        val legacy = "stun:stun.cloudflare.com:3478"
        val configured = "turn:turn.example.org:3478 sam s3cret"
        assertEquals(emptyList<String>(), savedIceLines(null))
        assertEquals(emptyList<String>(), savedIceLines(legacy))
        assertEquals(listOf(configured), savedIceLines("$legacy\n$configured"))
    }
}
