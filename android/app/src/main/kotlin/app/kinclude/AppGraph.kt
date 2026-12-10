package app.kinclude

import android.content.Context
import app.kinclude.core.Household
import app.kinclude.core.IceServer
import app.kinclude.core.KincludeRoom
import app.kinclude.core.RoomCall
import app.kinclude.data.FileHouseholdStore
import app.kinclude.data.IdentityStore
import app.kinclude.data.SealedFile
import app.kinclude.net.RelayPool
import app.kinclude.net.TurnIssuer
import app.kinclude.net.TurnIssuerClient
import app.kinclude.call.WebRtcCalls
import app.kinclude.notify.KincludeService
import app.kinclude.notify.Notifier
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

internal class CallRelayUnavailable : IllegalStateException()

/**
 * Everything the app holds for its whole life: who this phone is, its
 * relays, its household, and the call in progress. Screens read [tick] to
 * know when to look again.
 */
class AppGraph(private val context: Context) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val identities = IdentityStore(context)
    private val store = FileHouseholdStore(context)
    private val issuerStore = SealedFile(File(context.filesDir, "call-issuer.sealed"))
    @Volatile var callIssuer: TurnIssuer? = null
        private set
    private val prefs = context.getSharedPreferences("kinclude", Context.MODE_PRIVATE)

    private val _tick = MutableStateFlow(0L)
    val tick: StateFlow<Long> = _tick.asStateFlow()
    val notifier = Notifier(context)
    private var notifying: Job? = null

    fun changed() {
        _tick.value = _tick.value + 1
        // Notifications look at the household a moment after it settles.
        if (notifying?.isActive == true) return
        notifying = scope.launch {
            delay(400)
            val h = _household.value ?: return@launch
            runCatching {
                notifier.check(h, h.rooms.mapValues { it.value.view() }, { id -> roomCalls[id]?.status != null && roomCalls[id]?.status != RoomCall.Status.IDLE }, System.currentTimeMillis() / 1000)
            }
        }
    }

    /** Where a tapped notification asked to go: a room, and whether to its call. */
    private val _opening = MutableStateFlow<Pair<String, Boolean>?>(null)
    val opening: StateFlow<Pair<String, Boolean>?> = _opening.asStateFlow()
    fun openFromNotification(roomId: String?, call: Boolean) { if (roomId != null) _opening.value = roomId to call }
    fun opened() { _opening.value = null }

    private val _household = MutableStateFlow<Household?>(null)
    val household: StateFlow<Household?> = _household.asStateFlow()
    private val _starting = MutableStateFlow(true)
    val starting: StateFlow<Boolean> = _starting.asStateFlow()

    var relays: List<String>
        get() = prefs.getString("relays", null)?.split('\n')?.filter { it.startsWith("ws") }?.takeIf { it.isNotEmpty() } ?: DEFAULT_RELAYS
        set(value) { prefs.edit().putString("relays", value.joinToString("\n")).apply() }

    var iceServers: List<String>
        get() = prefs.getString("ice", null)?.split('\n')?.filter { it.isNotBlank() } ?: DEFAULT_ICE
        set(value) { prefs.edit().putString("ice", value.joinToString("\n")).apply() }

    /** The newest message this phone has shown in each room: what "unread" counts from. */
    fun lastRead(roomId: String): Long = prefs.getLong("read.$roomId", 0)
    fun markRead(roomId: String, sentAt: Long) {
        if (sentAt > lastRead(roomId)) { prefs.edit().putLong("read.$roomId", sentAt).apply(); changed() }
    }

    /** The pairing code on screen, if any: kept here so it survives the screen locking. */
    @Volatile var pairingOffer: app.kinclude.core.PairingOffer? = null

    private var pool: RelayPool? = null
    val calls by lazy { WebRtcCalls(context).also { it.relayOnly = relayOnly } }

    /** Calls only through a call server: see [WebRtcCalls.relayOnly]. */
    var relayOnly: Boolean
        get() = prefs.getBoolean("relayOnly", false)
        set(value) { prefs.edit().putBoolean("relayOnly", value).apply(); calls.relayOnly = value }
    private val roomCalls = HashMap<String, RoomCall>()

    fun start() {
        scope.launch {
            callIssuer = withContext(Dispatchers.IO) {
                runCatching {
                    issuerStore.read()?.let { saved ->
                        val (address, code) = saved.split('\n', limit = 2)
                        TurnIssuer.parse(address, code)
                    }
                }.getOrNull()
            }
            val saved = identities.load()
            if (saved != null) open(saved)
            _starting.value = false
        }
    }

    /** Set by the activity on screen: how a signer app's screen is opened and answered. */
    @Volatile var signerBridge: app.kinclude.data.SignerBridge? = null

    /** Which way this phone signs: "key" (kept here) or the signer app's package. */
    var signedBy: String? = null
        private set

    private suspend fun open(saved: IdentityStore.Saved) {
        val signer = identities.signer(saved, context) { signerBridge }
        // A family's own relay asks each phone to sign in as its person (NIP-42); public relays never ask.
        val p = RelayPool(relays, auth = { relay, challenge ->
            signer.signEvent(22242, System.currentTimeMillis() / 1000, listOf(listOf("relay", relay), listOf("challenge", challenge)), "")
        }).also { pool = it }
        signedBy = saved.signerPackage ?: "key"
        val h = Household.open(p, signer, store, saved.name, saved.child, onChange = { changed() })
        h.start()
        _household.value = h
        KincludeService.start(context)
        changed()
    }

    /** Why setting the phone up failed, if it did: shown on the set-up screen. */
    private val _setupError = MutableStateFlow<String?>(null)
    val setupError: StateFlow<String?> = _setupError.asStateFlow()

    fun setUp(child: Boolean, name: String) {
        _setupError.value = null
        scope.launch {
            try {
                open(identities.create(child, name))
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                android.util.Log.e("Kinclude", "setting up the phone failed", t)
                _setupError.value = t.message ?: t.javaClass.simpleName
            }
        }
    }

    /** Sign in with My Signet (or another NIP-55 signer app): the key stays there. */
    suspend fun setUpWithSigner(name: String, packageName: String) {
        val bridge = signerBridge ?: throw app.kinclude.data.SignerException("Kinclude is not on screen.")
        val signer = app.kinclude.data.Nip55Signer.connect(context, bridge, packageName) { signerBridge }
        open(identities.createWithSigner(name, packageName, signer.pubkey))
    }

    /**
     * This phone as a backup file, locked with [passphrase]: its identity, its
     * household as just saved, and its relays and call servers.
     */
    suspend fun backup(passphrase: CharArray): String {
        val h = _household.value ?: throw IllegalStateException("This phone is not set up.")
        val saved = identities.load() ?: throw IllegalStateException("This phone has no identity to back up.")
        h.save()
        val data = store.load() ?: throw IllegalStateException("Nothing saved to back up.")
        val file = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            app.kinclude.core.Backup.seal(app.kinclude.core.BackupContents(saved.child, saved.name, saved.secretKey, saved.signerPackage,
                saved.pubkey, app.kinclude.core.HouseholdJson.write(data), relays, iceServers), passphrase)
        }
        return file
    }

    /** Remembers that the backup just written covers everything this phone has now. */
    fun backedUp() {
        prefs.edit().putLong("backup.at", System.currentTimeMillis()).putInt("backup.rooms", _household.value?.data?.rooms?.size ?: 0).apply()
        changed()
    }

    /** Whether this phone has something a backup does not yet hold: never backed up, or rooms since. */
    fun needsBackup(): Boolean {
        val rooms = _household.value?.data?.rooms?.size ?: return false
        return prefs.getLong("backup.at", 0) == 0L || rooms > prefs.getInt("backup.rooms", 0)
    }

    /** Sets this phone up from a backup file. Throws [app.kinclude.core.Backup.WrongPassphrase] or [app.kinclude.core.Backup.NotABackup]. */
    suspend fun restore(file: String, passphrase: CharArray) {
        val c = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { app.kinclude.core.Backup.open(file, passphrase) }
        val saved = IdentityStore.Saved(c.child, c.name, c.secretKey, c.signerPackage, c.pubkey)
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            store.save(app.kinclude.core.HouseholdJson.read(c.household)!!)
            identities.restore(saved)
        }
        if (c.relays.isNotEmpty()) relays = c.relays
        if (c.callServers.isNotEmpty()) iceServers = c.callServers
        open(identities.load()!!)
        backedUp() // after opening, so the rooms it counts are the ones the backup brought back
    }

    fun forget() {
        pairingOffer?.cancel?.invoke(); pairingOffer = null
        roomCalls.values.forEach { c -> scope.launch { c.close() } }
        roomCalls.clear()
        _household.value?.close()
        KincludeService.stop(context)
        pool?.close()
        identities.delete()
        store.delete()
        issuerStore.delete()
        callIssuer = null
        prefs.edit().remove("backup.at").remove("backup.rooms").apply()
        _household.value = null
        changed()
    }

    fun callFor(room: KincludeRoom): RoomCall = roomCalls.getOrPut(room.roomId) {
        RoomCall(room, calls, onChange = { changed() }, prepareIceServers = ::resolveCallIce).also { it.watch() }
    }

    suspend fun saveCallIssuer(address: String, code: String) {
        val issuer = TurnIssuer.parse(address, code)
        withContext(Dispatchers.IO) {
            if (issuer == null) issuerStore.delete()
            else issuerStore.write("${issuer.endpoint}\n${issuer.accessCode}")
        }
        callIssuer = issuer
    }

    private suspend fun resolveCallIce(): List<IceServer> {
        val configured = iceServers.map { WebRtcCalls.ice(it) }
        val issuer = callIssuer?.takeUnless { configured.any { server -> server.hasTurnLogin() } }
        val all = if (issuer == null) configured else
            configured.filterNot { it.isTurn() } + TurnIssuerClient.fetch(issuer).orEmpty()
        if (!relayOnly) return all
        return all.filter { it.hasTurnLogin() }
            .ifEmpty { throw CallRelayUnavailable() }
    }

    private fun IceServer.isTurn(): Boolean = urls.startsWith("turn:", true) || urls.startsWith("turns:", true)
    private fun IceServer.hasTurnLogin(): Boolean = isTurn() && !username.isNullOrBlank() && !credential.isNullOrEmpty()

    fun activeCall(): Pair<KincludeRoom, RoomCall>? {
        val h = _household.value ?: return null
        return roomCalls.entries.firstNotNullOfOrNull { (id, c) ->
            val room = h.rooms[id]
            if (room != null && c.status != RoomCall.Status.IDLE) room to c else null
        }
    }

    companion object {
        val DEFAULT_RELAYS = listOf("wss://relay.primal.net", "wss://relay.snort.social", "wss://relay.damus.io")
        val DEFAULT_ICE = listOf("stun:stun.cloudflare.com:3478")
    }
}
