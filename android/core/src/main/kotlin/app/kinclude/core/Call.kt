package app.kinclude.core

import dev.forgesworn.kithmoot.crypto.Entropy
import dev.forgesworn.kithmoot.crypto.Nip44
import dev.forgesworn.kithmoot.crypto.Schnorr
import dev.forgesworn.kithmoot.crypto.hexToBytes
import dev.forgesworn.kithmoot.crypto.toHex
import dev.forgesworn.kithmoot.protocol.CallBell
import dev.forgesworn.kithmoot.protocol.CallBellState
import dev.forgesworn.kithmoot.protocol.CallMembership
import dev.forgesworn.kithmoot.protocol.EpochKeys
import dev.forgesworn.kithmoot.protocol.Events
import dev.forgesworn.kithmoot.protocol.KIND_ROOM_DESCRIPTOR
import dev.forgesworn.kithmoot.protocol.NostrEvent
import dev.forgesworn.kithmoot.protocol.SpryOffer
import dev.forgesworn.kithmoot.protocol.TrackRef
import dev.forgesworn.kithmoot.protocol.decodeSpryDescriptor
import dev.forgesworn.kithmoot.protocol.encodeSpryDescriptor
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.math.abs

/**
 * Voice and video calls on KithMoot's call model (protocol §8), so a call
 * crosses between Kinclude and KithMoot:
 *
 * - **Who is on a call** is the roster's `call` field ([RoomRoster]).
 * - **Ringing** is KithMoot's call bells (kind 1464): `start`, `answer`, `end`.
 * - **Signals** are KithMoot's call signalling profile 1: kind 20462 inside
 *   21059, `roomId` the stable room id, or the epoch id for a device that
 *   says it speaks profile 2, which is how KithMoot's Android app reads them.
 * - **Negotiation** is "perfect negotiation": the lower device key is polite.
 *
 * Kinclude's own rules stay on top: the join is recorded in the room's
 * history before anything else goes out, and in a family room a phone only
 * connects to readers. WebRTC itself sits behind [CallEnvironment].
 */
const val SIGNAL_KIND = 20462
const val SIGNAL_WRAP_KIND = 21059
const val SIGNAL_EXPIRY_SECONDS = 60L
const val SIGNAL_STALE_SECONDS = 20L
/** A device on a call whose roster has not shown it after this long is not waited for. */
const val CALL_LOOK_MS = 2_500L
/** The polite side offers too, if nothing came from the other in this time. */
const val POLITE_OFFER_MS = 3_000L
/** A bell answers a call that began no longer ago than this. */
const val ANSWER_WINDOW_SECONDS = 120L

data class SignalBody(val type: String, val roomId: String, val sdp: String? = null, val candidate: String? = null)
data class ReceivedSignal(val from: String, val id: String, val body: SignalBody)

/** KithMoot call signalling profile 1. */
fun encodeSignal(deviceSk: ByteArray, recipient: String, body: SignalBody, now: Long): NostrEvent {
    val content = buildJsonObject {
        put("type", body.type); put("roomId", body.roomId)
        body.sdp?.let { put("sdp", it) }; body.candidate?.let { put("candidate", it) }
    }
    val inner = Events.sign(deviceSk, SIGNAL_KIND, now,
        listOf(listOf("p", recipient), listOf("call-id", body.roomId), listOf("alt", "KithMoot call signalling"), listOf("kithmoot", "1")), content.toString())
    val throwaway = Entropy.bytes(32)
    try {
        return Events.sign(throwaway, SIGNAL_WRAP_KIND, now, listOf(listOf("p", recipient), listOf("expiration", (now + SIGNAL_EXPIRY_SECONDS).toString())),
            Nip44.encrypt(inner.toCompactJson(), Nip44.conversationKey(throwaway, recipient.hexToBytes())))
    } finally { throwaway.fill(0) }
}

/** A signal for this device in this room, under either of its ids. Fields
 *  this profile does not use (`seq`, `re`, `tier`) are ignored. */
fun decodeSignal(wrap: NostrEvent, deviceSk: ByteArray, roomIds: Set<String>, now: Long): ReceivedSignal? = runCatching {
    if (wrap.kind != SIGNAL_WRAP_KIND || wrap.content.length > 131_072 || wrap.tags.size > 16) return null
    val me = Schnorr.publicKeyHex(deviceSk)
    if (wrap.tagValue("p") != me || !Events.verify(wrap)) return null
    val inner = NostrEvent.fromJson(Json.parseToJsonElement(Nip44.decrypt(wrap.content, Nip44.conversationKey(deviceSk, wrap.pubkey.hexToBytes()))))
    if (inner.kind != SIGNAL_KIND || !Events.verify(inner) || abs(inner.createdAt - now) > SIGNAL_STALE_SECONDS) return null
    if (inner.tagValue("p") != me) return null
    val b = Json.parseToJsonElement(inner.content).jsonObject
    fun s(k: String) = b[k]?.jsonPrimitive?.contentOrNull
    val roomId = s("roomId")?.lowercase()?.takeIf { it in roomIds } ?: return null
    val callIds = inner.tags.filter { it.firstOrNull() == "call-id" }
    if (callIds.size > 1 || (callIds.size == 1 && callIds[0].getOrNull(1)?.lowercase() != roomId)) return null
    val type = s("type")?.takeIf { it == "offer" || it == "answer" || it == "ice" } ?: return null
    val sdp = s("sdp")?.takeIf { it.length <= 65_536 }
    val candidate = s("candidate")?.takeIf { it.length <= 4_096 }
    if (type != "ice" && sdp == null) return null
    if (type == "ice" && candidate == null) return null
    ReceivedSignal(inner.pubkey, inner.id, SignalBody(type, roomId, sdp, candidate))
}.getOrNull()

/** The `o=` session id of a description: a new one means the other phone started afresh. */
fun sdpSession(sdp: String?): String? = sdp?.lineSequence()?.firstOrNull { it.startsWith("o=") }?.split(' ')?.getOrNull(1)

/** A call somebody rang for, and still rings. */
data class Ring(val call: String, val from: String, val since: Long)

/** How long after a call begins a phone still rings for it. */
const val RING_SECONDS = 60L

/**
 * Whether this phone rings for its room's call: somebody else is on it, it
 * began within the last minute, and this phone's person is not already on
 * it, here or on another of their devices. A person who answers on one
 * device stops the rest ringing.
 */
fun shouldRing(call: CallNow?, me: String, reading: Boolean, onThisPhone: Boolean, now: Long): Boolean {
    if (call == null || !reading || onThisPhone) return false
    if (call.on.any { it.participant == me }) return false
    val others = call.on.filter { it.participant != me }
    return others.isNotEmpty() && now - others.minOf { it.at } <= RING_SECONDS
}


/**
 * Whether a room's bells still ring here: somebody else's `start` within the
 * last minute, with no `end`, and no `answer` from this person on any of
 * their devices, in either app.
 */
fun ringFromBells(bells: List<CallBell>, me: String, now: Long, participantOf: (String) -> String?): Ring? {
    fun who(b: CallBell) = b.participant ?: participantOf(b.device)
    return bells.groupBy { it.call.id }.mapNotNull { (id, list) ->
        if (list.any { it.state == CallBellState.END }) return@mapNotNull null
        if (list.any { it.state == CallBellState.ANSWER && who(it) == me }) return@mapNotNull null
        val start = list.filter { it.state == CallBellState.START }.mapNotNull { b -> who(b)?.takeIf { it != me }?.let { b to it } }
            .minByOrNull { it.first.call.since } ?: return@mapNotNull null
        Ring(id, start.second, start.first.call.since).takeIf { now - it.since <= RING_SECONDS }
    }.maxByOrNull { it.since }
}

// ---------------------------------------------------------------- the call

data class IceServer(val urls: String, val username: String? = null, val credential: String? = null)

/** A call that could not be started, in words for the person. */
class CallException(message: String) : Exception(message)

/** One peer connection, as the call needs it. The app wraps WebRTC's
 *  callback API in these suspend functions. */
interface PeerConnectionPort {
    suspend fun createOffer(): String
    suspend fun createAnswer(): String
    suspend fun setLocal(type: String, sdp: String)
    suspend fun setRemote(type: String, sdp: String)
    suspend fun addIceCandidate(json: String)
    val hasRemote: Boolean
    val state: String
    fun close()
    var onIceCandidate: ((String) -> Unit)?
    var onRemoteMedia: ((Any?) -> Unit)?
    var onStateChange: (() -> Unit)?
    /** The connection's negotiation state, in WebRTC's words: "stable",
     *  "have-local-offer", "have-remote-offer" and so on. */
    val signaling: String get() = "stable"
    /** Call servers for the next gathering: a call server's login runs out
     *  every few minutes, so a live call takes fresh ones. */
    fun setIceServers(servers: List<IceServer>) {}
    /** Gather again with the current call servers; the next offer carries
     *  new ICE credentials. */
    fun restartIce() {}
    /** Drop an offer of our own that crossed one from the other phone. */
    suspend fun rollback() {}
    /** The other phone's description, as last set. */
    val remoteSdp: String? get() = null
    /** What this phone sends on this connection: its media, or nothing, every
     *  section inactive so nothing comes back either. Takes effect at the
     *  next offer or answer. */
    fun attach(local: LocalMedia?) {}
}

interface LocalMedia {
    /** The id of each track this phone sends, by KithMoot role: `mic`, `camera`. */
    val trackIds: Map<String, String> get() = emptyMap()
    fun setMuted(muted: Boolean)
    fun setCameraOff(off: Boolean)
    fun stop()
}

interface CallEnvironment {
    suspend fun startLocal(video: Boolean): LocalMedia
    fun createPeerConnection(iceServers: List<IceServer>, local: LocalMedia?): PeerConnectionPort
}

/** What a call needs from its room: a family room or a KithMoot room. */
interface CallRoom {
    val roomId: String
    val roster: RoomRoster
    fun callContext(): CallContext
    fun subscribe(listener: () -> Unit): () -> Unit
    /** Write a join or a leave into the room's history, acknowledged. */
    suspend fun recordCall(call: String, join: Boolean, video: Boolean) {}
    /** The call the room's history says is on, if any. */
    suspend fun recordedCall(): String? = null
    suspend fun ringBell(state: CallBellState, call: CallMembership)
    fun removedPeople(): Set<String> = emptySet()
    /** Whether this phone made the room, so shares its call server here without asking. */
    val madeHere: Boolean get() = false
}

data class CallPeer(val device: String, val participant: String, val video: Boolean, val connection: String, val media: Any?)
data class OnCall(val participant: String, val device: String, val video: Boolean)

/** A call as the roster shows it: how many are on it, since when. */
data class LiveCall(val id: String, val devices: Int, val since: Long)

/** The room's calls in KithMoot's order: most on it, then oldest, then lowest id. */
fun liveCalls(entries: List<Pair<String, CallMembership>>): List<LiveCall> =
    entries.groupBy { it.second.id }.map { (id, l) -> LiveCall(id, l.map { it.first }.distinct().size, l.minOf { it.second.since }) }
        .sortedWith(compareByDescending<LiveCall> { it.devices }.thenBy { it.since }.thenBy { it.id })

/** The room creator can be offline. A local leave takes effect before the next signed membership update. */
class RoomCalls {
    private val calls = mutableMapOf<String, RoomCall>()
    private val departed = MutableStateFlow<Set<String>>(emptySet())
    val left = departed.asStateFlow()

    fun allowed(id: String) = id !in left.value
    @Synchronized operator fun get(id: String) = calls[id]
    @Synchronized fun snapshot() = calls.toMap()
    @Synchronized fun getOrCreate(id: String, create: () -> RoomCall): RoomCall? =
        if (!allowed(id)) null else calls.getOrPut(id, create)

    @Synchronized fun leave(id: String): RoomCall? {
        departed.value += id
        return calls.remove(id)?.also { it.retire() }
    }

    @Synchronized fun clear() {
        calls.values.forEach { it.retire() }
        calls.clear()
        departed.value = emptySet()
    }
}

/**
 * A mesh call in a room. The join is recorded first; a phone connects only to
 * devices the roster shows on its call and the room admits; the call follows
 * the room's key set; two calls started at once become one.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RoomCall(
    private val room: CallRoom,
    private val env: CallEnvironment,
    iceServers: List<IceServer> = emptyList(),
    private val heartbeatMs: Long = 30_000,
    private val onChange: (() -> Unit)? = null,
    private val lookMs: Long = CALL_LOOK_MS,
    private val politeOfferMs: Long = POLITE_OFFER_MS,
) {
    enum class Status { IDLE, JOINING, ON }

    @Volatile var status = Status.IDLE; private set
    @Volatile var id: String? = null; private set
    @Volatile var video = false; private set
    @Volatile var muted = false; private set
    @Volatile var cameraOff = false; private set
    @Volatile var ended: String? = null
    /** A family's call server for this room, when this phone has one or a member shared one. */
    @Volatile var spry: RoomSpry? = null
    /** "Always relay calls": a call then needs a server that relays, and is not started without one. */
    @Volatile var relayOnly: () -> Boolean = { false }
    /** What the call's screen should say about how this call is carried, when it is not as the person set it up. */
    @Volatile var notice: String? = null; private set
    private var local: LocalMedia? = null
    private var since = 0L
    private val typed: List<IceServer> = iceServers
    @Volatile private var iceServers: List<IceServer> = iceServers

    private val engine = Dispatchers.Default.limitedParallelism(1)
    /** A connection's work that fails (WebRTC refusing a closed one, say) is logged, never left to stop the app. */
    private val scope = CoroutineScope(SupervisorJob() + engine + CoroutineExceptionHandler { _, t -> System.err.println("kinclude: call: $t") })
    private class Peer(val device: String, val participant: String, var pc: PeerConnectionPort) {
        var media: Any? = null; var offered = false; val pendingIce = ArrayList<String>()
        /** Whether this phone's media goes on this connection: both on the same call. */
        var sending = false
        /** A change to what this connection carries, waiting for the negotiation in hand to finish. */
        var renegotiate = false
        /** The other device's newest roster entry seen, by time. */
        var heard = 0L
        var offerIn: String? = null; var answerOut: String? = null; var offerOut: String? = null
        var resend: Job? = null; var politeWait: Job? = null
        /** Closed: its connection is gone, and nothing may touch it again. Work that
         *  was waiting on it when it closed stops at its next step. */
        var closed = false
    }
    private val peers = LinkedHashMap<String, Peer>()
    private val pendingOffers = HashMap<String, Pair<SignalBody, Long>>()
    private val seenSignals = HashSet<String>()
    private var unwatchSignals: (() -> Unit)? = null
    private var unwatchRoom: (() -> Unit)? = null
    private var descriptors: Pair<String, () -> Unit>? = null
    private var releaseRoster: (() -> Unit)? = null
    private var opens = 0
    private var releaseOpen: (() -> Unit)? = null
    private var heartbeat: Job? = null
    private var rosterDevices: Set<String> = emptySet()

    private fun ctx() = room.callContext()
    private fun changed() { onChange?.invoke() }

    @Volatile private var retired = false

    internal fun retire() {
        retired = true
        spry?.retire()
    }

    private fun checkOpen() {
        if (retired) throw CallException("You have left this room.")
    }

    fun watch() {
        scope.launch {
            if (unwatchRoom == null) unwatchRoom = room.subscribe { scope.launch { onRoomChange() } }
            watchDescriptors()
        }
    }

    /**
     * The room is on screen, with Kinclude in front. Until the returned
     * function is called this phone shows as here, as a KithMoot phone sees
     * it, and keeps a silent connection to every device present that the
     * room admits, as KithMoot's own app does. Nothing is sent or received
     * on it until both ends are on the same call.
     */
    fun open(): () -> Unit {
        scope.launch {
            if (retired) return@launch
            if (opens++ == 0) {
                if (unwatchRoom == null) unwatchRoom = room.subscribe { scope.launch { onRoomChange() } }
                watchDescriptors()
                releaseOpen = room.roster.hold()
                startMesh()
                reconcile()
            }
        }
        var released = false
        return {
            if (!released) {
                released = true
                scope.launch {
                    if (--opens == 0) {
                        releaseOpen?.invoke(); releaseOpen = null
                        if (status == Status.IDLE) stopMesh()
                    }
                }
            }
        }
    }

    // Not while joining: nothing is signalled before the join is recorded.
    private fun meshing() = opens > 0 || status == Status.ON

    private fun startMesh() {
        if (unwatchSignals != null) return
        val c = ctx()
        unwatchSignals = c.transport.subscribe(listOf(Filter.of(SIGNAL_WRAP_KIND, p = c.device)), { e -> scope.launch { onSignal(e) } })
    }

    private fun stopMesh() {
        unwatchSignals?.invoke(); unwatchSignals = null
        peers.values.forEach { close(it) }
        peers.clear(); pendingOffers.clear()
    }

    /** Another member's call server, from the room's descriptors (kind 20465). */
    private fun watchDescriptors() {
        val e = runCatching { ctx().epoch }.getOrNull()
        if (e == null) { descriptors?.second?.invoke(); descriptors = null; return }
        if (descriptors?.first == e.id) return
        descriptors?.second?.invoke()
        descriptors = e.id to ctx().transport.subscribe(listOf(Filter.of(KIND_ROOM_DESCRIPTOR, d = e.id)), { ev -> scope.launch { onDescriptor(ev) } })
    }

    private fun onDescriptor(ev: NostrEvent) {
        val c = ctx(); val e = c.epoch ?: return
        if (ev.pubkey == c.device) return
        val d = decodeSpryDescriptor(ev, e, c.roomId, c.now(), null) ?: return
        if (!c.admits(d.participant)) return
        spry?.onSharedOffer(d, ev.id)
    }

    /** Put this phone's call server in the room, for the others to use. */
    suspend fun publishOffer(offer: SpryOffer) = withContext(engine) {
        val c = ctx(); val e = c.epoch ?: return@withContext
        c.transport.publish(encodeSpryDescriptor(offer, e, c.me, c.credential, c.deviceSk, c.now()))
    }

    /** The devices on calls here now, as the roster shows them, admitted only. */
    private fun onCalls(): List<Present> {
        val c = ctx()
        return room.roster.present().filter { it.entry.call != null && c.admits(it.entry.participant) }
    }

    suspend fun onCall(): List<OnCall> = withContext(engine) {
        val mine = id
        val live = onCalls()
        val which = mine ?: liveCalls(live.map { it.entry.device to it.entry.call!! }).firstOrNull()?.id
        live.filter { it.entry.call?.id == which }.map { OnCall(it.entry.participant, it.entry.device, it.entry.tracks.any { t -> t.role == "camera" }) }
    }

    suspend fun peers(): List<CallPeer> = withContext(engine) {
        val present = room.roster.present().associateBy { it.entry.device }
        // The call's own connections; the silent ones to people not on it are not the call's.
        peers.values.filter { it.sending }.map { CallPeer(it.device, it.participant, present[it.device]?.entry?.tracks?.any { t -> t.role == "camera" } ?: false, it.pc.state, it.media) }
    }

    private fun tracks(): List<TrackRef> {
        val l = local ?: return emptyList()
        return listOfNotNull(
            l.trackIds["mic"]?.let { TrackRef(it, "mic", muted = if (muted) true else null) },
            l.trackIds["camera"]?.takeIf { video }?.let { TrackRef(it, "camera") },
        )
    }

    /** Join, or start, the room's call. The join is recorded, and the relay
     *  has acknowledged it, before the roster, bells, signals or media go anywhere. */
    suspend fun join(withVideo: Boolean) = withContext(engine) {
        checkOpen()
        if (status != Status.IDLE) return@withContext
        if (ctx().epoch == null) throw IllegalStateException("You cannot join this call: you cannot read this room at the moment.")
        if (unwatchRoom == null) unwatchRoom = room.subscribe { scope.launch { onRoomChange() } }
        watchDescriptors()
        status = Status.JOINING; ended = null; changed()
        val fresh = !room.roster.held()
        releaseRoster = room.roster.hold()
        try {
            // A call server another member shared arrives in the room's descriptors: give it a moment.
            spry?.let { s -> val until = System.currentTimeMillis() + lookMs; while (!retired && !s.available() && System.currentTimeMillis() < until) delay(100) }
            iceServers = typed + (spry?.let { runCatching { it.prepare() }.getOrDefault(emptyList()) } ?: emptyList())
            // A call server that should have carried this call and did not answer is said, not hidden.
            val relays = iceServers.any { it.urls.startsWith("turn:") || it.urls.startsWith("turns:") }
            val trouble = spry?.problem
            if (relayOnly() && !relays) throw CallException(
                (trouble ?: "This phone has no call server that can relay a call.") + " \"Always relay calls\" is on, so the call was not started.")
            // Said whenever "Always relay calls" is off, not only after a failure: the call may go directly. Decided by the owner, 15 December 2026.
            notice = if (relayOnly()) null else listOfNotNull(trouble?.takeIf { !relays },
                "\"Always relay calls\" is off, so this call can go directly between the phones, and each can then see the other's internet address.").joinToString(" ")
            checkOpen()
            local = env.startLocal(withVideo)
            checkOpen()
            video = withVideo
            // A roster only just held has not heard anyone yet: give it a moment.
            if (fresh) { val until = System.currentTimeMillis() + lookMs; while (!retired && onCalls().isEmpty() && System.currentTimeMillis() < until) delay(100) }
            checkOpen()
            val live = liveCalls(onCalls().map { it.entry.device to it.entry.call!! })
            id = live.firstOrNull()?.id ?: room.recordedCall() ?: Entropy.bytes(16).toHex()
            since = ctx().now()
            room.recordCall(id!!, join = true, video = withVideo)
            checkOpen()
        } catch (t: Throwable) {
            local?.stop(); local = null; status = Status.IDLE; id = null; releaseRoster?.invoke(); releaseRoster = null; changed(); throw t
        }
        status = Status.ON
        startMesh()
        room.roster.set(CallMembership(id!!, since), tracks())
        bell(joining = true)
        heartbeat = scope.launch { while (isActive) { delay(heartbeatMs); beat() } }
        reconcile()
        changed()
    }

    private suspend fun beat() {
        if (retired) return
        spry?.let { s -> runCatching { s.renew() }.getOrNull()?.let { fresh -> applyIceServers(typed + fresh) } }
        reconcile(); changed()
    }

    /** `start` for a call nobody else here carries, `answer` for one that began in the last two minutes, `end` for the last one out. */
    private suspend fun bell(joining: Boolean) {
        val call = id ?: return
        val others = onCalls().filter { it.entry.call?.id == call }
        val state = when {
            joining && others.isEmpty() -> CallBellState.START
            joining && ctx().now() - others.minOf { it.entry.call!!.since } <= ANSWER_WINDOW_SECONDS -> CallBellState.ANSWER
            !joining && others.isEmpty() -> CallBellState.END
            else -> return
        }
        runCatching { room.ringBell(state, CallMembership(call, since)) }
    }

    private suspend fun switchTo(call: String) {
        if (status != Status.ON || call == id) return
        id = call
        room.recordCall(call, join = true, video = video)
        room.roster.set(CallMembership(call, since), tracks())
        reconcile()
        changed()
    }

    /** Who this phone keeps a connection to: every device present that the room admits, while it meshes. */
    private fun allowed(): Map<String, Present> {
        val c = ctx()
        if (!meshing() || c.epoch == null) return emptyMap()
        return room.roster.present().filter { c.admits(it.entry.participant) }.associateBy { it.entry.device }
    }

    /** Media goes to a device only when both are on the same call. */
    private fun sendsTo(p: Present?): Boolean = status == Status.ON && id != null && p?.entry?.call?.id == id

    private fun close(peer: Peer) {
        if (peer.closed) return
        peer.closed = true
        peer.resend?.cancel(); peer.politeWait?.cancel(); peer.pc.close()
    }

    private suspend fun reconcile() {
        if (status == Status.ON) {
            // Two calls started at once: everyone moves to the one KithMoot would pick.
            val top = liveCalls(onCalls().map { it.entry.device to it.entry.call!! } + (ctx().device to CallMembership(id!!, since))).first()
            if (top.id != id) { switchTo(top.id); return }
        }
        val ok = allowed()
        peers.keys.filter { it !in ok }.forEach { peers.remove(it)?.let(::close) }
        if (!meshing()) return
        // What each connection carries follows who is on this phone's call.
        for (peer in peers.values.toList()) {
            if (peer.closed) continue
            // The other device announced itself again, perhaps only now listening: an offer of ours still
            // unanswered goes again at once rather than at its next retry.
            val at = ok[peer.device]?.entry?.updatedAt ?: 0L
            if (at > peer.heard) {
                val first = peer.heard == 0L
                peer.heard = at
                val out = peer.offerOut
                if (!first && out != null && peer.pc.signaling == "have-local-offer") send(peer.device, "offer", sdp = out)
                if (peer.closed) continue
            }
            val want = sendsTo(ok[peer.device])
            if (want != peer.sending) { peer.sending = want; peer.pc.attach(if (want) local else null); renegotiate(peer) }
        }
        val me = ctx().device
        val t = ctx().now()
        pendingOffers.entries.removeAll { t - it.value.second > SIGNAL_STALE_SECONDS }
        for ((device, p) in ok) {
            if (device in peers) continue
            val peer = makePeer(device, p.entry.participant)
            val waiting = pendingOffers.remove(device)
            if (waiting != null) { scope.launch { onOffer(peer, waiting.first.sdp!!) }; continue }
            if (me > device) scope.launch { offer(peer) }
            else peer.politeWait = scope.launch { delay(politeOfferMs); if (!peer.closed && !peer.pc.hasRemote && !peer.offered) offer(peer) }
        }
    }

    private fun makePeer(device: String, participant: String): Peer {
        val peer = Peer(device, participant, env.createPeerConnection(iceServers, null))
        wire(peer)
        peers[device] = peer
        peer.sending = sendsTo(room.roster.present().firstOrNull { it.entry.device == device })
        peer.pc.attach(if (peer.sending) local else null)
        return peer
    }

    /** Offer again, so the other phone learns what this connection now carries. */
    private suspend fun renegotiate(peer: Peer) {
        if (peer.closed) return
        if (!peer.offered && !peer.pc.hasRemote) return // the first offer or answer will carry it
        if (peer.pc.signaling != "stable") { peer.renegotiate = true; return }
        peer.renegotiate = false
        runCatching { sendOffer(peer, peer.pc.createOffer()) }
    }

    private fun wire(peer: Peer) {
        peer.pc.onIceCandidate = { json -> scope.launch { send(peer.device, "ice", candidate = json) } }
        peer.pc.onRemoteMedia = { m -> peer.media = m; changed() }
        peer.pc.onStateChange = { changed() }
    }

    /** New call servers, for example a fresh login before the old one runs
     *  out. Every live connection takes them and restarts ICE. */
    suspend fun updateIceServers(servers: List<IceServer>) = withContext(engine) { applyIceServers(servers) }

    private suspend fun applyIceServers(servers: List<IceServer>) {
        iceServers = servers
        for (peer in peers.values.toList()) {
            if (peer.closed) continue
            peer.pc.setIceServers(servers)
            if (peer.pc.hasRemote && peer.pc.signaling == "stable") runCatching {
                peer.pc.restartIce()
                sendOffer(peer, peer.pc.createOffer())
            }
        }
    }

    /** The other side's id for this room: the stable id, or the epoch id for a
     *  device that speaks profile 2 (KithMoot's Android app reads that one). */
    private fun signalRoom(device: String): String {
        val c = ctx()
        val entry = room.roster.present().firstOrNull { it.entry.device == device }?.entry
        return if (entry?.callProfile == 2) c.epoch?.id ?: c.roomId else c.roomId
    }

    private suspend fun send(device: String, type: String, sdp: String? = null, candidate: String? = null) {
        val c = ctx()
        c.transport.publish(encodeSignal(c.deviceSk, device, SignalBody(type, signalRoom(device), sdp, candidate), c.now()))
    }

    private suspend fun offer(peer: Peer) {
        if (peer.closed || peer.offered) return
        peer.offered = true
        sendOffer(peer, peer.pc.createOffer())
    }

    /** Send an offer, and again at 1, 2, 4 and 8 seconds, then every 8, until it is answered. */
    private suspend fun sendOffer(peer: Peer, sdp: String) {
        if (peer.closed) return
        peer.pc.setLocal("offer", sdp)
        // Closed while the description was being set: the offer is for a connection that is gone.
        if (peer.closed) return
        peer.offerOut = sdp
        send(peer.device, "offer", sdp = sdp)
        peer.resend?.cancel()
        peer.resend = scope.launch {
            var wait = 1_000L
            repeat(16) {
                delay(wait); wait = minOf(wait * 2, 8_000L)
                // Closed first: a closed connection's state must not be read.
                if (peer.closed || peers[peer.device] !== peer || peer.offerOut != sdp || peer.pc.signaling != "have-local-offer") return@launch
                send(peer.device, "offer", sdp = sdp)
            }
        }
    }

    private suspend fun onOffer(start: Peer, sdp: String) {
        var peer = start
        // The same offer again: the answer was lost; send it again.
        if (sdp == peer.offerIn && peer.answerOut != null) { send(peer.device, "answer", sdp = peer.answerOut); return }
        // A new session from the other phone: it started afresh, so does this one.
        val before = sdpSession(peer.pc.remoteSdp)
        if (before != null && before != sdpSession(sdp)) {
            close(peer)
            val sending = peer.sending
            peer = Peer(peer.device, peer.participant, env.createPeerConnection(iceServers, null)).also { wire(it); peers[it.device] = it }
            peer.sending = sending; peer.pc.attach(if (sending) local else null)
        }
        if (peer.pc.signaling == "have-local-offer") {
            // Offers crossed: the lower device is polite and gives way; the other keeps its own.
            if (ctx().device > peer.device) return
            peer.pc.rollback()
            if (peer.closed) return
            peer.resend?.cancel()
            peer.renegotiate = true // what our own offer would have said still needs saying
        }
        peer.politeWait?.cancel()
        if (peer.closed) return
        peer.pc.setRemote("offer", sdp)
        flushIce(peer)
        if (peer.closed) return
        val answer = peer.pc.createAnswer()
        if (peer.closed) return
        peer.pc.setLocal("answer", answer)
        if (peer.closed) return
        peer.offerIn = sdp; peer.answerOut = answer
        send(peer.device, "answer", sdp = answer)
        if (peer.renegotiate) renegotiate(peer)
    }

    private suspend fun flushIce(peer: Peer) {
        val queued = peer.pendingIce.toList().also { peer.pendingIce.clear() }
        for (c in queued) { if (peer.closed) return; runCatching { peer.pc.addIceCandidate(c) } }
    }

    private suspend fun onSignal(e: NostrEvent) {
        val c = ctx()
        val ids = setOfNotNull(c.roomId, c.epoch?.id)
        val s = decodeSignal(e, c.deviceSk, ids, c.now()) ?: return
        if (!seenSignals.add(s.id)) return
        val peer = peers[s.from]?.takeIf { !it.closed }
        if (peer == null) {
            // An offer can beat its sender's roster entry; keep it until the
            // roster says who it is from. Never answer blind.
            if (s.body.type == "offer") pendingOffers[s.from] = s.body to c.now()
            return
        }
        runCatching {
            when (s.body.type) {
                "offer" -> onOffer(peer, s.body.sdp!!)
                "answer" -> if (peer.pc.signaling == "have-local-offer") {
                    peer.resend?.cancel()
                    peer.pc.setRemote("answer", s.body.sdp!!); flushIce(peer)
                    if (peer.closed) return
                    if (peer.renegotiate) renegotiate(peer)
                }
                "ice" -> if (peer.pc.hasRemote) peer.pc.addIceCandidate(s.body.candidate!!) else peer.pendingIce += s.body.candidate!!
            }
        }
        changed()
    }

    private suspend fun onRoomChange() {
        if (status != Status.IDLE && ctx().epoch == null) { leaveNow("You can no longer read this room, so you left its call."); return }
        watchDescriptors()
        val devices = room.roster.present().map { it.entry.device }.toSet()
        if (devices != rosterDevices) { rosterDevices = devices; spry?.let { s -> scope.launch { runCatching { s.maintain() } } } }
        reconcile()
        changed()
    }

    /** The rows a call server registers and vouches for: everyone present, this phone too. */
    fun spryRoster(): List<SpryRosterRow> {
        val c = ctx()
        return room.roster.present().map { SpryRosterRow(it.entry.participant, it.entry.device, it.entry.spryKey, it.entry.agent) } +
            SpryRosterRow(c.me, c.device, room.roster.spryKey, false)
    }

    suspend fun setMuted(value: Boolean) = withContext(engine) {
        muted = value; local?.setMuted(value)
        if (status == Status.ON) room.roster.set(CallMembership(id!!, since), tracks())
        changed()
    }
    suspend fun setCameraOff(value: Boolean) = withContext(engine) { cameraOff = value; local?.setCameraOff(value); changed() }

    suspend fun leave(reason: String? = null) = withContext(engine) { leaveNow(reason) }

    private suspend fun leaveNow(reason: String?) {
        if (status == Status.IDLE) return
        val call = id
        heartbeat?.cancel(); heartbeat = null
        val wasOn = status == Status.ON
        status = Status.IDLE
        // Still in the room: the connections stay, carrying nothing. Gone from it: they close.
        if (opens > 0) for (peer in peers.values.toList()) { if (!peer.closed && peer.sending) { peer.sending = false; peer.pc.attach(null); renegotiate(peer) } }
        else stopMesh()
        local?.stop(); local = null
        ended = reason
        changed()
        if (wasOn && call != null) {
            runCatching { room.roster.set(null, emptyList()) }
            runCatching { bell(joining = false) }
            if (ctx().epoch != null) runCatching { room.recordCall(call, join = false, video = video) }
        }
        releaseRoster?.invoke(); releaseRoster = null
        id = null
    }

    suspend fun close() {
        retire()
        leave()
        withContext(engine) {
            stopMesh(); releaseOpen?.invoke(); releaseOpen = null; opens = 0
            unwatchRoom?.invoke(); unwatchRoom = null; descriptors?.second?.invoke(); descriptors = null
        }
        scope.cancel()
    }
}
