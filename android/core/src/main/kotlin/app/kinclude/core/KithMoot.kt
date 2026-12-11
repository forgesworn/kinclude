package app.kinclude.core

import dev.forgesworn.kithmoot.crypto.Digests
import dev.forgesworn.kithmoot.crypto.Nip44
import dev.forgesworn.kithmoot.crypto.Schnorr
import dev.forgesworn.kithmoot.crypto.hexToBytes
import dev.forgesworn.kithmoot.crypto.toHex
import dev.forgesworn.kithmoot.protocol.CredentialCheck
import dev.forgesworn.kithmoot.protocol.EpochGrant
import dev.forgesworn.kithmoot.protocol.Events
import dev.forgesworn.kithmoot.protocol.KIND_EPOCH_GRANT
import dev.forgesworn.kithmoot.protocol.KIND_ROOM_REKEY
import dev.forgesworn.kithmoot.protocol.KIND_ROSTER
import dev.forgesworn.kithmoot.protocol.NostrEvent
import dev.forgesworn.kithmoot.protocol.RoomEpoch
import dev.forgesworn.kithmoot.protocol.RoomInvitation
import dev.forgesworn.kithmoot.protocol.RosterEntry
import dev.forgesworn.kithmoot.protocol.decodeEpochGrant
import dev.forgesworn.kithmoot.protocol.decodeInvitationUrl
import dev.forgesworn.kithmoot.protocol.decodeRekeyEvent
import dev.forgesworn.kithmoot.protocol.decodeRosterEvent
import dev.forgesworn.kithmoot.protocol.deriveEpoch
import dev.forgesworn.kithmoot.protocol.deriveRoom
import dev.forgesworn.kithmoot.protocol.encodeEpochRequest
import dev.forgesworn.kithmoot.protocol.encodeInvitationUrl
import dev.forgesworn.kithmoot.protocol.encodeRosterEvent
import dev.forgesworn.kithmoot.protocol.peekRekeyEpoch
import kotlinx.coroutines.CoroutineDispatcher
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
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * Working alongside the KithMoot app, without changing it.
 *
 * - **Plain KithMoot rooms** ([KithMootRoom]): an adult's phone can join a
 *   room from a KithMoot link, such as a game's world chat, and read and
 *   write in it. Kinclude's rules do not run there: it is somebody else's
 *   room, so a child's phone never joins one.
 * - **KithMoot links into a family room** ([kithMootLink]): an adult who
 *   uses KithMoot, approved like anybody else, can be handed a link their
 *   app opens.
 * - **Whose bot** ([verifyOwnership]): KithMoot's agent ownership proof, so
 *   a bot in a room is shown as somebody's.
 */

/** Where a KithMoot link points when Kinclude makes one: the KithMoot app opens these. */
const val KITHMOOT_JOIN_BASE = "https://kithmoot.app/j/"
const val ROSTER_EVERY_MS = 20_000L
const val ROSTER_STALE_SECONDS = 100L
private const val OWNERSHIP_MAX_SECONDS = 30L * 86_400
private val HEX64 = Regex("^[0-9a-f]{64}$")

/**
 * A KithMoot agent ownership proof (`kithmoot/src/ownership.ts`): the
 * principal's Schnorr signature over
 * `sha256("kithmoot/v1/agent-owner:" + agent + ":" + principal + ":" + issuedAt + ":" + (expiresAt or "") + ":" + (label or ""))`.
 * Returns the principal when the proof is for [agent], signed, and live at
 * [now]; a proof without an end, or longer than 30 days, proves nothing.
 */
fun verifyOwnership(raw: JsonObject?, agent: String, now: Long): String? = runCatching {
    if (raw == null) return null
    fun s(k: String) = raw[k]?.jsonPrimitive?.contentOrNull
    val a = s("agent")?.lowercase()?.takeIf { HEX64.matches(it) } ?: return null
    val principal = s("principal")?.lowercase()?.takeIf { HEX64.matches(it) } ?: return null
    val sig = s("sig")?.lowercase()?.takeIf { Regex("^[0-9a-f]{128}$").matches(it) } ?: return null
    val issuedAt = raw["issuedAt"]?.jsonPrimitive?.longOrNull ?: return null
    val expiresAt = raw["expiresAt"]?.jsonPrimitive?.longOrNull ?: return null
    val label = s("label")
    if (a != agent.lowercase() || a == principal) return null
    if (expiresAt <= issuedAt || expiresAt - issuedAt > OWNERSHIP_MAX_SECONDS) return null
    if (issuedAt > now + 300 || expiresAt <= now) return null
    val message = Digests.sha256("kithmoot/v1/agent-owner:$a:$principal:$issuedAt:$expiresAt:${label ?: ""}".toByteArray(Charsets.UTF_8))
    if (!Schnorr.verify(sig.hexToBytes(), message, principal.hexToBytes())) return null
    principal
}.getOrNull()

/**
 * A link the KithMoot app opens into a family room, for one approved adult:
 * the same group invitation Kinclude sends them sealed, as KithMoot's v3
 * link. Holding it admits nobody else: the room still lets in only the
 * person it was approved for.
 */
fun kithMootLink(bearer: String, authority: String, relays: List<String>, roomName: String?): String =
    encodeInvitationUrl(KITHMOOT_JOIN_BASE, RoomInvitation(bearer.hexToBytes(), authority, true), relays, null, roomName)

// ---------------------------------------------------------------- plain rooms

/** What a phone keeps for a KithMoot room it joined. */
data class KithMootSecrets(
    val secret: String,
    val authority: String,
    val relays: List<String>,
    val name: String?,
    val epochs: Map<Int, String> = emptyMap(),
)

data class KithMootMessage(val id: String, val from: String, val name: String?, val text: String, val sentAt: Long, val ownedBy: String?)
data class KithMootPerson(val participant: String, val name: String?, val agent: Boolean, val ownedBy: String?)

data class KithMootView(
    val roomId: String,
    val name: String,
    val me: String,
    val reading: Boolean,
    val refused: Boolean,
    val messages: List<KithMootMessage>,
    val people: List<KithMootPerson>,
)

/** A link's room, for a phone about to join: refused unless it is a group link that admits by itself. */
class KithMootLink(val invitation: RoomInvitation, val relays: List<String>, val name: String?) {
    companion object {
        fun read(link: String): KithMootLink {
            val p = runCatching { decodeInvitationUrl(link.trim()) }.getOrElse { throw IllegalArgumentException("That is not a KithMoot room link.") }
                ?: throw IllegalArgumentException("That link is from an older KithMoot. Ask for a new one.")
            if (!p.invitation.persistent || p.invitation.ownerApprovedRoom != null)
                throw IllegalArgumentException("Kinclude can open KithMoot group rooms, not meetings. Ask for the room's group link.")
            return KithMootLink(p.invitation, p.relays, p.name)
        }
    }
}

/**
 * Chat in a plain KithMoot room: envelope 1 with the fields every client
 * writes. Reactions, edits, invitations and other statements are not
 * messages, and are left out; so is envelope 2, which Kinclude cannot check.
 */
fun decodeKithMootChat(e: NostrEvent, roomId: String, stream: Stream, now: Long): Pair<RoomMessage, JsonObject>? = runCatching {
    if (e.kind != KIND_CHAT || e.tagValue("d") != stream.id || !Events.verify(e)) return null
    val raw = Json.parseToJsonElement(Nip44.decrypt(e.content, stream.key)).jsonObject
    if ("v" in raw || listOf("reaction", "replaces", "invite", "assignment", "roomLogo", "board").any { it in raw }) return null
    val id = raw["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotEmpty() && it.length <= 128 } ?: return null
    val participant = raw["participant"]?.jsonPrimitive?.contentOrNull?.lowercase() ?: return null
    val device = raw["device"]?.jsonPrimitive?.contentOrNull?.lowercase() ?: return null
    val text = raw["text"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() && it.length <= MAX_TEXT_LENGTH } ?: return null
    val sentAt = raw["sentAt"]?.jsonPrimitive?.longOrNull ?: return null
    val credential = NostrEvent.fromJson(raw["credential"]?.jsonObject ?: return null)
    if (device != e.pubkey || sentAt != e.createdAt || sentAt > now + MAX_CLOCK_SKEW_SECONDS) return null
    val check = dev.forgesworn.kithmoot.protocol.verifyDeviceCredential(credential, roomId, sentAt)
    if (check !is CredentialCheck.Valid || check.device != device || check.participant != participant) return null
    val ms = raw["sentAtMs"]?.jsonPrimitive?.longOrNull?.takeIf { it / 1000 == sentAt }
    RoomMessage(id, participant, device, credential, text, sentAt, sanitiseName(raw["name"]?.jsonPrimitive?.contentOrNull), ms,
        raw["retracts"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotEmpty() && it.length <= 128 }) to raw
}.getOrNull()

/** Keeps this device on a KithMoot room's roster, as the KithMoot app expects of anyone it talks to. */
class RosterPresence(
    private val transport: RelayTransport,
    private val participant: String,
    private val device: String,
    private val deviceSk: ByteArray,
    private val credential: () -> NostrEvent?,
    private val name: String?,
    private val now: () -> Long,
) {
    suspend fun announce(epoch: Pair<String, ByteArray>, reply: Boolean = false, left: Boolean = false) {
        val cred = credential() ?: return
        val entry = RosterEntry(participant, device, cred, name = sanitiseName(name), updatedAt = now(), reply = reply, left = left)
        transport.publish(encodeRosterEvent(entry, epoch.first, epoch.second, deviceSk))
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class KithMootRoom(
    private val transport: RelayTransport,
    private val identity: KincludeSigner,
    private val myName: String?,
    secrets: KithMootSecrets,
    phoneSecret: ByteArray,
    private val now: () -> Long = { System.currentTimeMillis() / 1000 },
    private val onChange: (() -> Unit)? = null,
    private val rosterEveryMs: Long = ROSTER_EVERY_MS,
    private val requestEveryMs: Long = 5_000,
) {
    val roomId: String
    private val roomKey: ByteArray
    private val secret = secrets.secret.hexToBytes()
    val authority = secrets.authority
    val relays = secrets.relays
    val name = secrets.name
    val device: String
    private val deviceSk: ByteArray
    private var credential: NostrEvent? = null
    private val epochs = sortedMapOf<Int, ByteArray>()
    private var current = 0
    private var reading = false
    private var refused = false

    private val engine: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + engine)
    private val seen = HashSet<String>()
    private val rekeys = HashMap<Int, MutableList<NostrEvent>>()
    private val requests = LinkedHashSet<String>()
    private var lastRequest = 0L
    private class Held(var msg: RoomMessage, val ownedBy: String?)
    private val messages = LinkedHashMap<String, Held>()
    private class Seen(val entry: RosterEntry, val ownedBy: String?, val at: Long)
    private val roster = HashMap<String, Seen>()
    private val names = HashMap<String, String>()
    private val subs = ArrayList<() -> Unit>()
    private val chatSubs = HashMap<Int, () -> Unit>()
    private var rosterSub: Pair<Int, () -> Unit>? = null
    private var heartbeat: Job? = null
    private var closed = false
    private val presence: RosterPresence

    init {
        val room = deriveRoom(secret)
        roomId = room.roomId
        roomKey = room.roomKey
        deviceSk = roomDeviceKey(phoneSecret, roomId)
        device = Schnorr.publicKeyHex(deviceSk)
        epochs[0] = secret
        for ((n, s) in secrets.epochs) if (n > 0) epochs[n] = s.hexToBytes()
        current = epochs.lastKey()
        presence = RosterPresence(transport, identity.pubkey, device, deviceSk, { credential }, myName, now)
    }

    val me: String get() = identity.pubkey

    fun secrets() = KithMootSecrets(secret.toHex(), authority, relays, name, epochs.filterKeys { it > 0 }.mapValues { it.value.toHex() })

    suspend fun start() = withContext(engine) {
        if (credential == null) credential = createRoomCredential(identity, device, roomId, now() + CREDENTIAL_SECONDS, now())
        subs += transport.subscribe(listOf(Filter.of(KIND_ROOM_REKEY, d = roomId)), ::deliver)
        subs += transport.subscribe(listOf(Filter.of(KIND_EPOCH_GRANT, d = roomId, p = device)), ::deliver)
        for (n in epochs.keys.toList()) watchChat(n)
        watchRoster()
        requestEpoch(force = true)
        heartbeat = scope.launch {
            while (isActive) {
                delay(rosterEveryMs)
                if (!reading) requestEpoch()
                announce()
                changed()
            }
        }
        announce()
    }

    /** Says goodbye on the roster and stops; the phone forgets the room after this. */
    suspend fun leave() {
        withContext(engine) { runCatching { epochKeys()?.let { presence.announce(it, left = true) } } }
        close()
    }

    fun close() {
        closed = true
        heartbeat?.cancel()
        subs.forEach { it() }; chatSubs.values.forEach { it() }; rosterSub?.second?.invoke()
        scope.cancel()
    }

    private fun changed() { onChange?.invoke() }
    private fun deliver(e: NostrEvent) { scope.launch { onEvent(e) } }

    private fun epochKeys(): Pair<String, ByteArray>? = epochs[current]?.let { s -> deriveEpoch(RoomEpoch(current, s)).let { it.id to it.key } }

    private suspend fun announce(reply: Boolean = false) {
        val keys = epochKeys() ?: return
        runCatching { presence.announce(keys, reply = reply) }
    }

    private fun watchChat(n: Int) {
        if (n in chatSubs) return
        val s = epochs[n] ?: return
        val id = deriveEpoch(RoomEpoch(n, s)).id
        chatSubs[n] = transport.subscribe(listOf(Filter.of(KIND_CHAT, d = id)), ::deliver)
    }

    private fun watchRoster() {
        if (rosterSub?.first == current) return
        rosterSub?.second?.invoke()
        val id = deriveEpoch(RoomEpoch(current, epochs.getValue(current))).id
        rosterSub = current to transport.subscribe(listOf(Filter.of(KIND_ROSTER, d = id)), ::deliver)
    }

    private suspend fun onEvent(e: NostrEvent) {
        if (closed || !seen.add(e.id)) return
        when (e.kind) {
            KIND_CHAT -> onChat(e)
            KIND_ROSTER -> onRoster(e)
            KIND_ROOM_REKEY -> {
                val epoch = peekRekeyEpoch(e, roomId, authority) ?: return
                rekeys.getOrPut(epoch) { ArrayList() } += e
                advance()
            }
            KIND_EPOCH_GRANT -> onGrant(e)
        }
        changed()
    }

    private fun onChat(e: NostrEvent) {
        val d = e.tagValue("d")
        for ((n, s) in epochs) {
            val keys = deriveEpoch(RoomEpoch(n, s))
            if (keys.id != d) continue
            val (msg, raw) = decodeKithMootChat(e, roomId, Stream(keys.id, keys.key), now()) ?: return
            msg.name?.let { names[msg.participant] = it }
            val owner = runCatching { raw["owner"]?.jsonObject }.getOrNull()
            val target = msg.retracts?.let { messages[it] }
            if (target != null) {
                if (target.msg.participant == msg.participant) target.msg = target.msg.copy(text = "Message withdrawn")
                return
            }
            messages[msg.id] = Held(msg, verifyOwnership(owner, msg.participant, now()))
            return
        }
    }

    private suspend fun onRoster(e: NostrEvent) {
        val keys = epochKeys() ?: return
        val entry = decodeRosterEvent(e, keys.first, keys.second, now(), credentialRoomId = roomId) ?: return
        if (entry.device == device) return
        if (entry.left) { roster.remove(entry.device); return }
        val arriving = roster[entry.device] == null
        val owner = runCatching { Json.parseToJsonElement(Nip44.decrypt(e.content, keys.second)).jsonObject["owner"]?.jsonObject }.getOrNull()
        roster[entry.device] = Seen(entry, verifyOwnership(owner, entry.participant, now()), now())
        entry.name?.let { names[entry.participant] = it }
        // Somebody new: answer, so they see this phone without waiting for its next beat.
        if (arriving && !entry.reply) announce(reply = true)
    }

    private fun adoptEpoch(n: Int, s: ByteArray) {
        if (n in epochs) return
        epochs[n] = s
        if (n > current) current = n
        watchChat(n)
        watchRoster()
        advance()
    }

    private fun advance() {
        while (true) {
            val next = rekeys[current + 1] ?: return
            val keys = deriveEpoch(RoomEpoch(current, epochs.getValue(current)))
            var moved = false
            for (e in next) {
                val notice = decodeRekeyEvent(e, roomId, authority, keys, deviceSk)
                if (notice?.removed?.contains(me) == true) { refused = true; reading = false }
                val s = notice?.secret
                if (s != null) { adoptEpoch(notice.epoch, s); moved = true; break }
            }
            if (!moved) return
        }
    }

    private suspend fun onGrant(e: NostrEvent) {
        for (request in requests.toList()) {
            val grant = decodeEpochGrant(e, roomId, authority, deviceSk, request, now()) ?: continue
            requests.remove(request)
            when (grant) {
                is EpochGrant.Refused -> { refused = true; reading = false }
                is EpochGrant.Current -> {
                    refused = false; reading = true
                    grant.secret?.let { adoptEpoch(grant.epoch, it) }
                    announce()
                }
            }
            return
        }
    }

    private suspend fun requestEpoch(force: Boolean = false) {
        val cred = credential ?: return
        val t = System.currentTimeMillis()
        if (!force && t - lastRequest < requestEveryMs) return
        lastRequest = t
        val event = encodeEpochRequest(roomId, authority, roomKey, deviceSk, cred, now())
        requests += event.id
        transport.publish(event)
    }

    suspend fun send(text: String): String = withContext(engine) {
        val cred = credential ?: error("this phone is not in the room yet")
        val s = epochs[current]
        check(reading && s != null) { "You cannot write here yet: the room has not let this phone in." }
        val keys = deriveEpoch(RoomEpoch(current, s))
        val t = now()
        val msg = RoomMessage(newMessageId(), me, device, cred, text.trim().take(MAX_TEXT_LENGTH), t, myName, t * 1000 + System.currentTimeMillis() % 1000)
        val event = encodeMessage(msg, Stream(keys.id, keys.key), deviceSk)
        transport.publish(event)
        onEvent(event)
        msg.id
    }

    suspend fun view(): KithMootView = withContext(engine) {
        val t = now()
        val people = roster.values.filter { t - it.at <= ROSTER_STALE_SECONDS }.groupBy { it.entry.participant }.map { (pk, seen) ->
            KithMootPerson(pk, names[pk], seen.any { it.entry.agent }, seen.firstNotNullOfOrNull { it.ownedBy })
        }
        KithMootView(roomId, name ?: "KithMoot room", me, reading, refused,
            messages.values.sortedWith(compareBy<Held> { it.msg.sentAtMs ?: (it.msg.sentAt * 1000) }.thenBy { it.msg.id })
                .map { KithMootMessage(it.msg.id, it.msg.participant, names[it.msg.participant] ?: it.msg.name, it.msg.text, it.msg.sentAt, it.ownedBy) },
            people)
    }
}
