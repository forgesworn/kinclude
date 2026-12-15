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
import kotlinx.coroutines.flow.stateIn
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
                val views = h.rooms.mapValues { it.value.view() }
                // A room left here is closed until its signed state removes this person or lets them back in.
                views.forEach { (id, v) -> v.state?.let { s -> leftHere.settle(id, v.removed, s.member(h.me)?.at) } }
                // No notifications from a room left here.
                notifier.check(h, views.filterKeys { it !in leftHere }, { id ->
                    !callsAllowed(id) || roomCalls[id]?.let { it.status != RoomCall.Status.IDLE } == true
                }, System.currentTimeMillis() / 1000)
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
        // A child's phone reaches no server a guardian does not run: it does not pair with one.
        check(!isChild) { "A child's phone does not pair with a call server. A parent or carer can share theirs in a room." }
        val pair = spry.pair(app.kinclude.core.SpryPairLink.parse(link, System.currentTimeMillis() / 1000))
        kotlinx.coroutines.withContext(Dispatchers.IO) { spryFile.write(pair.toJson().toString()) }
        pairingCache = pair; pairingLoaded = true; spryDropped = false
        roomCalls.snapshot().values.forEach { c -> scope.launch { runCatching { c.spry?.maintain() } } }
        changed()
    }

    /**
     * Unpair: the node forgets this phone, and every room's grant goes with it.
     * As KithMoot does, the pairing is kept when the node cannot be reached: its
     * key is the only thing that can ask the node to remove it, so this throws
     * and the phone stays paired. One difference from KithMoot: a node that
     * answers 403 no longer holds the pairing, and that counts as unpaired.
     */
    suspend fun unpairCallServer() {
        val pair = spryPairing ?: return
        spry.unpair(pair)
        // The node dropped every grant made with the pairing, so no removal is owed any more.
        prefs.all.keys.filter { it.startsWith("spry.owed.") || it.startsWith("spry.left.") || it.startsWith("spry.held.") }.let { keys -> prefs.edit().apply { keys.forEach(::remove) }.apply() }
        kotlinx.coroutines.withContext(Dispatchers.IO) { spryFile.delete() }
        pairingCache = null; spryDropped = false
        // With the pairing gone, each room only puts down what it held: nothing more is asked of the node.
        roomCalls.snapshot().values.forEach { c -> runCatching { c.spry?.unpaired() } }
        changed()
    }
    private val otherPools = java.util.concurrent.CopyOnWriteArrayList<RelayPool>()
    val calls by lazy { WebRtcCalls(context).also { it.relayOnly = relayOnly } }

    /** Whether this phone has a TURN server to carry its calls: without one, it does not offer to start them. */
    val canStartCalls: Boolean get() = callIceServers.any { it.startsWith("turn:") || it.startsWith("turns:") }

    /** The typed servers calls use: on a child's phone, its `stun:` lines only, whatever was saved or restored. */
    private val callIceServers: List<String>
        get() = if (isChild) app.kinclude.core.childTypedServers(iceServers).first else iceServers

    /**
     * Save the typed call servers. On a child's phone only `stun:` lines are kept, and
     * what was refused is said, returned here for the screen. Null when all was kept.
     */
    fun saveIceServers(lines: List<String>): String? {
        if (!isChild) { iceServers = lines.map { it.trim() }.filter { it.isNotEmpty() }; return null }
        val (kept, refused) = app.kinclude.core.childTypedServers(lines)
        iceServers = kept
        return if (refused.isEmpty()) null else
            "Not saved: ${refused.joinToString(", ") { it.substringBefore(' ') }}. On a child's phone only stun: lines are kept. A call server sees this phone's internet address, so only one a parent or carer runs is used, shared in a room."
    }

    /** Calls only through a call server: see [WebRtcCalls.relayOnly]. */
    var relayOnly: Boolean
        get() = prefs.getBoolean("relayOnly", false)
        set(value) { prefs.edit().putBoolean("relayOnly", value).apply(); calls.relayOnly = value }
    private val roomCalls = app.kinclude.core.RoomCalls()
    /** Rooms left from this phone, kept through a restart: see [LeftHere]. */
    private val leftHere = LeftHere({ prefs.getString(LeftHere.KEY, null) }) { v ->
        prefs.edit().apply { if (v == null) remove(LeftHere.KEY) else putString(LeftHere.KEY, v) }.apply()
    }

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
        openedAsChild = saved.child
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
        // Grant removals still owed for rooms this phone left: asked again at every start.
        scope.launch { runCatching { spryPairing?.let { leftRooms.settle(it) } } }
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
                saved.bunkerSigner, saved.bunkerClientKey, saved.bunkerRelays, relayOnly, hostChoices("spry.declined").sorted()), passphrase)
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
        c.relayOnly?.let { relayOnly = it }
        open(identities.load()!!)
        // Kept per person on the phone, so after opening, when this phone knows who it is.
        c.stoppedCallServers?.forEach { setHostChoice("spry.declined", it, true) }
        backedUp() // after opening, so the rooms it counts are the ones the backup brought back
    }

    /**
     * Before forgetting the phone: tell its call server, while the pairing's key is
     * still in hand, waiting up to 15 seconds. True when there is none or it
     * confirmed. False means the server may still list this phone until its owner
     * removes it there, and the person is told before they go on.
     */
    suspend fun tellCallServerForgotten(): Boolean {
        val pair = spryPairing ?: return true
        return kotlinx.coroutines.withTimeoutOrNull(15_000) { runCatching { spry.unpair(pair) }.isSuccess } ?: false
    }

    /** Delete everything on this phone. Call [tellCallServerForgotten] first. */
    fun forget() {
        pairingOffer?.cancel?.invoke(); pairingOffer = null
        roomCalls.snapshot().values.forEach { c -> scope.launch { c.close() } }
        roomCalls.clear()
        leftHere.clear()
        _household.value?.close()
        KincludeService.stop(context)
        pool?.close()
        otherPools.forEach { it.close() }; otherPools.clear()
        identities.delete()
        store.delete()
        spryFile.delete(); pairingCache = null
        prefs.edit().remove("spry.dropped").apply()
        prefs.all.keys.filter { it.startsWith("spry.share.") || it.startsWith("spry.owed.") || it.startsWith("spry.left.") || it.startsWith("spry.held.") }.let { keys -> prefs.edit().apply { keys.forEach(::remove) }.remove("spry.consent").remove("spry.declined").apply() }
        prefs.edit().remove("backup.at").remove("backup.rooms").apply()
        _household.value = null
        changed()
    }

    fun callFor(room: app.kinclude.core.CallRoom): RoomCall? =
        if (room.roomId in leftHere) null else roomCalls.getOrCreate(room.roomId) {
            RoomCall(room, calls, callIceServers.map { WebRtcCalls.ice(it) }, onChange = { changed() }).also { c ->
                c.relayOnly = { relayOnly }
                val ctx = room.callContext()
                c.spry = app.kinclude.core.RoomSpry(spry, { spryPairing }, room.roomId, ctx.deviceSk, ctx.me, ctx.device, room.madeHere && !isChild,
                    { sharesCallServer(room.roomId) }, { c.spryRoster() }, { room.removedPeople() }, { c.publishOffer(it) },
                    mayUse = ::mayUseCallServer,
                    onDropped = { if (!spryDropped) { spryDropped = true; changed() } },
                    owed = object : app.kinclude.core.SpryRemovalOwed {
                        override fun get() = prefs.getString("spry.owed.${room.roomId}", null)
                        override suspend fun set(value: String?) = persistRemoval("spry.owed.${room.roomId}", value)
                    },
                    ownForCalls = { !isChild },
                    beforeGrant = { spryPairing?.let { leftRooms.clearFor(it, room.roomId) } ?: true },
                    held = object : app.kinclude.core.SpryGrantHeld {
                        override fun get() = prefs.getString("spry.held.${room.roomId}", null)
                        override fun set(value: String?) { prefs.edit().apply { if (value == null) remove("spry.held.${room.roomId}") else putString("spry.held.${room.roomId}", value) }.apply() }
                    })
                c.watch()
            }
        }

    /** Rooms this phone has left, for calls: in this run, and those left here kept through a restart. */
    val roomsLeft: StateFlow<Set<String>> = kotlinx.coroutines.flow.combine(roomCalls.left, leftHere.rooms) { a, b -> a + b }
        .stateIn(scope, kotlinx.coroutines.flow.SharingStarted.Eagerly, emptySet())
    fun callsAllowed(roomId: String) = roomCalls.allowed(roomId) && roomId !in leftHere

    /** Rooms whose removal request this phone sent, until the signed state settles it: their chat is closed here. */
    val roomsClosedHere: StateFlow<Set<String>> get() = leftHere.rooms

    // The request may outlive the screen. Only a successful disk write allows it to start.
    private suspend fun persistRemoval(key: String, value: String?) = kotlinx.coroutines.withContext(Dispatchers.IO) {
        prefs.edit().putString(key, value).commit()
    }

    /** Grant removals owed for rooms this phone has left, kept as `spry.left.<room>`. */
    private val leftRooms by lazy {
        app.kinclude.core.SpryLeftRooms(spry, object : app.kinclude.core.SpryLeftStore {
            override fun all(): Map<String, String> = prefs.all.filterKeys { it.startsWith("spry.left.") }
                .mapNotNull { (k, v) -> (v as? String)?.let { k.removePrefix("spry.left.") to it } }.toMap()
            override suspend fun set(roomId: String, value: String?) = persistRemoval("spry.left.$roomId", value)
        }) { System.currentTimeMillis() / 1000 }
    }

    /**
     * This phone left [roomId]: its call stops, it asks for no grant there again in this
     * run, and the node is asked to drop the room's grant, the others' keys on it. What is
     * owed is written down first (`spry.left.<room>`, as `<pairing id>:<token>`, the token
     * empty when it is not known), then the node is asked; if it does not confirm, it stays
     * owed, and is settled at start-up and before any new grant, and while it is owed no
     * grant is asked for in that room. Nothing is asked when this phone never held a grant
     * there. Runs to the end even when the screen that asked is closed. Decided 15 December 2026.
     */
    suspend fun leaveRoom(roomId: String, memberSince: Long? = null, depart: suspend () -> Unit): Boolean =
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            val c = roomCalls.leave(roomId)
            changed()
            // Stop media and renewal immediately, even if the node takes a long time to answer.
            c?.let { scope.launch { it.close() } }
            val pair = spryPairing
            val recorded = pair?.let { p ->
                prefs.getString("spry.owed.$roomId", null) ?: (p.id + ":").takeIf { prefs.getString("spry.held.$roomId", null) == p.id }
            }
            // A grant request might already be in flight. Save what we know before waiting for it.
            val saved = recorded == null || leftRooms.owe(roomId, recorded)
            val entry = c?.spry?.leave() ?: recorded
            if (entry != null && (!saved || entry != recorded) && !leftRooms.owe(roomId, entry)) {
                android.widget.Toast.makeText(context, "Couldn’t save the call server change. Please try leaving again.", android.widget.Toast.LENGTH_LONG).show()
                return@withContext false
            }
            prefs.edit().remove("spry.share.$roomId").remove("spry.owed.$roomId").remove("spry.held.$roomId").apply()
            if (pair != null && entry != null) scope.launch { runCatching { leftRooms.settle(pair) } }
            if (runCatching { depart() }.isFailure) {
                android.widget.Toast.makeText(context, "Leaving didn’t go through: the request could not be sent. Please try again.", android.widget.Toast.LENGTH_LONG).show()
                changed()
                return@withContext false
            }
            // Only the room's creator can remove a member, and may be offline for days: once the
            // request is out, close the room here rather than wait for its signed state to say so.
            if (memberSince != null) leftHere.add(roomId, memberSince)
            changed()
            true
        }

    /** Whether this phone can start a call here: a TURN server typed in, its own paired server, or one shared in the room. */
    fun canStartCall(room: app.kinclude.core.CallRoom): Boolean =
        callsAllowed(room.roomId) && (canStartCalls || (spryPairing != null && !isChild) || roomCalls[room.roomId]?.spry?.available() == true)

    /** "Share my call server here", for a room this phone did not make. Kept on this phone only. */
    fun sharesCallServer(roomId: String): Boolean = prefs.getBoolean("spry.share.$roomId", false)

    /** What the saved identity says this phone is, set when it opens: the household's file says it too. */
    @Volatile private var openedAsChild: Boolean? = null
    /**
     * A phone is an adult's only when both the saved identity and the household say so. A
     * household file with its kind missing reads as an adult's (HouseholdJson), so one
     * source is not enough: anything unknown or disputed is treated as a child's.
     */
    private val isChild: Boolean get() = !app.kinclude.core.knownAdult(openedAsChild, _household.value?.data?.child)

    /**
     * Turn sharing on or off, in KithMoot's order: off takes effect on this phone
     * at once, then the node is asked to drop the room's access. False when the
     * node did not confirm: the others may keep access until the grant runs out,
     * and the screen says so. A child's phone can stop sharing, never start.
     */
    suspend fun setShareCallServer(room: app.kinclude.core.CallRoom, on: Boolean): Boolean {
        if (!callsAllowed(room.roomId)) return false
        if (on && isChild) return true
        prefs.edit().putBoolean("spry.share.${room.roomId}", on).apply()
        val s = callFor(room)?.spry
        // Off runs to the end even when the screen that asked is closed; the removal is written down before the node is asked.
        val confirmed = if (on || s == null) true else kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { s.stopSharing() }
        runCatching { s?.maintain() }
        changed()
        return confirmed
    }

    /**
     * This person's guardians, for every call-server decision: whoever the signed family
     * links say (they must both be signed, and an unlink ends them), as the rooms' own
     * rules read them. Not the pairing list, which an unlink does not change.
     */
    private val myGuardians: Set<String>
        get() = _household.value?.let { h -> h.family.guardiansOf(h.me).toSet() } ?: emptySet()

    /**
     * The per-host check, in the shape of KithMoot's `mayUse`: whether this phone may use the
     * call server at [where] that the member [host] shares. The rule is
     * [app.kinclude.core.mayUseCallServer]; this hands it what the phone knows.
     */
    fun mayUseCallServer(host: String?, where: String): Boolean {
        val h = _household.value ?: return false
        return app.kinclude.core.mayUseCallServer(app.kinclude.core.CallServerChooser(h.me, !isChild, myGuardians,
            hostChoices("spry.consent"), hostChoices("spry.declined")), host, where)
    }
    /** Whether [host] would be usable but for the person's own "stop using": what lets a child take that back. */
    fun mayUseCallServerIfNotDeclined(host: String): Boolean =
        _household.value != null && (!isChild || host in myGuardians)
    /** Whether the person on this phone can say yes to a host: an adult can; a child can only say no. */
    val choosesCallServers: Boolean get() = !isChild
    /** Kept on this phone only, each entry `<me>:<host>` as KithMoot's consent list is. */
    private fun hostChoices(key: String): Set<String> {
        val me = _household.value?.me ?: return emptySet()
        return (prefs.getStringSet(key, emptySet()) ?: emptySet()).filter { it.startsWith("$me:") }.map { it.substringAfter(':') }.toSet()
    }
    private fun setHostChoice(key: String, host: String, on: Boolean) {
        val me = _household.value?.me ?: return
        val next = (prefs.getStringSet(key, emptySet()) ?: emptySet()).toMutableSet().apply { if (on) add("$me:$host") else remove("$me:$host") }
        prefs.edit().putStringSet(key, next).apply()
    }
    /** The person's choice about a shared server, under its [app.kinclude.core.callServerChoice] key: use it, or stop using it. */
    fun setUseCallServer(choice: String, use: Boolean) {
        setHostChoice("spry.declined", choice, !use)
        if (use && !isChild) setHostChoice("spry.consent", choice, true)
        if (!use) setHostChoice("spry.consent", choice, false)
        changed()
    }

    fun activeCall(): Pair<app.kinclude.core.CallRoom, RoomCall>? {
        val h = _household.value ?: return null
        return roomCalls.snapshot().entries.firstNotNullOfOrNull { (id, c) ->
            val room: app.kinclude.core.CallRoom? = h.rooms[id] ?: h.kithmoot[id]
            if (room != null && c.status != RoomCall.Status.IDLE) room to c else null
        }
    }

    companion object {
        val DEFAULT_RELAYS = listOf("wss://relay.primal.net", "wss://relay.snort.social", "wss://relay.damus.io")
        val DEFAULT_ICE = listOf("stun:stun.cloudflare.com:3478")
    }
}
