package app.kinclude.core

import dev.forgesworn.kithmoot.crypto.Nip44
import dev.forgesworn.kithmoot.protocol.CallMembership
import dev.forgesworn.kithmoot.protocol.EpochKeys
import dev.forgesworn.kithmoot.protocol.KIND_ROSTER
import dev.forgesworn.kithmoot.protocol.NostrEvent
import dev.forgesworn.kithmoot.protocol.RosterEntry
import dev.forgesworn.kithmoot.protocol.SpryKey
import dev.forgesworn.kithmoot.protocol.TrackRef
import dev.forgesworn.kithmoot.protocol.decodeRosterEvent
import dev.forgesworn.kithmoot.protocol.encodeRosterEvent
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** How often a present device says so again, as KithMoot does. */
const val ROSTER_EVERY_MS = 20_000L
/** A device not heard from for this long has gone. */
const val ROSTER_STALE_SECONDS = 100L

/** Another device present in the room, as its newest roster entry says. */
data class Present(val entry: RosterEntry, val ownedBy: String?, val at: Long)

/**
 * Who is in a room right now: KithMoot's roster (kind 20461, `d` = the
 * current epoch id, NIP-44 under the epoch key, every 20 seconds, lapsing
 * after 100). The same in a family room and in a KithMoot room, so the two
 * apps see each other.
 *
 * This phone's own entry carries its name, its Spry key, and, while it is on
 * a call, the call and its tracks. It is published only while something holds
 * the roster ([hold]): a room's screen being open, or a call. A family room
 * kept open in the background says nothing.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RoomRoster(
    private val transport: RelayTransport,
    private val participant: String,
    val device: String,
    private val deviceSk: ByteArray,
    private val credential: () -> NostrEvent?,
    private val name: String?,
    /** The stable room id, which credentials name. */
    private val roomId: String,
    /** The current epoch, or null while this phone cannot read the room. */
    private val epoch: () -> EpochKeys?,
    private val now: () -> Long = { System.currentTimeMillis() / 1000 },
    private val everyMs: Long = ROSTER_EVERY_MS,
    private val onChange: (() -> Unit)? = null,
) {
    private val engine = Dispatchers.Default.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + engine)
    private val seen = HashMap<String, Present>()
    private var sub: Pair<String, () -> Unit>? = null
    private var holds = 0
    private var heartbeat: Job? = null
    private var call: CallMembership? = null
    private var tracks: List<TrackRef> = emptyList()
    val spryKey: String = SpryKey.publicKeyHex(deviceSk)
    @Volatile private var snapshot: List<Present> = emptyList()

    /** Keep this phone present until the returned function is called. */
    fun hold(): () -> Unit {
        scope.launch {
            if (holds++ == 0) {
                watch()
                announce()
                heartbeat = scope.launch { while (isActive) { delay(everyMs); watch(); announce(); publishSnapshot() } }
            }
        }
        var released = false
        return { if (!released) { released = true; scope.launch { if (--holds == 0) { heartbeat?.cancel(); heartbeat = null } } } }
    }

    /** Whether anything is holding the roster. */
    suspend fun held(): Boolean = withContext(engine) { holds > 0 }

    /** Say at once what call this phone is on, and with which tracks. */
    suspend fun set(call: CallMembership?, tracks: List<TrackRef>) = withContext(engine) {
        this@RoomRoster.call = call; this@RoomRoster.tracks = tracks
        watch(); announce()
    }

    /** The room moved to a new epoch, or this phone's reading changed. */
    fun refresh() { scope.launch { val before = sub?.first; watch(); if (holds > 0 && sub?.first != before) announce() } }

    /** Other devices present now, newest entry each. */
    fun present(): List<Present> = snapshot

    /** The last entry this phone sends: it has left the room. */
    suspend fun farewell() = withContext(engine) { runCatching { announce(left = true) } }

    fun close() { sub?.second?.invoke(); sub = null; scope.cancel() }

    private fun publishSnapshot() {
        val t = now()
        seen.values.removeAll { t - it.at > ROSTER_STALE_SECONDS }
        snapshot = seen.values.toList()
        onChange?.invoke()
    }

    private fun watch() {
        val e = epoch()
        if (e == null) { sub?.second?.invoke(); sub = null; if (seen.isNotEmpty()) { seen.clear(); publishSnapshot() }; return }
        if (sub?.first == e.id) return
        sub?.second?.invoke()
        seen.clear(); publishSnapshot()
        sub = e.id to transport.subscribe(listOf(Filter.of(KIND_ROSTER, d = e.id)), { ev -> scope.launch { onEvent(ev) } })
    }

    private var lastSent = 0L
    private val sending = kotlinx.coroutines.sync.Mutex()

    /**
     * Publish this phone's entry. The newest entry wins, by time, so two in one
     * second could arrive the wrong way round and an old one win: each entry is
     * stamped at least a second after the one before, and they go out in order.
     */
    private suspend fun announce(reply: Boolean = false, left: Boolean = false) = sending.withLock {
        val e = epoch() ?: return@withLock
        val cred = credential() ?: return@withLock
        val at = maxOf(now(), lastSent + 1).also { lastSent = it }
        val entry = RosterEntry(participant, device, cred, name = sanitiseName(name), tracks = if (left) emptyList() else tracks,
            updatedAt = at, reply = reply, left = left, spryKey = spryKey, call = if (left) null else call)
        runCatching { transport.publish(encodeRosterEvent(entry, e.id, e.key, deviceSk)) }
    }

    private suspend fun onEvent(ev: NostrEvent) {
        val e = epoch() ?: return
        if (ev.tagValue("d") != e.id) return
        val entry = decodeRosterEvent(ev, e.id, e.key, now(), credentialRoomId = roomId) ?: return
        if (entry.device == device) return
        val held = seen[entry.device]
        if (held != null && held.entry.updatedAt > entry.updatedAt) return
        if (entry.left) { seen.remove(entry.device); publishSnapshot(); return }
        val owner = runCatching { (Json.parseToJsonElement(Nip44.decrypt(ev.content, e.key)).jsonObject["owner"] as? JsonObject) }.getOrNull()
        seen[entry.device] = Present(entry, verifyOwnership(owner, entry.participant, now()), now())
        publishSnapshot()
        // Somebody new: answer, so they see this phone without waiting for its next beat.
        if (held == null && !entry.reply && holds > 0) { delay((0..500L).random()); announce(reply = true) }
    }
}
