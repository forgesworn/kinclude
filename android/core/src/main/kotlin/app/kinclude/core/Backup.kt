package app.kinclude.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Everything a phone needs to be itself again on another phone: who it is
 * (its key, or which signer app holds it), its household (rooms, their keys,
 * family statements) and where it connects.
 */
data class BackupContents(
    val child: Boolean,
    val name: String,
    val secretKey: String? = null,
    val signerPackage: String? = null,
    val pubkey: String? = null,
    val household: String,
    val relays: List<String> = emptyList(),
    /** The call servers typed in when the backup was made. Null in a backup from before they were
     *  kept; empty when the person had removed them all, which a restore must respect. */
    val callServers: List<String>? = emptyList(),
    /** A signer on another device (NIP-46): its key, this phone's client key for it, and its relays. */
    val bunkerSigner: String? = null,
    val bunkerClientKey: String? = null,
    val bunkerRelays: List<String> = emptyList(),
    /** "Always relay calls" when the backup was made. Null in a backup from before it was kept. */
    val relayOnly: Boolean? = null,
    /** The shared call servers the person said to stop using (callServerChoice keys). Null in a
     *  backup from before they were kept. Decided by the owner, 15 December 2026. */
    val stoppedCallServers: List<String>? = null,
)

/**
 * A backup file, locked with a passphrase the person chooses: PBKDF2-SHA256
 * stretches it into an AES-256-GCM key. Nothing in the file is readable
 * without the passphrase, and a wrong passphrase or a changed byte fails the
 * GCM check instead of giving something half right.
 */
object Backup {
    private const val FORMAT = "kinclude-backup"
    private const val VERSION = 1
    const val ITERATIONS = 310_000
    private val random = SecureRandom()

    class WrongPassphrase : Exception("That passphrase does not open this backup.")
    class NotABackup : Exception("This file is not a Kinclude backup.")

    fun seal(contents: BackupContents, passphrase: CharArray, iterations: Int = ITERATIONS): String {
        val salt = ByteArray(16).also(random::nextBytes)
        val iv = ByteArray(12).also(random::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(passphrase, salt, iterations), GCMParameterSpec(128, iv))
        cipher.updateAAD(FORMAT.toByteArray())
        val data = cipher.doFinal(write(contents).toByteArray(Charsets.UTF_8))
        val b64 = Base64.getEncoder()
        return buildJsonObject {
            put("format", FORMAT); put("version", VERSION)
            put("kdf", "pbkdf2-sha256"); put("iterations", iterations)
            put("salt", b64.encodeToString(salt)); put("iv", b64.encodeToString(iv))
            put("data", b64.encodeToString(data))
        }.toString()
    }

    fun open(text: String, passphrase: CharArray): BackupContents {
        val o = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull() ?: throw NotABackup()
        if (o["format"]?.jsonPrimitive?.contentOrNull != FORMAT || o["version"]?.jsonPrimitive?.int != VERSION ||
            o["kdf"]?.jsonPrimitive?.contentOrNull != "pbkdf2-sha256") throw NotABackup()
        val b64 = Base64.getDecoder()
        fun bytes(k: String) = runCatching { b64.decode(o.getValue(k).jsonPrimitive.content) }.getOrNull() ?: throw NotABackup()
        val iterations = o["iterations"]?.jsonPrimitive?.int?.takeIf { it in 100_000..10_000_000 } ?: throw NotABackup()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(passphrase, bytes("salt"), iterations), GCMParameterSpec(128, bytes("iv")))
        cipher.updateAAD(FORMAT.toByteArray())
        val plain = runCatching { cipher.doFinal(bytes("data")) }.getOrNull() ?: throw WrongPassphrase()
        return read(String(plain, Charsets.UTF_8)) ?: throw NotABackup()
    }

    private fun key(passphrase: CharArray, salt: ByteArray, iterations: Int): SecretKeySpec {
        val spec = PBEKeySpec(passphrase, salt, iterations, 256)
        try {
            return SecretKeySpec(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded, "AES")
        } finally { spec.clearPassword() }
    }

    private fun write(c: BackupContents): String = buildJsonObject {
        put("child", c.child); put("name", c.name)
        c.secretKey?.let { put("secretKey", it) }
        c.signerPackage?.let { put("signerPackage", it) }
        c.pubkey?.let { put("pubkey", it) }
        put("household", c.household)
        put("relays", JsonArray(c.relays.map(::JsonPrimitive)))
        c.callServers?.let { put("callServers", JsonArray(it.map(::JsonPrimitive))) }
        c.bunkerSigner?.let { put("bunkerSigner", it) }
        c.bunkerClientKey?.let { put("bunkerClientKey", it) }
        if (c.bunkerRelays.isNotEmpty()) put("bunkerRelays", JsonArray(c.bunkerRelays.map(::JsonPrimitive)))
        c.relayOnly?.let { put("relayOnly", it) }
        c.stoppedCallServers?.let { put("stoppedCallServers", JsonArray(it.map(::JsonPrimitive))) }
    }.toString()

    private fun read(text: String): BackupContents? = runCatching {
        val o = Json.parseToJsonElement(text).jsonObject
        fun s(k: String) = o[k]?.jsonPrimitive?.contentOrNull
        fun list(k: String) = o[k]?.jsonArray?.map { it.jsonPrimitive.content } ?: emptyList()
        val c = BackupContents(s("child") == "true", s("name")!!, s("secretKey"), s("signerPackage"), s("pubkey"), s("household")!!,
            list("relays"), o["callServers"]?.jsonArray?.map { it.jsonPrimitive.content }, s("bunkerSigner"), s("bunkerClientKey"), list("bunkerRelays"),
            s("relayOnly")?.toBooleanStrictOrNull(), o["stoppedCallServers"]?.jsonArray?.map { it.jsonPrimitive.content })
        val kinds = listOf(
            c.secretKey != null,
            c.signerPackage != null && c.pubkey != null,
            c.bunkerSigner != null && c.bunkerClientKey != null && c.pubkey != null && c.bunkerRelays.isNotEmpty(),
        )
        require(kinds.count { it } == 1) { "exactly one kind of identity" }
        require(HouseholdJson.read(c.household) != null) { "household reads" }
        c
    }.getOrNull()
}
