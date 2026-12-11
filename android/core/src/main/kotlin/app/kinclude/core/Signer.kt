package app.kinclude.core

import dev.forgesworn.kithmoot.crypto.Nip44
import dev.forgesworn.kithmoot.crypto.Schnorr
import dev.forgesworn.kithmoot.crypto.hexToBytes
import dev.forgesworn.kithmoot.protocol.Events
import dev.forgesworn.kithmoot.protocol.NostrEvent

/**
 * A person's identity, as Kinclude needs it: the Kotlin twin of the
 * TypeScript `KincludeSigner`.
 *
 * [signEvent] signs statements and room credentials. The NIP-44 pair is
 * never asked of a child ([canSeal] is false): nothing a child does needs
 * it, and My Signet's gate would put each request to the child's guardian.
 * On a phone, an implementation talks to My Signet over NIP-55 (same device)
 * or NIP-46; [LocalSigner] keeps a key in the process, for tests and trying
 * Kinclude out.
 */
interface KincludeSigner {
    val pubkey: String
    val canSeal: Boolean
    suspend fun signEvent(kind: Int, createdAt: Long, tags: List<List<String>>, content: String): NostrEvent
    suspend fun nip44Encrypt(peer: String, plaintext: String): String
    suspend fun nip44Decrypt(peer: String, ciphertext: String): String
}

class SealRefused : IllegalStateException("This identity cannot seal or open anything: it needs NIP-44.")

/** A key held in this process. [dependant] makes it refuse NIP-44, as My
 *  Signet does for a child, so nothing on a child's path can come to need it. */
class LocalSigner(private val secretKey: ByteArray, private val dependant: Boolean = false) : KincludeSigner {
    init { require(secretKey.size == 32) }
    override val pubkey: String = Schnorr.publicKeyHex(secretKey)
    override val canSeal: Boolean get() = !dependant

    override suspend fun signEvent(kind: Int, createdAt: Long, tags: List<List<String>>, content: String): NostrEvent =
        Events.sign(secretKey, kind, createdAt, tags, content)

    override suspend fun nip44Encrypt(peer: String, plaintext: String): String {
        if (dependant) throw SealRefused()
        return Nip44.encrypt(plaintext, Nip44.conversationKey(secretKey, peer.hexToBytes()))
    }

    override suspend fun nip44Decrypt(peer: String, ciphertext: String): String {
        if (dependant) throw SealRefused()
        return Nip44.decrypt(ciphertext, Nip44.conversationKey(secretKey, peer.hexToBytes()))
    }
}

/**
 * A child's identity held by a signer (My Signet on the child's phone, backed
 * by the family Heartwood, or any signer on another device): signs, and
 * never asks for NIP-44, so a child is never prompted for something Kinclude
 * does not need.
 */
class DependantSigner(private val inner: KincludeSigner) : KincludeSigner {
    override val pubkey: String get() = inner.pubkey
    override val canSeal: Boolean get() = false
    override suspend fun signEvent(kind: Int, createdAt: Long, tags: List<List<String>>, content: String): NostrEvent =
        inner.signEvent(kind, createdAt, tags, content)
    override suspend fun nip44Encrypt(peer: String, plaintext: String): String = throw SealRefused()
    override suspend fun nip44Decrypt(peer: String, ciphertext: String): String = throw SealRefused()
}
