package app.kinclude.core

import dev.forgesworn.kithmoot.crypto.Entropy
import dev.forgesworn.kithmoot.crypto.Nip44
import dev.forgesworn.kithmoot.crypto.Schnorr
import dev.forgesworn.kithmoot.crypto.hexToBytes
import dev.forgesworn.kithmoot.crypto.toHex
import dev.forgesworn.kithmoot.protocol.Events
import dev.forgesworn.kithmoot.protocol.KIND_DEVICE_CREDENTIAL
import dev.forgesworn.kithmoot.protocol.NostrEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/** NIP-46's request and response kind. */
const val NIP46_KIND = 24133

/** What Kinclude asks a signer for, in NIP-46's form: the kinds its identity signs, and NIP-44. */
const val NIP46_PERMISSIONS =
    "sign_event:$KIND_DEVICE_CREDENTIAL,sign_event:13,sign_event:22242,sign_event:30078,nip44_encrypt,nip44_decrypt"

/** What a child's phone asks for: signatures only. Nothing on a child's path seals. */
const val NIP46_CHILD_PERMISSIONS = "sign_event:$KIND_DEVICE_CREDENTIAL,sign_event:22242,sign_event:30078"

class Nip46Exception(message: String) : IllegalStateException(message)

/** A `bunker://` link: the signer's key, its relays, and an optional one-time secret. */
data class BunkerLink(val signer: String, val relays: List<String>, val secret: String?) {
    companion object {
        /** Null when [text] is not a bunker link Kinclude can use. */
        fun parse(text: String): BunkerLink? = runCatching {
            val t = text.trim()
            if (!t.startsWith("bunker://", ignoreCase = true)) return null
            val uri = URI(t)
            val signer = (uri.host ?: uri.authority ?: return null).lowercase()
            if (!HEX64.matches(signer)) return null
            val params = query(uri.rawQuery)
            val relays = params.filter { it.first == "relay" }.map { it.second }.filter { it.startsWith("wss://") || it.startsWith("ws://") }.distinct()
            if (relays.isEmpty()) return null
            BunkerLink(signer, relays, params.firstOrNull { it.first == "secret" }?.second?.takeIf { it.isNotEmpty() })
        }.getOrNull()
    }
}

/**
 * A `nostrconnect://` code for a signer to scan or paste: this phone's
 * client key, the relays to answer on, a secret the signer must send back,
 * and what Kinclude will ask it for.
 */
data class NostrConnect(val clientSecretKey: ByteArray, val relays: List<String>, val secret: String) {
    val clientPubkey: String get() = Schnorr.publicKeyHex(clientSecretKey)

    fun uri(name: String = "Kinclude", perms: String = NIP46_PERMISSIONS): String = buildString {
        append("nostrconnect://").append(clientPubkey).append('?')
        append(relays.joinToString("&") { "relay=" + enc(it) })
        append("&secret=").append(enc(secret))
        append("&perms=").append(enc(perms))
        append("&name=").append(enc(name))
    }

    companion object {
        fun create(relays: List<String>): NostrConnect = NostrConnect(Entropy.bytes(32), relays, Entropy.bytes(16).toHex())
    }
}

private val HEX64 = Regex("^[0-9a-f]{64}$")
private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
private fun query(raw: String?): List<Pair<String, String>> = raw.orEmpty().split('&').filter { it.isNotEmpty() }.map {
    val i = it.indexOf('=')
    if (i < 0) URLDecoder.decode(it, "UTF-8") to "" else URLDecoder.decode(it.substring(0, i), "UTF-8") to URLDecoder.decode(it.substring(i + 1), "UTF-8")
}

/**
 * Talks NIP-46 to one signer from this phone's client key, over [transport]
 * (the signer's relays). Responses come back as kind 24133 to the client
 * key; one subscription carries them all. A signer that wants the person to
 * approve somewhere else answers `auth_url`, handed to [onAuthUrl], and the
 * request goes on waiting for the real answer.
 */
class Nip46Session(
    val clientSecretKey: ByteArray,
    private val transport: RelayTransport,
    private val onAuthUrl: (String) -> Unit = {},
    private val now: () -> Long = { System.currentTimeMillis() / 1000 },
) {
    val clientPubkey: String = Schnorr.publicKeyHex(clientSecretKey)
    private class Answer(val result: String?, val error: String?)
    private val pending = ConcurrentHashMap<String, CompletableDeferred<Answer>>()
    /** Set while waiting for a nostrconnect answer: the secret, and who sent it once it comes. */
    @Volatile private var awaitingSecret: Pair<String, CompletableDeferred<String>>? = null
    @Volatile private var closed = false
    private val unsubscribe = transport.subscribe(listOf(Filter.of(NIP46_KIND, p = clientPubkey)), ::onEvent)

    private fun onEvent(e: NostrEvent) {
        if (e.kind != NIP46_KIND || !Events.verify(e)) return
        val body = runCatching {
            Json.parseToJsonElement(Nip44.decrypt(e.content, Nip44.conversationKey(clientSecretKey, e.pubkey.hexToBytes()))).jsonObject
        }.getOrNull() ?: return
        val id = body["id"]?.jsonPrimitive?.contentOrNull ?: return
        val result = body["result"]?.jsonPrimitive?.contentOrNull
        val error = body["error"]?.jsonPrimitive?.contentOrNull
        awaitingSecret?.let { (secret, from) -> if (result == secret) { from.complete(e.pubkey); return } }
        val waiting = pending[id] ?: return
        if (result == "auth_url") { error?.let(onAuthUrl); return }
        waiting.complete(Answer(result, error?.takeIf { it.isNotEmpty() }))
    }

    /** Sends [method] to [signer] and waits for its answer: the result, or a [Nip46Exception] with its error. */
    suspend fun request(signer: String, method: String, params: List<String>, timeoutMs: Long = 120_000): String {
        if (closed) throw Nip46Exception("This signer connection is closed.")
        val id = Entropy.bytes(8).toHex()
        val answer = CompletableDeferred<Answer>().also { pending[id] = it }
        try {
            // params is always an array, never null: some signers refuse a null.
            val body = buildJsonObject { put("id", id); put("method", method); put("params", JsonArray(params.map(::JsonPrimitive))) }.toString()
            val content = Nip44.encrypt(body, Nip44.conversationKey(clientSecretKey, signer.hexToBytes()))
            transport.publish(Events.sign(clientSecretKey, NIP46_KIND, now(), listOf(listOf("p", signer)), content))
            val a = try { withTimeout(timeoutMs) { answer.await() } } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
                throw Nip46Exception("Your signer did not answer. Check it is on and can reach its relays.")
            }
            a.error?.let { throw Nip46Exception("Your signer said no: $it") }
            return a.result ?: throw Nip46Exception("Your signer answered with nothing.")
        } finally { pending.remove(id) }
    }

    /** Waits for a signer to answer a nostrconnect code with [secret]; returns the signer's key. */
    suspend fun awaitConnect(secret: String, timeoutMs: Long): String {
        val from = CompletableDeferred<String>()
        awaitingSecret = secret to from
        try {
            return try { withTimeout(timeoutMs) { from.await() } } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
                throw Nip46Exception("No signer answered the code.")
            }
        } finally { awaitingSecret = null }
    }

    fun close() { closed = true; unsubscribe(); pending.values.forEach { it.cancel() } }
}

/**
 * A signer on another device (NIP-46): My Signet on another phone, a
 * Heartwood, or any bunker. The identity key stays there; Kinclude asks over
 * relays each time, so the signer must be reachable when a room credential,
 * an invitation or a relay sign-in needs it.
 */
class Nip46Signer(
    private val session: Nip46Session,
    /** The signer's own key: where requests go. */
    val signer: String,
    /** The person's key, as the signer reported it. */
    override val pubkey: String,
    val relays: List<String>,
) : KincludeSigner {
    override val canSeal: Boolean = true
    val clientSecretKey: ByteArray get() = session.clientSecretKey

    override suspend fun signEvent(kind: Int, createdAt: Long, tags: List<List<String>>, content: String): NostrEvent {
        val unsigned = buildJsonObject {
            put("pubkey", pubkey); put("created_at", createdAt); put("kind", kind)
            put("tags", JsonArray(tags.map { t -> JsonArray(t.map(::JsonPrimitive)) })); put("content", content)
        }.toString()
        val answer = session.request(signer, "sign_event", listOf(unsigned))
        val signed = runCatching { NostrEvent.fromJson(Json.parseToJsonElement(answer)) }.getOrNull()
            ?: throw Nip46Exception("Your signer did not return a signed event.")
        if (signed.pubkey != pubkey) throw Nip46Exception("Your signer answered for a different key.")
        if (signed.kind != kind || signed.createdAt != createdAt || signed.tags != tags || signed.content != content) throw Nip46Exception("Your signer changed the event before signing it.")
        if (!Events.verify(signed)) throw Nip46Exception("The signature from your signer does not verify.")
        return signed
    }

    override suspend fun nip44Encrypt(peer: String, plaintext: String): String = session.request(signer, "nip44_encrypt", listOf(peer, plaintext))
    override suspend fun nip44Decrypt(peer: String, ciphertext: String): String = session.request(signer, "nip44_decrypt", listOf(peer, ciphertext))

    fun close() = session.close()

    companion object {
        /** Connects with a `bunker://` link: `connect`, then asks which key the signer holds. */
        suspend fun connect(link: BunkerLink, session: Nip46Session, timeoutMs: Long = 120_000, perms: String = NIP46_PERMISSIONS): Nip46Signer {
            val ok = session.request(link.signer, "connect", listOf(link.signer, link.secret ?: "", perms), timeoutMs)
            if (ok != "ack" && ok != link.secret) throw Nip46Exception("Your signer did not accept the connection.")
            return Nip46Signer(session, link.signer, publicKey(session, link.signer, timeoutMs), link.relays)
        }

        /** Waits for a signer to scan or paste [code], then asks which key it holds. */
        suspend fun accept(code: NostrConnect, session: Nip46Session, timeoutMs: Long = 600_000): Nip46Signer {
            val signer = session.awaitConnect(code.secret, timeoutMs)
            return Nip46Signer(session, signer, publicKey(session, signer, 120_000), code.relays)
        }

        private suspend fun publicKey(session: Nip46Session, signer: String, timeoutMs: Long): String {
            val r = session.request(signer, "get_public_key", emptyList(), timeoutMs).trim().lowercase()
            return r.takeIf { HEX64.matches(it) } ?: Npub.decode(r) ?: throw Nip46Exception("Your signer did not return a key.")
        }
    }
}
