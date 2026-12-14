package app.kinclude

import dev.forgesworn.kithmoot.crypto.hexToBytes
import dev.forgesworn.kithmoot.crypto.toHex
import android.content.Context
import app.kinclude.core.Household
import app.kinclude.core.KincludeRoom
import app.kinclude.core.RoomCall
import app.kinclude.data.FileHouseholdStore
import app.kinclude.data.IdentityStore
import app.kinclude.net.RelayPool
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

/**
 * Everything the app holds for its whole life: who this phone is, its
 * relays, its household, and the call in progress. Screens read [tick] to
 * know when to look again.
 */
class AppGraph(private val context: Context) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val identities = IdentityStore(context)
    private val store = FileHouseholdStore(context)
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

    // ------------------------------------------------------------ call server
    // A family's own call server (Spry on a node), paired from a link its owner
    // made. Never a default: without a pairing this phone uses only the call
    // servers typed in below and any a member shared in a room.
    private val spryFile = app.kinclude.data.SealedFile(java.io.File(context.filesDir, "spry-pairing.sealed"))
    val spry by lazy { app.kinclude.core.SpryClient(app.kinclude.net.SpryHttpClient()) }
    @Volatile private var pairingLoaded = false
    @Volatile private var pairingCache: app.kinclude.core.SpryPairing? = null

    /** This phone's pairing with a call server, if its person made one. */
    val spryPairing: app.kinclude.core.SpryPairing?
        get() {
            if (!pairingLoaded) {
                pairingCache = runCatching { spryFile.read()?.let { app.kinclude.core.SpryPairing.fromJson(kotlinx.serialization.json.Json.parseToJsonElement(it) as kotlinx.serialization.json.JsonObject) } }.getOrNull()
                pairingLoaded = true
            }
            return pairingCache
        }

    /** The node answered that it no longer holds this phone's pairing: said on the settings screen until the person unpairs. */
    var spryDropped: Boolean
        get() = prefs.getBoolean("spry.dropped", false)
        private set(value) { prefs.edit().putBoolean("spry.dropped", value).apply() }

    /** Pair with a call server from the link its owner made. */
    suspend fun pairCallServer(link: String) {
        val pair = spry.pair(app.kinclude.core.SpryPairLink.parse(link, System.currentTimeMillis() / 1000))
        kotlinx.coroutines.withContext(Dispatchers.IO) { spryFile.write(pair.toJson().toString()) }
        pairingCache = pair; pairingLoaded = true; spryDropped = false
        roomCalls.values.forEach { c -> scope.launch { runCatching { c.spry?.maintain() } } }
        changed()
    }

    /**
     * Unpair: the node forgets this phone, and every room's grant goes with it.
     * The pairing's key is the only thing that can ask the node to do that, so it
     * is kept until the node confirms: when it does not, this throws and the phone
     * stays paired. [anyway] removes it from this phone regardless, for a node that
     * is gone for good; the pairing then stands at the node, against its limit of
     * 16, until its owner removes it there.
     */
    suspend fun unpairCallServer(anyway: Boolean = false) {
        val pair = spryPairing ?: return
        val confirmed = runCatching { spry.unpair(pair) }
        if (confirmed.isFailure && !anyway) throw confirmed.exceptionOrNull()!!
        roomCalls.values.forEach { c -> runCatching { c.spry?.leave() } }
        kotlinx.coroutines.withContext(Dispatchers.IO) { spryFile.delete() }
        pairingCache = null; spryDropped = false
        changed()
    }
    private val otherPools = java.util.concurrent.CopyOnWriteArrayList<RelayPool>()
    val calls by lazy { WebRtcCalls(context).also { it.relayOnly = relayOnly } }

    /** Whether this phone has a TURN server to carry its calls: without one, it does not offer to start them. */
    val canStartCalls: Boolean get() = iceServers.any { it.startsWith("turn:") || it.startsWith("turns:") }

    /** Calls only through a call server: see [WebRtcCalls.relayOnly]. */
    var relayOnly: Boolean
        get() = prefs.getBoolean("relayOnly", false)
        set(value) { prefs.edit().putBoolean("relayOnly", value).apply(); calls.relayOnly = value }
    private val roomCalls = HashMap<String, RoomCall>()

    fun start() {
        scope.launch {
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

    /** A signer on another device, reached over its own relays. */
    private fun bunkerSigner(saved: IdentityStore.Saved): app.kinclude.core.Nip46Signer {
        val p = RelayPool(saved.bunkerRelays).also { otherPools += it }
        val session = app.kinclude.core.Nip46Session(saved.bunkerClientKey!!.hexToBytes(), p, onAuthUrl = ::openApproval)
        return app.kinclude.core.Nip46Signer(session, saved.bunkerSigner!!, saved.pubkey!!, saved.bunkerRelays)
    }

    /** A signer on another device asked for approval on a web page: open it. Only https pages. */
    private fun openApproval(url: String) {
        if (!url.startsWith("https://")) return
        runCatching {
            context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    private suspend fun open(saved: IdentityStore.Saved) {
        val signer = identities.signer(saved, context, { signerBridge }, ::bunkerSigner)
        // A family's own relay asks each phone to sign in as its person (NIP-42); public relays never ask.
        val auth: suspend (String, String) -> dev.forgesworn.kithmoot.protocol.NostrEvent = { relay, challenge ->
            signer.signEvent(22242, System.currentTimeMillis() / 1000, listOf(listOf("relay", relay), listOf("challenge", challenge)), "")
        }
        val p = RelayPool(relays, auth = auth).also { pool = it }
        signedBy = saved.signerPackage ?: if (saved.bunkerSigner != null) "bunker" else "key"
        // A KithMoot room keeps to the relays its link names, as the KithMoot app does, with this
        // phone's own as well. A link can name any relay: this phone signs in only to its own, so
        // a stranger's relay never learns who is asking.
        val own = relays.map { it.trimEnd('/') }.toSet()
        val h = Household.open(p, signer, store, saved.name, saved.child, onChange = { changed() }, relaysFor = { roomRelays ->
            RelayPool((roomRelays + relays).distinct(), auth = { relay, challenge ->
                check(relay.trimEnd('/') in own) { "not one of this phone's own relays" }
                auth(relay, challenge)
            }).also { otherPools += it }
        })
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
    suspend fun setUpWithSigner(child: Boolean, name: String, packageName: String) {
        val bridge = signerBridge ?: throw app.kinclude.data.SignerException("Kinclude is not on screen.")
        val signer = app.kinclude.data.Nip55Signer.connect(context, bridge, packageName, { signerBridge }, child)
        open(identities.createWithSigner(child, name, packageName, signer.pubkey))
    }

    /**
     * Sign in with a signer on another device, from its `bunker://` link: My Signet on another
     * phone, a Heartwood, or any NIP-46 bunker. The key stays there.
     */
    suspend fun setUpWithBunker(child: Boolean, name: String, text: String) {
        val link = app.kinclude.core.BunkerLink.parse(text)
            ?: throw app.kinclude.core.Nip46Exception("That is not a signer link. It starts with bunker:// and names a relay.")
        val clientKey = dev.forgesworn.kithmoot.crypto.Entropy.bytes(32)
        val p = RelayPool(link.relays)
        val session = app.kinclude.core.Nip46Session(clientKey, p, onAuthUrl = ::openApproval)
        try {
            val signer = app.kinclude.core.Nip46Signer.connect(link, session,
                perms = if (child) app.kinclude.core.NIP46_CHILD_PERMISSIONS else app.kinclude.core.NIP46_PERMISSIONS)
            open(identities.createWithBunker(child, name, signer.pubkey, signer.signer, clientKey.toHex(), link.relays))
        } finally { session.close(); p.close() }
    }

    /** A code for a signer on another device to scan or paste, answered on this phone's relays. */
    fun nostrConnectCode(): app.kinclude.core.NostrConnect = app.kinclude.core.NostrConnect.create(relays)

    /** Waits for a signer to answer [code], then signs in with it. */
    suspend fun setUpWithNostrConnect(child: Boolean, name: String, code: app.kinclude.core.NostrConnect) {
        val p = RelayPool(code.relays)
        val session = app.kinclude.core.Nip46Session(code.clientSecretKey, p, onAuthUrl = ::openApproval)
        try {
            val signer = app.kinclude.core.Nip46Signer.accept(code, session)
            open(identities.createWithBunker(child, name, signer.pubkey, signer.signer, code.clientSecretKey.toHex(), code.relays))
        } finally { session.close(); p.close() }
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
                saved.pubkey, app.kinclude.core.HouseholdJson.write(data), relays, iceServers,
                saved.bunkerSigner, saved.bunkerClientKey, saved.bunkerRelays), passphrase)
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
        val saved = IdentityStore.Saved(c.child, c.name, c.secretKey, c.signerPackage, c.pubkey, c.bunkerSigner, c.bunkerClientKey, c.bunkerRelays)
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            store.save(app.kinclude.core.HouseholdJson.read(c.household)!!)
            identities.restore(saved)
        }
        if (c.relays.isNotEmpty()) relays = c.relays
        // An empty list is a choice the person made (no call servers, not even the default): it comes back as it was.
        c.callServers?.let { iceServers = it }
        open(identities.load()!!)
        backedUp() // after opening, so the rooms it counts are the ones the backup brought back
    }

    fun forget() {
        pairingOffer?.cancel?.invoke(); pairingOffer = null
        // Tell the call server too, while the pairing's key is still in hand. Forgetting does not
        // wait on it: if the node cannot be reached the pairing stands there until its owner removes it.
        spryPairing?.let { pair -> scope.launch { kotlinx.coroutines.withTimeoutOrNull(15_000) {
            runCatching { spry.unpair(pair) }.onFailure { android.util.Log.w("Kinclude", "the call server was not told this phone is gone: ${it.message}") }
        } } }
        roomCalls.values.forEach { c -> scope.launch { c.close() } }
        roomCalls.clear()
        _household.value?.close()
        KincludeService.stop(context)
        pool?.close()
        otherPools.forEach { it.close() }; otherPools.clear()
        identities.delete()
        store.delete()
        spryFile.delete(); pairingCache = null
        prefs.edit().remove("spry.dropped").apply()
        prefs.all.keys.filter { it.startsWith("spry.share.") || it.startsWith("spry.use.") }.let { keys -> prefs.edit().apply { keys.forEach(::remove) }.apply() }
        prefs.edit().remove("backup.at").remove("backup.rooms").apply()
        _household.value = null
        changed()
    }

    fun callFor(room: app.kinclude.core.CallRoom): RoomCall = synchronized(roomCalls) {
        roomCalls.getOrPut(room.roomId) {
            RoomCall(room, calls, iceServers.map { WebRtcCalls.ice(it) }, onChange = { changed() }).also { c ->
                c.relayOnly = { relayOnly }
                val ctx = room.callContext()
                c.spry = app.kinclude.core.RoomSpry(spry, { spryPairing }, room.roomId, ctx.deviceSk, ctx.me, ctx.device, room.madeHere,
                    { sharesCallServer(room.roomId) }, { c.spryRoster() }, { room.removedPeople() }, { c.publishOffer(it) },
                    accepts = { host, from -> usesSharedCallServer(room.roomId, host, from) },
                    onDropped = { if (!spryDropped) { spryDropped = true; changed() } })
                c.watch()
            }
        }
    }

    /** Whether this phone can start a call here: a TURN server typed in, its own paired server, or one shared in the room. */
    fun canStartCall(room: app.kinclude.core.CallRoom): Boolean =
        canStartCalls || spryPairing != null || roomCalls[room.roomId]?.spry?.available() == true

    /** "Share my call server here", for a room this phone did not make. Kept on this phone only. */
    fun sharesCallServer(roomId: String): Boolean = prefs.getBoolean("spry.share.$roomId", false)

    /**
     * Turn sharing on or off. Turning it off is done only once the node has confirmed
     * it dropped the room's access: until then the others can still call through it,
     * so the switch stays on and this throws for the screen to say so.
     */
    suspend fun setShareCallServer(room: app.kinclude.core.CallRoom, on: Boolean) {
        val s = callFor(room).spry
        if (!on && s != null) s.stopSharing()
        prefs.edit().putBoolean("spry.share.${room.roomId}", on).apply()
        runCatching { s?.maintain() }
        changed()
    }

    /**
     * Whether this phone uses the call server at [host] that [from] shares in a room.
     * Whoever runs it sees this phone's internet address, so an adult is asked, per
     * room and per host, and the answer is kept on this phone. A child's phone follows
     * [CHILD_SHARED_CALL_SERVER].
     */
    fun usesSharedCallServer(roomId: String, host: String, from: String): Boolean {
        val h = _household.value ?: return false
        if (h.data.child) return when (CHILD_SHARED_CALL_SERVER) {
            app.kinclude.core.ChildSharedServerRule.GUARDIAN_ONLY -> h.data.guardians.any { it.pk == from }
            app.kinclude.core.ChildSharedServerRule.NEVER -> false
            app.kinclude.core.ChildSharedServerRule.ASK_CHILD -> host in agreedCallServers(roomId)
        }
        return host in agreedCallServers(roomId)
    }
    /** Whether the person on this phone is the one who decides about shared call servers. */
    val asksAboutSharedCallServers: Boolean
        get() = _household.value?.data?.child != true || CHILD_SHARED_CALL_SERVER == app.kinclude.core.ChildSharedServerRule.ASK_CHILD
    private fun agreedCallServers(roomId: String): Set<String> = prefs.getStringSet("spry.use.$roomId", emptySet()) ?: emptySet()
    fun setUseSharedCallServer(roomId: String, host: String, use: Boolean) {
        val next = agreedCallServers(roomId).toMutableSet().apply { if (use) add(host) else remove(host) }
        prefs.edit().putStringSet("spry.use.$roomId", next).apply()
        changed()
    }

    fun activeCall(): Pair<app.kinclude.core.CallRoom, RoomCall>? {
        val h = _household.value ?: return null
        return roomCalls.entries.firstNotNullOfOrNull { (id, c) ->
            val room: app.kinclude.core.CallRoom? = h.rooms[id] ?: h.kithmoot[id]
            if (room != null && c.status != RoomCall.Status.IDLE) room to c else null
        }
    }

    companion object {
        val DEFAULT_RELAYS = listOf("wss://relay.primal.net", "wss://relay.snort.social", "wss://relay.damus.io")
        val DEFAULT_ICE = listOf("stun:stun.cloudflare.com:3478")
        /**
         * OPEN DESIGN CHOICE, not settled: what a child's phone does with a call server
         * shared in a room. As built, it uses only one that its own guardian shares, and
         * nobody else's. The other rules are in [app.kinclude.core.ChildSharedServerRule].
         */
        val CHILD_SHARED_CALL_SERVER = app.kinclude.core.ChildSharedServerRule.GUARDIAN_ONLY
    }
}
