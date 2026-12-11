package app.kinclude.core

import dev.forgesworn.kithmoot.crypto.Digests
import dev.forgesworn.kithmoot.crypto.Entropy
import dev.forgesworn.kithmoot.crypto.Schnorr
import dev.forgesworn.kithmoot.crypto.toHex
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** KithMoot's agent ownership proof: a bot is shown as somebody's only when the proof holds. */
class OwnershipTest {
    private val mumSk = Entropy.bytes(32)
    private val mum = Schnorr.publicKeyHex(mumSk)
    private val bot = Schnorr.publicKeyHex(Entropy.bytes(32))
    private val now = 1_800_000_000L

    private fun proof(agent: String = bot, issuedAt: Long = now - 60, expiresAt: Long? = now + 86_400, label: String? = "Helper", signer: ByteArray = mumSk,
        principal: String = mum): JsonObject {
        val msg = Digests.sha256("kithmoot/v1/agent-owner:$agent:$principal:$issuedAt:${expiresAt ?: ""}:${label ?: ""}".toByteArray())
        return buildJsonObject {
            put("agent", agent); put("principal", principal); put("issuedAt", issuedAt)
            expiresAt?.let { put("expiresAt", it) }; label?.let { put("label", it) }
            put("sig", Schnorr.sign(msg, signer).toHex())
        }
    }

    @Test fun aProofFromItsOwnerHolds() = assertEquals(mum, verifyOwnership(proof(), bot, now))

    @Test fun anythingElseProvesNothing() {
        assertNull("for another agent", verifyOwnership(proof(), Schnorr.publicKeyHex(Entropy.bytes(32)), now))
        assertNull("signed by someone else", verifyOwnership(proof(signer = Entropy.bytes(32)), bot, now))
        assertNull("expired", verifyOwnership(proof(expiresAt = now - 1), bot, now))
        assertNull("no end", verifyOwnership(proof(expiresAt = null), bot, now))
        assertNull("longer than 30 days", verifyOwnership(proof(expiresAt = now + 31L * 86_400), bot, now))
        assertNull("its own owner", verifyOwnership(proof(agent = mum), mum, now))
        assertNull("nothing", verifyOwnership(null, bot, now))
    }
}
