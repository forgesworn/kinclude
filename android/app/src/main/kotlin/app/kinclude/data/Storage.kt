package app.kinclude.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import app.kinclude.core.HouseholdData
import app.kinclude.core.HouseholdJson
import app.kinclude.core.HouseholdStore
import app.kinclude.core.KincludeSigner
import app.kinclude.core.DependantSigner
import app.kinclude.core.LocalSigner
import dev.forgesworn.kithmoot.crypto.Entropy
import dev.forgesworn.kithmoot.crypto.hexToBytes
import dev.forgesworn.kithmoot.crypto.toHex
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Files only this app can read, encrypted with an AES key that never leaves
 * the Android keystore. Holds the household (room secrets, a room
 * authority's key) and, for a phone set up without My Signet, its identity
 * key.
 */
class SealedFile(private val file: File) {
    private val alias = "kinclude.storage.v1"

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build())
        return gen.generateKey()
    }

    fun read(): String? {
        if (!file.exists()) return null
        val bytes = file.readBytes()
        if (bytes.size < 13) return null
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
        return String(cipher.doFinal(bytes.copyOfRange(12, bytes.size)), Charsets.UTF_8)
    }

    fun write(text: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val out = cipher.iv + cipher.doFinal(text.toByteArray(Charsets.UTF_8))
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeBytes(out)
        if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
    }

    fun delete() { file.delete() }
}

class FileHouseholdStore(context: Context) : HouseholdStore {
    private val sealed = SealedFile(File(context.filesDir, "household.sealed"))
    override suspend fun load(): HouseholdData? = withContext(Dispatchers.IO) { sealed.read()?.let(HouseholdJson::read) }
    override suspend fun save(data: HouseholdData) = withContext(Dispatchers.IO) { sealed.write(HouseholdJson.write(data)) }
    fun delete() = sealed.delete()
}

/**
 * Who this phone is. With My Signet, on this phone or another device, the
 * identity key is never here; a phone can instead keep a key of its own
 * ("trying it out"), sealed as above. A child's key refuses NIP-44, as My
 * Signet does for a dependant.
 */
class IdentityStore(context: Context) {
    private val sealed = SealedFile(File(context.filesDir, "identity.sealed"))

    /**
     * A key kept here ([secretKey]); a signer app holding it ([signerPackage] and [pubkey]); or a
     * signer on another device ([bunkerSigner], this phone's [bunkerClientKey] for it, its
     * [bunkerRelays], and [pubkey]).
     */
    data class Saved(
        val child: Boolean, val name: String, val secretKey: String? = null, val signerPackage: String? = null, val pubkey: String? = null,
        val bunkerSigner: String? = null, val bunkerClientKey: String? = null, val bunkerRelays: List<String> = emptyList(),
    )

    fun load(): Saved? {
        val lines = sealed.read()?.split('\n') ?: return null
        return when {
            lines.size == 3 -> Saved(lines[0] == "child", lines[1], secretKey = lines[2])
            lines.size == 5 && lines[2] == "nip55" -> Saved(lines[0] == "child", lines[1], signerPackage = lines[3], pubkey = lines[4])
            lines.size == 7 && lines[2] == "nip46" -> Saved(lines[0] == "child", lines[1], pubkey = lines[3], bunkerSigner = lines[4],
                bunkerClientKey = lines[5], bunkerRelays = lines[6].split(' ').filter { it.isNotEmpty() })
            else -> null
        }
    }

    private fun clean(name: String) = name.replace('\n', ' ').trim().ifEmpty { "Me" }

    fun create(child: Boolean, name: String): Saved {
        val saved = Saved(child, clean(name), secretKey = Entropy.bytes(32).toHex())
        sealed.write(listOf(if (child) "child" else "adult", saved.name, saved.secretKey!!).joinToString("\n"))
        return saved
    }

    fun createWithSigner(child: Boolean, name: String, packageName: String, pubkey: String): Saved {
        val saved = Saved(child, clean(name), signerPackage = packageName, pubkey = pubkey)
        restore(saved)
        return saved
    }

    fun createWithBunker(child: Boolean, name: String, pubkey: String, signer: String, clientKey: String, relays: List<String>): Saved {
        val saved = Saved(child, clean(name), pubkey = pubkey, bunkerSigner = signer, bunkerClientKey = clientKey, bunkerRelays = relays)
        restore(saved)
        return saved
    }

    /** Puts an identity from a backup in place. */
    fun restore(saved: Saved) {
        val who = if (saved.child) "child" else "adult"
        val lines = when {
            saved.secretKey != null -> listOf(who, clean(saved.name), saved.secretKey)
            saved.bunkerSigner != null -> listOf(who, clean(saved.name), "nip46", saved.pubkey!!, saved.bunkerSigner,
                saved.bunkerClientKey!!, saved.bunkerRelays.joinToString(" "))
            else -> listOf(who, clean(saved.name), "nip55", saved.signerPackage!!, saved.pubkey!!)
        }
        sealed.write(lines.joinToString("\n"))
    }

    /**
     * [bunker] builds the signer for an identity held on another device. A child's signer is
     * wrapped so it is never asked for NIP-44 ([DependantSigner]).
     */
    fun signer(saved: Saved, context: Context, bridge: () -> SignerBridge?, bunker: (Saved) -> KincludeSigner): KincludeSigner {
        if (saved.secretKey != null) return LocalSigner(saved.secretKey.hexToBytes(), dependant = saved.child)
        val held = if (saved.bunkerSigner != null) bunker(saved) else Nip55Signer(saved.pubkey!!, saved.signerPackage!!, context, bridge)
        return if (saved.child) DependantSigner(held) else held
    }

    fun delete() = sealed.delete()
}
