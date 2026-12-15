package app.kinclude.core

import dev.forgesworn.kithmoot.crypto.Digests
import dev.forgesworn.kithmoot.crypto.Entropy
import dev.forgesworn.kithmoot.crypto.hexToBytes
import dev.forgesworn.kithmoot.crypto.toHex
import dev.forgesworn.kithmoot.protocol.Events
import dev.forgesworn.kithmoot.protocol.SPRY_GRANT_SECONDS
import dev.forgesworn.kithmoot.protocol.SpryKey
import dev.forgesworn.kithmoot.protocol.SpryDescriptor
import dev.forgesworn.kithmoot.protocol.SpryOffer
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.net.URI
import java.util.Base64

/**
 * A call server a family runs for itself: Spry on a ForgeSworn node, used the
 * way KithMoot uses it (spry-turn `docs/api.md`, "Room-grant paths"; KithMoot
 * `media/SpryClient.kt` and `media/SpryRoomAccess.kt`). Kinclude names no
 * server of its own: a phone reaches one only when its person pairs with a
 * node from a link its owner made, or uses one another member shared in a
 * room.
 *
 * Every request is a signed `POST` (NIP-98, kind 27235) by a key this phone
 * holds itself: the pairing's own key, or the room device's Spry key. The
 * person's own key never signs here, so a signer app never asks.
 */
interface SpryHttp {
    /** POST [body] to [url] with [authorization]; no Origin header, cookies
     *  or redirects. Returns the status and the body, or throws on no answer. */
    suspend fun post(url: String, body: ByteArray, authorization: String): Pair<Int, String>
}

/** A Spry request that failed: [status] is the node's (403 refused, 404 not
 *  known, 409 out of date, 429 busy), or 0 when it could not be reached. */
class SpryException(val status: Int, message: String = SPRY_HINT) : Exception(message)

const val SPRY_HINT = "Your call server could not be reached. Check the pairing and try again."
const val SPRY_DROPPED = "Your call server no longer knows this phone. Unpair, then pair again with a new link."
const val SPRY_REMOVAL_OWED = "Your call server has not yet confirmed that the others' access here has ended. Kinclude will ask again."
const val SPRY_SHARED_UNAVAILABLE = "The call server shared in this room is not available right now."
private val CODE = Regex("^[A-Za-z0-9_-]{43}$")
private val KEY = Regex("^[0-9a-f]{64}$")
private val TURN_URL = Regex("""(turns?):([a-z0-9.-]+):([1-9][0-9]{0,4})\?transport=(udp|tcp)""")
private const val MAX_SAFE_INTEGER = 9_007_199_254_740_991L

/** The paths a Spry node answers; nothing else is ever asked. */
val SPRY_PATHS = setOf("/v1/pairings/claim", "/v1/pairings/remove-self", "/v1/grants", "/v1/grants/remove",
    "/v1/grants/devices", "/v1/grants/vouch", "/v1/credentials")

/** A node's address: a public HTTPS origin, nothing else. KithMoot's private
 *  `spry:` control endpoints are left to KithMoot. */
fun spryHttpsEndpoint(value: String): String {
    val url = runCatching { URI(value) }.getOrNull()
    val host = url?.host
    require(value.length <= 2048 && url != null && url.scheme == "https" && host != null && url.userInfo == null &&
        (url.rawPath.isNullOrEmpty() || url.rawPath == "/") && url.rawQuery == null && url.rawFragment == null &&
        host.contains('.') && !host.endsWith('.') && !Regex("(?:^|\\.)(?:localhost|local|internal|invalid|test)$").containsMatchIn(host) &&
        !Regex("^\\[|^[0-9.]+$").containsMatchIn(host)) { "A call server needs a public HTTPS address." }
    return "https://" + host.lowercase() + (if (url.port != -1) ":" + url.port else "")
}

/** A one-use pairing link from a node (`…#spry=<base64url JSON>`). */
data class SpryPairLink(val endpoint: String, val code: String, val expiresAt: Long) {
    override fun toString() = "SpryPairLink(redacted)"
    companion object {
        fun parse(text: String, now: Long): SpryPairLink = try {
            val url = text.trim()
            require(url.length <= 4096)
            val fragment = URI(url).rawFragment ?: error("no pairing")
            require(fragment.startsWith("spry="))
            val raw = Json.parseToJsonElement(Base64.getUrlDecoder().decode(fragment.substring(5)).toString(Charsets.UTF_8)).jsonObject
            require(raw.getValue("v").jsonPrimitive.int == 1)
            val endpoint = spryHttpsEndpoint(raw.getValue("endpoint").jsonPrimitive.content)
            val code = raw.getValue("code").jsonPrimitive.content
            val expiresAt = raw.getValue("expiresAt").jsonPrimitive.long
            require(CODE.matches(code) && expiresAt > now && expiresAt <= now + 360)
            SpryPairLink(endpoint, code, expiresAt)
        } catch (_: Exception) {
            throw IllegalArgumentException("This pairing link has expired or is not one. Make a new one on your node and try again.")
        }
    }
}

/** This phone's pairing with a node: its address, the pairing id and the
 *  pairing's own key. Kept sealed on the phone, never synced or shared. */
data class SpryPairing(val endpoint: String, val id: String, val secretKey: String) {
    override fun toString() = "SpryPairing(redacted)"
    fun toJson() = buildJsonObject { put("v", 1); put("endpoint", endpoint); put("id", id); put("secretKey", secretKey) }
    companion object {
        fun fromJson(raw: JsonObject): SpryPairing? = runCatching {
            require(raw.getValue("v").jsonPrimitive.int == 1)
            val id = raw.getValue("id").jsonPrimitive.content
            val key = raw.getValue("secretKey").jsonPrimitive.content
            require(CODE.matches(id) && KEY.matches(key))
            SpryPairing(spryHttpsEndpoint(raw.getValue("endpoint").jsonPrimitive.content), id, key)
        }.getOrNull()
    }
}

/** A five-minute call-server login. */
data class SpryLogin(val urls: List<String>, val username: String, val credential: String, val expiresAt: Long, val accessExpiresAt: Long) {
    override fun toString() = "SpryLogin(redacted)"
    fun iceServers(): List<IceServer> = urls.map { IceServer(it, username, credential) }
}

data class SpryDevicesChange(val add: List<String> = emptyList(), val remove: List<String> = emptyList(), val seal: Boolean = false)
data class SpryDevicesAnswer(val sealed: Boolean, val enforced: Boolean, val devices: Int)

/** The room device's Spry signing key: KithMoot's `SpryKey`, the same bytes. */
fun roomSpryKey(deviceSk: ByteArray): ByteArray = SpryKey.secret(deviceSk)

class SpryClient(private val http: SpryHttp, private val now: () -> Long = { System.currentTimeMillis() / 1000 }) {

    /** The NIP-98 header for one request: bound to its URL, method and body. */
    fun authorization(url: String, body: ByteArray, key: ByteArray): String {
        val event = Events.sign(key, 27235, now(),
            listOf(listOf("u", url), listOf("method", "POST"), listOf("payload", Digests.sha256(body).toHex()),
                listOf("nonce", Base64.getUrlEncoder().withoutPadding().encodeToString(Entropy.bytes(32)))), "")
        return "Nostr " + Base64.getEncoder().encodeToString(event.toCompactJson().toByteArray(Charsets.UTF_8))
    }

    private suspend fun request(endpoint: String, path: String, body: JsonObject, key: ByteArray): JsonObject {
        require(path in SPRY_PATHS)
        val origin = spryHttpsEndpoint(endpoint)
        val bytes = body.toString().toByteArray(Charsets.UTF_8)
        require(bytes.size <= 8192)
        val (status, text) = try { http.post(origin + path, bytes, authorization(origin + path, bytes, key)) }
            // A request that ran out of its own time is a failure to say, not a cancellation: a timeout raised by
            // withTimeout is a CancellationException, and passed on as one it would quietly end whatever asked.
            // The caller's own timeout, or the caller being cancelled, is still a cancellation.
            catch (_: kotlinx.coroutines.TimeoutCancellationException) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                throw SpryException(0)
            }
            catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { throw SpryException(0) }
        if (status !in 200..299) throw SpryException(if (status in 400..599) status else 0)
        return runCatching { require(text.length <= 8192); Json.parseToJsonElement(text).jsonObject }.getOrElse { throw SpryException(0) }
    }

    /** Claim a pairing link with a fresh key of this phone's own. */
    suspend fun pair(link: SpryPairLink): SpryPairing {
        val key = Entropy.bytes(32)
        val answer = request(link.endpoint, "/v1/pairings/claim", buildJsonObject { put("code", link.code) }, key)
        val id = answer["id"]?.jsonPrimitive?.contentOrNull
        if (answer["endpoint"]?.jsonPrimitive?.contentOrNull?.let { runCatching { spryHttpsEndpoint(it) }.getOrNull() } != link.endpoint ||
            id == null || !CODE.matches(id)) throw SpryException(0, "The node's answer was not understood.")
        return SpryPairing(link.endpoint, id, key.toHex())
    }

    /** This pairing's grant for one room: one per room, renewed in place. */
    suspend fun grant(pair: SpryPairing, roomId: String): SpryOffer {
        val scope = Digests.hmacSha256(pair.secretKey.hexToBytes(), "spry-scope-v1:$roomId".toByteArray(Charsets.UTF_8)).toHex()
        val answer = request(pair.endpoint, "/v1/grants", buildJsonObject { put("pairing", pair.id); put("scope", scope) }, pair.secretKey.hexToBytes())
        val offer = SpryOffer.parse(answer, now()) ?: throw SpryException(0, "The node's answer was not understood.")
        if (offer.endpoint != pair.endpoint) throw SpryException(0, "The node's answer was not understood.")
        return offer
    }

    /** A login from [offer], signed by this room device's Spry [key]. */
    suspend fun credentials(offer: SpryOffer, key: ByteArray, shared: Boolean): SpryLogin {
        val t = now()
        if (offer.expiresAt <= t || offer.expiresAt > t + SPRY_GRANT_SECONDS + 60)
            throw SpryException(403, if (shared) SPRY_SHARED_UNAVAILABLE else "Your call server's access for this room has expired.")
        val answer = try { request(offer.endpoint, "/v1/credentials", buildJsonObject { put("grant", offer.token) }, key) }
            catch (e: SpryException) { if (shared) throw SpryException(e.status, SPRY_SHARED_UNAVAILABLE) else throw e }
        return parseLogin(offer.endpoint, answer, t)
    }

    /** Register or drop room devices' Spry keys on this pairing's grant. */
    suspend fun registerDevices(pair: SpryPairing, offer: SpryOffer, change: SpryDevicesChange, revision: Long): SpryDevicesAnswer {
        val add = keys(change.add, 32); val remove = keys(change.remove, 32)
        require(add.none { it in remove } && revision in 0..MAX_SAFE_INTEGER && offer.endpoint == pair.endpoint)
        val answer = request(pair.endpoint, "/v1/grants/devices", buildJsonObject {
            put("v", 1); put("pairing", pair.id); put("grant", offer.token)
            put("add", JsonArray(add.map(::JsonPrimitive))); put("remove", JsonArray(remove.map(::JsonPrimitive)))
            if (change.seal) put("seal", true)
            put("revision", revision)
        }, pair.secretKey.hexToBytes())
        val sealed = answer.flag("sealed"); val enforced = answer.flag("enforced"); val devices = answer.count("devices")
        if (answer.count("v") != 1 || sealed == null || enforced == null || devices == null) throw SpryException(0, "The node's answer was not understood.")
        return SpryDevicesAnswer(sealed, enforced, devices)
    }

    /** Vouch, as a registered device, for up to four newcomers' keys. */
    suspend fun vouch(offer: SpryOffer, key: ByteArray, add: List<String>): Int {
        val k = keys(add, 4); require(k.isNotEmpty())
        val answer = request(offer.endpoint, "/v1/grants/vouch", buildJsonObject {
            put("v", 1); put("grant", offer.token); put("add", JsonArray(k.map(::JsonPrimitive)))
        }, key)
        return answer.count("added")?.takeIf { answer.count("v") == 1 } ?: throw SpryException(0, "The node's answer was not understood.")
    }

    suspend fun removeGrant(pair: SpryPairing, offer: SpryOffer) {
        val answer = request(pair.endpoint, "/v1/grants/remove", buildJsonObject { put("pairing", pair.id); put("grant", offer.token) }, pair.secretKey.hexToBytes())
        if (answer.flag("removed") != true) throw SpryException(0, "The node's answer was not understood.")
    }

    /** Have the node forget this pairing, and every grant made with it. A node
     *  that no longer holds the pairing (403) has nothing left to remove. Throws
     *  when the node did not confirm: the pairing may still stand there. */
    suspend fun unpair(pair: SpryPairing) {
        try { request(pair.endpoint, "/v1/pairings/remove-self", buildJsonObject { put("id", pair.id) }, pair.secretKey.hexToBytes()) }
        catch (e: SpryException) { if (e.status != 403) throw e }
    }

    private fun keys(list: List<String>, most: Int): List<String> = list.distinct().also { require(it.size <= most && it.all(KEY::matches)) }
    private fun JsonObject.flag(name: String): Boolean? = (this[name] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
    private fun JsonObject.count(name: String): Int? = (this[name] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
        ?.takeIf { it in 0..MAX_SAFE_INTEGER }?.let { minOf(it, Int.MAX_VALUE.toLong()).toInt() }

    companion object {
        /** A node's login, held to what a node may hand out: its own host's
         *  TURN URLs (or `turns:` on `turn.<host>:443`), a TURN REST username
         *  whose prefix is its expiry, at most six minutes away. */
        fun parseLogin(endpoint: String, answer: JsonObject, now: Long): SpryLogin = try {
            val host = requireNotNull(URI(endpoint).host)
            val urls = answer.getValue("urls").jsonArray.map { require(it.jsonPrimitive.isString); it.jsonPrimitive.content }
            require(urls.size in 1..4 && urls.all { u ->
                u == "turns:turn.$host:443?transport=tcp" || TURN_URL.matchEntire(u)?.destructured?.let { (scheme, address, port, transport) ->
                    address == host && port.toInt() <= 65535 && (scheme == "turn" || transport == "tcp") } == true
            })
            val username = answer.getValue("username").jsonPrimitive.content
            val credential = answer.getValue("credential").jsonPrimitive.content
            val expires = answer.getValue("expiresAt").jsonPrimitive.long
            val access = answer.getValue("accessExpiresAt").jsonPrimitive.long
            require(expires > now && expires <= now + 360 && Regex("^[0-9]{1,12}:[a-f0-9]{24}$").matches(username) &&
                username.substringBefore(':').toLong() == expires && Regex("^[A-Za-z0-9+/]{27}=$").matches(credential) &&
                access >= expires && access <= now + SPRY_GRANT_SECONDS + 60)
            SpryLogin(urls, username, credential, expires, access)
        } catch (_: Exception) { throw SpryException(0, "The node's answer was not understood.") }
    }
}

/** A present device as the room's roster shows it, for registering and vouching. */
data class SpryRosterRow(val participant: String, val device: String, val spryKey: String?, val agent: Boolean)

const val SPRY_KEYS_PER_PARTICIPANT = 2
const val SPRY_GRANT_HEADROOM = 56
const val SPRY_VOUCH_FRESH_SECONDS = 600L
/** Renew a login when this little of it is left, as KithMoot does. */
const val SPRY_RENEW_SECONDS = 90L
/** Renew a room grant when this little of its 30 days is left. */
const val SPRY_REGRANT_SECONDS = 360L

/**
 * The registrar for this phone's own room grant: KithMoot's `SpryRegistrar`,
 * rule for rule. Its own key always; present members' keys only where it
 * shares; never an agent's; two keys a person; removals and the seal each in
 * a request of their own; a seal once every present person's device has a key.
 */
class SpryRegistrar(private val ownKey: String, private val ownParticipant: String, private val clock: () -> Long) {
    private var registeredFor: String? = null
    private val registered = LinkedHashMap<String, String>()
    private val seen = LinkedHashMap<String, MutableSet<String>>()
    var sealed = false; private set
    var grantDevices = 0; private set
    private var revision = clock()
    private var unsupportedUntil = 0L

    fun unsupported() = clock() < unsupportedUntil
    fun reset() { registeredFor = null; registered.clear(); sealed = false }

    suspend fun register(token: String, roster: List<SpryRosterRow>, removed: Set<String>, share: Boolean,
                         send: suspend (SpryDevicesChange, Long) -> SpryDevicesAnswer) {
        if (unsupported()) return
        if (registeredFor != token) { registeredFor = token; registered.clear(); sealed = false; grantDevices = 0 }
        for (row in roster) {
            val key = row.spryKey ?: continue
            if (key == ownKey || row.participant in removed) continue
            seen.getOrPut(row.participant) { linkedSetOf() } += key
        }
        val remove = ArrayList<String>()
        val it = seen.entries.iterator()
        while (it.hasNext()) {
            val (participant, keys) = it.next()
            if (participant !in removed) continue
            for (k in keys) { remove += k; registered.remove(k) }
            it.remove()
        }
        for (batch in remove.chunked(32)) request(SpryDevicesChange(remove = batch), send)

        val add = ArrayList<Pair<String, String>>()
        if (ownKey !in registered) add += ownKey to ownParticipant
        val per = HashMap<String, Int>()
        for (owner in registered.values) per[owner] = (per[owner] ?: 0) + 1
        if (share) for (row in roster) {
            val key = row.spryKey ?: continue
            if (row.agent || key == ownKey || key in registered || row.participant in removed || add.any { it.first == key }) continue
            val n = per[row.participant] ?: 0
            if (n >= SPRY_KEYS_PER_PARTICIPANT) continue
            per[row.participant] = n + 1
            add += key to row.participant
        }
        while (add.isNotEmpty()) {
            val own = add.first().first == ownKey
            val room = if (own) 32 else minOf(32, SPRY_GRANT_HEADROOM - grantDevices)
            if (room <= 0) break
            val batch = add.take(room)
            repeat(batch.size) { add.removeAt(0) }
            request(SpryDevicesChange(add = batch.map { it.first }), send)
            for ((k, p) in batch) registered[k] = p
        }
        val ready = roster.isNotEmpty() && roster.all { it.agent || it.spryKey != null } && ownKey in registered
        if (!sealed && ready) request(SpryDevicesChange(seal = true), send)
    }

    private suspend fun request(change: SpryDevicesChange, send: suspend (SpryDevicesChange, Long) -> SpryDevicesAnswer) {
        var attempt = 0
        while (true) {
            revision = maxOf(clock(), revision + 1)
            try { val a = send(change, revision); sealed = a.sealed; grantDevices = a.devices; return }
            catch (e: SpryException) {
                if (e.status == 409 && attempt++ == 0) continue
                if (e.status == 404) unsupportedUntil = clock() + 3_600_000
                throw e
            }
        }
    }
}

/** Members vouch for devices that arrive after them, once each, while their
 *  own login from the shared grant is under ten minutes old: KithMoot's
 *  `SpryVoucher`. */
class SpryVoucher(private val selfDevice: String, private val ownKey: String, private val now: () -> Long) {
    data class Vouch(val offer: SpryOffer, val key: String)
    private val redeemedAt = HashMap<String, Long>()
    private val vouched = HashSet<String>()
    private var base: Set<String>? = null
    private val per = HashMap<String, Int>()

    @Synchronized fun redeemed(offer: SpryOffer) { redeemedAt[offer.endpoint + ":" + offer.token] = now() }

    @Synchronized fun due(candidates: List<SpryOffer?>, ownToken: String?, roster: List<SpryRosterRow>): List<Vouch> {
        val t = now()
        val offer = candidates.firstOrNull { c -> c != null && c.token != ownToken && t - (redeemedAt[c.endpoint + ":" + c.token] ?: Long.MIN_VALUE / 2) < SPRY_VOUCH_FRESH_SECONDS }
            ?: return emptyList()
        val present = base ?: run { base = roster.map { it.device }.toSet(); return emptyList() }
        val out = ArrayList<Vouch>()
        for (row in roster) {
            val key = row.spryKey ?: continue
            if (row.agent || row.device == selfDevice || key == ownKey || row.device in present || row.device in vouched) continue
            val n = per[row.participant] ?: 0
            if (n >= SPRY_KEYS_PER_PARTICIPANT) continue
            per[row.participant] = n + 1
            vouched += row.device
            out += Vouch(offer, key)
        }
        return out
    }
}

/** The public half of a room device's Spry key, as a roster entry carries it. */
fun spryPublicKey(deviceSk: ByteArray): String = SpryKey.publicKeyHex(deviceSk)

/**
 * A call server shared in a room, for the screen: the member who runs it
 * ([host], null when the room cannot name one), where it is ([where], a host
 * name), and whether this phone may use it now.
 */
data class SharedCallServer(val host: String?, val where: String, val usable: Boolean) {
    /** What the person's choice about it is kept under: [callServerChoice]. */
    val choice: String get() = callServerChoice(host, where)
}

/**
 * The one participant whose devices' descriptors carry this offer unmarked,
 * or null when none or more than one person's do. Several devices of one
 * person name that person. A marked copy (`relayed`) names nobody: it says
 * nothing verifiable about who runs the server. KithMoot's `spryOfferHost`
 * (`media/SpryMemberRelay.kt`), unchanged, on the same inputs: the newest
 * descriptor from each device.
 *
 * Kinclude adds no tie-break for a guardian (decided by the owner, 15 December
 * 2026): a guardian's own offer cannot be told from their client's unmarked
 * copy of another member's, so naming the guardian could put a child on a
 * server no guardian runs, with nobody asked. The cost: a child's phone loses
 * a guardian's server while an older client republishes it unmarked.
 */
fun spryOfferHost(descriptors: List<SpryDescriptor>, endpoint: String, token: String): String? =
    descriptors.filter { it.offer.endpoint == endpoint && it.offer.token == token && !it.offer.relayed }
        .map { it.participant }.toSet().singleOrNull()

/**
 * What a person's choice about a shared call server is kept under: the
 * member who shares it, or, when the room can name nobody, its address
 * (`@` and the host name). The same key for "use" and "stop using", here and
 * in every other room where that member or that address shares one.
 */
fun callServerChoice(host: String?, where: String): String = host ?: "@$where"


/**
 * Where a room keeps a grant removal the node has not confirmed, as
 * `<pairing id>:<grant token>`, so it outlives a restart. The token is empty
 * when the phone could not learn it (the node could not be asked for the
 * room's grant); the grant is then asked for and removed when the node answers. Until it is
 * settled the phone asks for no new grant in that room: the node would renew
 * the same grant in place, for 30 days, with the other members' keys still
 * on it.
 */
interface SpryRemovalOwed {
    fun get(): String?
    suspend fun set(value: String?): Boolean
}

/**
 * Settle one grant removal owed for [roomId] under [pair], as `<pairing id>:<token>`
 * (the token empty when it was never learnt: the node is then asked for the room's
 * grant, which it hands back, and that is removed). Answers what is still owed
 * (null when nothing is) and the token now removed, if one was. A removal owed
 * under another pairing went with that pairing; a 403 means the node holds
 * nothing left to remove. Used by a room's [RoomSpry], and for rooms the phone
 * has left, at start-up and before any new grant.
 */
suspend fun settleRoomRemoval(client: SpryClient, pair: SpryPairing, roomId: String, entry: String, now: Long): Pair<String?, String?> {
    if (entry.substringBefore(':') != pair.id) return null to null
    var token = entry.substringAfter(':', "")
    return try {
        if (token.isEmpty()) token = client.grant(pair, roomId).token
        client.removeGrant(pair, SpryOffer(pair.endpoint, token, now + 1))
        null to token
    } catch (e: SpryException) {
        if (e.status == 403) null to token.ifEmpty { null } else (pair.id + ":" + token) to null
    }
}

/** A removal owed kept in memory only: for tests, and for a room with nowhere to keep it. */
class MemoryRemovalOwed : SpryRemovalOwed {
    @Volatile private var value: String? = null
    override fun get() = value
    override suspend fun set(value: String?): Boolean { this.value = value; return true }
}

/**
 * The grant removals owed for rooms this phone has left, kept on the phone by
 * room (`spry.left.<room>` in the app), each as `<pairing id>:<token>`. Each is
 * written before the node is asked, so a leave that is cancelled, or an app
 * that is closed mid-request, still owes it.
 */
interface SpryLeftStore {
    fun all(): Map<String, String>
    suspend fun set(roomId: String, value: String?): Boolean
}

/** Rooms left, kept in memory only: for tests. */
class MemoryLeftStore : SpryLeftStore {
    private val map = java.util.concurrent.ConcurrentHashMap<String, String>()
    override fun all(): Map<String, String> = HashMap(map)
    override suspend fun set(roomId: String, value: String?): Boolean { if (value == null) map.remove(roomId) else map[roomId] = value; return true }
}

/**
 * Settles the removals owed for rooms this phone has left. One settlement at a
 * time: a second caller waits for the first, then settles what is still owed.
 */
class SpryLeftRooms(private val client: SpryClient, private val store: SpryLeftStore, private val now: () -> Long) {
    private val lock = kotlinx.coroutines.sync.Mutex()

    // Keep failed writes here too. Some stores expose their new value in memory even when the write failed.
    private val pending = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** Record what [roomId] owes ([entry]: `<pairing id>:<token>`), before anything is asked of the node. */
    suspend fun owe(roomId: String, entry: String): Boolean = lock.withLock {
        pending[roomId] = entry
        store.set(roomId, entry).also { if (it) pending.remove(roomId) }
    }

    /** Whether a removal is still owed for [roomId]. */
    fun owes(roomId: String): Boolean = pending.containsKey(roomId) || store.all().containsKey(roomId)

    /** Ask the node to settle each removal owed, under [pair]. */
    suspend fun settle(pair: SpryPairing) = lock.withLock {
        for ((roomId, entry) in store.all() + pending) {
            pending[roomId] = entry
            if (!store.set(roomId, entry)) continue
            val (left, removed) = settleRoomRemoval(client, pair, roomId, entry, now())
            // If clearing fails, retry the known token. Looking it up again could create a new grant.
            pending[roomId] = left ?: removed?.let { pair.id + ":" + it } ?: entry
            if (store.set(roomId, left)) pending.remove(roomId)
        }
    }

    /**
     * Before a new grant in [roomId]: settle what is owed, waiting for a
     * settlement already running, and answer whether that room owes nothing.
     * While a removal is owed for the room, no grant may be asked for there:
     * the node would renew the old grant in place, for 30 days, with the
     * others' keys still on it, and the removal would later take away the
     * grant the room is using.
     */
    suspend fun clearFor(pair: SpryPairing, roomId: String): Boolean {
        settle(pair)
        return !owes(roomId)
    }
}

/**
 * A note a room keeps on the phone: the pairing id under which this phone was
 * last handed a grant there. Only then can the node hold one to remove when
 * the phone holds none in memory.
 */
interface SpryGrantHeld {
    fun get(): String?
    fun set(value: String?)
}

/** A grant-held note kept in memory only: for tests. */
class MemoryGrantHeld : SpryGrantHeld {
    @Volatile private var value: String? = null
    override fun get() = value
    override fun set(value: String?) { this.value = value }
}

/**
 * Who is asking the per-host check, as the phone knows them. [adult] is true
 * only for a phone known to be an adult's: one whose kind is unknown,
 * unreadable or disputed is a child's, which is the side that fails safe.
 */
data class CallServerChooser(
    val self: String,
    val adult: Boolean,
    /** A child's own guardians. */
    val guardians: Set<String>,
    /** What the person chose to use, once each: [callServerChoice] keys. */
    val consented: Set<String>,
    /** What the person said to stop using: [callServerChoice] keys. */
    val declined: Set<String>,
)

/**
 * What a child's phone keeps of the call servers typed in: `stun:` lines only
 * (first), which carry no login and relay nothing. Every other line (second)
 * is refused: a `turn:` server would see the phone's internet address, and a
 * child's phone reaches no server one of its guardians does not run.
 * Decided by the owner, 15 December 2026.
 */
fun childTypedServers(lines: List<String>): Pair<List<String>, List<String>> =
    lines.map { it.trim() }.filter { it.isNotEmpty() }.partition { it.lowercase().startsWith("stun:") || it.lowercase().startsWith("stuns:") }

/**
 * Whether a phone is known to be an adult's: only when the saved identity and
 * the household's own record both say it is not a child's. Either one missing
 * (null), or the two disagreeing, makes it a child's. One record is not
 * enough: a household file with its kind missing reads as an adult's.
 */
fun knownAdult(identitySaysChild: Boolean?, householdSaysChild: Boolean?): Boolean =
    identitySaysChild == false && householdSaysChild == false

/**
 * Kinclude's answer to the per-host check: whether this phone may use the
 * call server at [where] that the member [host] shares as their own (null:
 * nobody can be named). Whoever runs a server sees the internet address of
 * every phone that uses it. Decided by the owner, 15 December 2026.
 *
 * - What the person said to stop using is never used.
 * - An adult's phone: its own person's server, and otherwise only after a
 *   one-time choice ([callServerChoice]: the member, or the address when
 *   nobody can be named), whatever "Always relay calls" says. KithMoot uses
 *   another member's server without asking when "Always relay calls" is off;
 *   Kinclude always asks, in its own rooms and in KithMoot rooms alike.
 * - A child's phone: only a server one of its own guardians shares (by the
 *   signed family links), without asking, whatever "Always relay calls" says
 *   and whatever was consented to. Nothing else, and none nobody can be
 *   named for. A guardian approving another host does not exist.
 */
fun mayUseCallServer(who: CallServerChooser, host: String?, where: String): Boolean {
    val choice = callServerChoice(host, where)
    if (choice in who.declined) return false
    if (!who.adult) return host != null && host in who.guardians
    return host == who.self || choice in who.consented
}

/**
 * One room's call server: KithMoot's `SpryRoomAccess`, cut to what Kinclude
 * needs. A paired phone holds its own grant in the room and registers its own
 * key, so its calls use its own server everywhere. It shares that server (puts
 * the offer in the room and registers the other members' keys) only in a room
 * it made, or where its person chose to.
 *
 * A server another member shares is used only while [mayUse] says yes for
 * the member who shares it and where it is: the same place as KithMoot's
 * `mayUse` check, answered by the app ([mayUseCallServer]). Whoever runs it
 * sees this phone's internet address, on every login and as the relay. An offer this phone may not use is kept for the
 * screen and is never contacted. A second offer does not displace the one in
 * use while its logins work; when a login fails, the newest other one this
 * phone may use is tried.
 *
 * Logins are fetched only for a call: [prepare] before one, [renew] during
 * one. Nothing here polls while no call is on.
 */
class RoomSpry(
    private val client: SpryClient,
    private val pairing: () -> SpryPairing?,
    private val roomId: String,
    deviceSk: ByteArray,
    private val participant: String,
    device: String,
    private val madeHere: Boolean,
    private val chosen: () -> Boolean,
    private val roster: () -> List<SpryRosterRow>,
    private val removed: () -> Set<String>,
    private val publishOffer: suspend (SpryOffer) -> Unit,
    private val now: () -> Long = { System.currentTimeMillis() / 1000 },
    /** Whether this phone may use the call server the member `host` runs (null: nobody can be named). */
    private val mayUse: (host: String?, where: String) -> Boolean,
    /** The node no longer knows this phone's pairing. */
    private val onDropped: () -> Unit = {},
    /** A grant removal the node has not yet confirmed, if any. */
    private val owed: SpryRemovalOwed = MemoryRemovalOwed(),
    /**
     * Whether this phone's own pairing may carry calls here. False on a child's
     * phone: a pairing made before the rule is kept only so it can be removed,
     * never used for a call, never put first, never shared.
     */
    private val ownForCalls: () -> Boolean = { true },
    /**
     * Run before this phone asks the node for a new grant: the app settles removals
     * owed for rooms it has left. False while one is still owed for this room, and
     * then no grant is asked for.
     */
    private val beforeGrant: suspend () -> Boolean = { true },
    /** The pairing id under which this phone was last handed a grant here, kept across restarts. */
    private val held: SpryGrantHeld = MemoryGrantHeld(),
) {
    private val key = roomSpryKey(deviceSk)
    val publicKey: String = spryPublicKey(deviceSk)
    private val registrar = SpryRegistrar(publicKey, participant) { now() * 1000 }
    private val voucher = SpryVoucher(device, publicKey, now)
    private val lock = kotlinx.coroutines.sync.Mutex()
    private var own: SpryOffer? = null
    /** The newest descriptor from each device, with its event id, marked copies included, in the order they first published. As KithMoot's session keeps them. */
    private val offers = LinkedHashMap<String, Pair<SpryDescriptor, String>>()
    /** The offer this phone last used (endpoint and token), so another cannot displace it. */
    @Volatile private var using: String? = null
    @Volatile private var pendingRemoval: String? = null
    /** The room was left: nothing more is asked of the node here. */
    @Volatile private var left = false
    private val withdrawn = HashSet<String>()
    private val logins = LinkedHashMap<String, SpryLogin>()
    /** What the last request that failed said, for the call screen. */
    @Volatile var problem: String? = null; private set

    fun sharing(): Boolean = !left && pairing() != null && ownForCalls() && (madeHere || chosen())

    /**
     * A descriptor the room carries, from one device: its member's own offer, or
     * their marked copy of another's. Kept per device, the newest by `updatedAt`
     * (a tie goes to the larger event id), at most 256 devices: KithMoot's
     * `RoomSession.onSpryDescriptor`.
     */
    fun onSharedOffer(d: SpryDescriptor, eventId: String) {
        val offer = d.offer
        if (left || offer.token in withdrawn || runCatching { spryHttpsEndpoint(offer.endpoint) }.isFailure) return
        if (own?.token == offer.token) return
        synchronized(offers) {
            val old = offers[d.device]
            val newer = old == null || d.updatedAt > old.first.updatedAt || d.updatedAt == old.first.updatedAt && eventId > old.second
            if (newer && (old != null || offers.size < 256)) offers[d.device] = d to eventId
        }
    }

    private fun id(offer: SpryOffer) = offer.endpoint + ":" + offer.token

    /** Each distinct offer on the table, with the member who runs it when the room can name one. */
    private fun live(): List<Pair<SpryOffer, String?>> = synchronized(offers) {
        val gone = removed(); val t = now()
        offers.entries.removeAll { it.value.first.participant in gone || it.value.first.offer.expiresAt <= t }
        val all = offers.values.map { it.first }
        all.map { it.offer }.filter { it.token !in withdrawn && it.token != own?.token }.distinctBy(::id)
            .map { it to spryOfferHost(all, it.endpoint, it.token) }
    }

    /** When an offer was last published, by any device: the newest is tried first, as KithMoot moves to the newest descriptor. */
    private fun publishedAt(o: SpryOffer): Long = synchronized(offers) {
        offers.values.filter { id(it.first.offer) == id(o) }.maxOfOrNull { it.first.updatedAt } ?: 0
    }

    /** The servers shared here, for the screen. */
    fun offered(): List<SharedCallServer> = live().map { (o, host) -> SharedCallServer(host, where(o), mayUse(host, where(o))) }

    private fun where(o: SpryOffer): String = java.net.URI(o.endpoint).host

    /** Keep the current server while it works. A failed login rules it out for this pass only. */
    private fun shared(tried: Set<String> = emptySet()): SpryOffer? {
        if (left) return null
        val usable = live().filter { (o, host) -> id(o) !in tried && mayUse(host, where(o)) }.map { it.first }
        return usable.firstOrNull { id(it) == using } ?: usable.maxByOrNull(::publishedAt)
    }

    /** Whether any server could carry a call here: this phone's own, or one shared and agreed to. */
    fun available(): Boolean = !left && (pairing() != null && ownForCalls() || shared() != null)

    /** Make sure this phone's own grant is current, registered and, where it
     *  shares, published. Called when the room opens and its roster changes. */
    suspend fun maintain() = lock.withLock { maintainLocked() }

    /** Whether stopping sharing here is still waiting for the node to confirm. */
    fun removalOwed(): Boolean = pendingRemoval != null || owed.get() != null

    /**
     * Settle a removal owed before anything else is asked of the node. True when
     * none is owed or it is now done; false while the node still has not
     * confirmed, and then no new grant may be asked for.
     */
    private suspend fun settleOwed(pair: SpryPairing): Boolean {
        val entry = pendingRemoval ?: owed.get() ?: return true
        pendingRemoval = entry
        if (!owed.set(entry)) { problem = SPRY_REMOVAL_OWED; return false }
        val (still, removed) = settleRoomRemoval(client, pair, roomId, entry, now())
        // A token learnt is never used here again, removed or not.
        (removed ?: still?.substringAfter(':', "")?.ifEmpty { null })?.let { withdrawn += it }
        pendingRemoval = still ?: removed?.let { pair.id + ":" + it } ?: entry
        if (!owed.set(still)) { problem = SPRY_REMOVAL_OWED; return false }
        pendingRemoval = null
        if (still == null) held.set(null) else problem = SPRY_REMOVAL_OWED
        return still == null
    }

    private suspend fun maintainLocked() {
        if (left) { own = null; return }
        val pair = pairing() ?: run { own = null; return }
        if (!settleOwed(pair)) { own = null; return }
        if (!ownForCalls()) { own = null; return }
        if (own?.endpoint != pair.endpoint) { own = null; registrar.reset() }
        if ((own?.expiresAt ?: 0) - now() < SPRY_REGRANT_SECONDS) {
            // A removal owed for this room since it was left goes first; until it is settled, no grant.
            val clear = try { beforeGrant() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { false }
            if (left) return
            if (!clear) { own = null; problem = SPRY_REMOVAL_OWED; return }
            own = try { client.grant(pair, roomId).also { held.set(pair.id) } } catch (e: SpryException) {
                // 403 is the node's answer here to a pairing it does not hold: it was removed there.
                if (e.status == 403) { problem = SPRY_DROPPED; onDropped() } else problem = e.message
                null
            }
        }
        if (left) return
        val mine = own ?: return
        val shared = shared()
        runCatching { registrar.register(mine.token, roster(), removed(), sharing()) { c, r -> client.registerDevices(pair, mine, c, r) } }
        if (left) return
        if (sharing()) runCatching { publishOffer(mine) }
        for (v in voucher.due(listOf(shared), mine.token, roster())) runCatching { client.vouch(v.offer, key, listOf(v.key)) }
    }

    /** The call servers for a call starting now, or empty when none answers. */
    suspend fun prepare(): List<IceServer> = lock.withLock {
        if (left) return@withLock emptyList()
        problem = null
        if (pairing() != null) maintainLocked()
        refreshLogins()
        best()
    }

    /** During a call: new servers when a login was renewed, else null. */
    suspend fun renew(): List<IceServer>? = lock.withLock {
        if (left) return@withLock null
        val before = best()
        problem = null
        refreshLogins()
        best().takeIf { it != before && it.isNotEmpty() }
    }

    private suspend fun refreshLogins() {
        if (left) return
        val t = now()
        logins.entries.removeAll { it.value.expiresAt <= t }
        own?.let { login(it, mine = true, t) }
        // A shared server whose login fails (its sharer stopped, or it is down) gives way to
        // the next one this phone may use, in this same call, as KithMoot moves to the newest.
        val tried = HashSet<String>()
        while (true) {
            val s = shared(tried) ?: break
            tried += id(s)
            if (login(s, mine = false, t)) { using = id(s); break }
        }
        if (left) return
        val shared = shared()
        val o = own
        if (o != null) for (v in voucher.due(listOf(shared), o.token, roster())) runCatching { client.vouch(v.offer, key, listOf(v.key)) }
        else for (v in voucher.due(listOf(shared), null, roster())) runCatching { client.vouch(v.offer, key, listOf(v.key)) }
    }

    /** A login for [offer], unless one still has long enough. False when the node refused or did not answer. */
    private suspend fun login(offer: SpryOffer, mine: Boolean, t: Long): Boolean {
        if (left || offer.expiresAt <= t || offer.token in withdrawn) return false
        val id = id(offer)
        if ((logins[id]?.expiresAt ?: 0) - t > SPRY_RENEW_SECONDS) return true
        return try {
            logins[id] = client.credentials(offer, key, shared = !mine)
            if (!mine) voucher.redeemed(offer)
            true
        } catch (e: SpryException) {
            problem = e.message
            if (mine && e.status == 403) own = null
            if (!mine && e.status == 403) logins.remove(id)
            false
        }
    }

    /** This phone's own server first, then the shared one. */
    private fun best(): List<IceServer> {
        val order = listOfNotNull(own, shared()).map { it.endpoint + ":" + it.token }
        return order.firstNotNullOfOrNull { logins[it] }?.iceServers() ?: emptyList()
    }

    /**
     * Stop sharing here, in KithMoot's order (`SpryRoomAccess.setShare`): this
     * phone stops first (its grant is put down and never published again), then
     * the node is asked to drop it, so access already handed out ends within
     * five minutes, and a fresh grant carries this phone's own calls. False when
     * the node did not confirm: the others may then keep access until the grant
     * runs out, and the caller must say so. A node that no longer holds the
     * grant (403) has nothing left to remove.
     *
     * Holding no grant in memory (after a restart, before the room's first
     * maintain, or after asking for one failed) does not mean the node holds
     * none: it is asked for this room's grant first, which hands back the one
     * it has, and that is removed. False when it cannot be asked.
     */
    suspend fun stopSharing(): Boolean = lock.withLock { removeOwnLocked() }

    /**
     * What this room owes the node once this phone stops holding its grant: the
     * removal owed already, or the grant in hand, or, holding none in memory, the
     * room's grant when this phone was handed one under [pair] (the token then
     * unknown). Null when the phone never held one here: nothing is asked then,
     * so no grant is made only to be removed.
     */
    private fun owing(pair: SpryPairing): String? =
        pendingRemoval ?: owed.get() ?: own?.let { pair.id + ":" + it.token } ?: (pair.id + ":").takeIf { held.get() == pair.id }

    private suspend fun removeOwnLocked(): Boolean {
        val pair = pairing() ?: run { own = null; return true }
        // One already owed: settle it, and ask for nothing new.
        if (removalOwed()) return settleOwed(pair)
        val entry = owing(pair) ?: run { own = null; return true }
        // Written before the node is asked: a request cancelled, or an app closed meanwhile, still owes it.
        pendingRemoval = entry
        own?.let { withdrawn += it.token }
        own = null; registrar.reset()
        // Not confirmed: kept, and asked again before any new grant here; until then the others keep access.
        return settleOwed(pair)
    }

    /**
     * Leaving the room: this phone stops here for good (nothing more is asked of
     * the node for this room, by this object or a call it starts), and answers
     * what the room still owes the node, for the app to keep and settle
     * ([SpryLeftRooms]): `<pairing id>:<token>`, the token empty when unknown;
     * null when nothing is owed. Asks the node nothing itself.
     */
    suspend fun leave(): String? = lock.withLock {
        retire()
        val pair = pairing()
        val entry = pair?.let(::owing)
        own?.let { withdrawn += it.token }
        own = null; registrar.reset()
        entry
    }

    internal fun retire() { left = true }

    /** Forget, once the app has written down what [leave] answered, what this room owed. */
    suspend fun handedOver() { pendingRemoval = null; owed.set(null); held.set(null) }

    /** The pairing is gone (unpaired): the node dropped its grants, so nothing is held or owed here. */
    suspend fun unpaired() = lock.withLock {
        own = null; registrar.reset(); handedOver()
    }
}
