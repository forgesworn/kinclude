package app.kinclude.core

import dev.forgesworn.kithmoot.crypto.Digests
import dev.forgesworn.kithmoot.crypto.Entropy
import dev.forgesworn.kithmoot.crypto.toHex
import dev.forgesworn.kithmoot.protocol.Events
import dev.forgesworn.kithmoot.protocol.NostrEvent
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Base64

/**
 * A Spry node in memory, held to spry-turn `docs/api.md`'s room-grant rules:
 * every request NIP-98 signed and bound to its URL and body, grants per
 * pairing and scope, sealing, confirmed and vouched keys, five-minute logins.
 */
class FakeSpry(val host: String = "node.example.org", var clock: Long = 1_800_000_000) : SpryHttp {
    val endpoint = "https://$host"
    private val codes = HashSet<String>()
    private val pairings = HashMap<String, String>() // id -> pairing pubkey
    class Grant(val token: String, val pairing: String, var expiresAt: Long) {
        var sealed = false; val confirmed = HashSet<String>(); val vouched = HashSet<String>(); var revision = 0L
    }
    val grants = HashMap<String, Grant>() // scope -> grant
    val requests = ArrayList<String>()
    var loginCount = 0

    fun pairingLink(): String {
        val code = Entropy.bytes(32).let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }
        codes += code
        val json = buildJsonObject { put("v", 1); put("endpoint", endpoint); put("code", code); put("expiresAt", clock + 300) }.toString()
        return "$endpoint/pair#spry=" + Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray())
    }

    private fun token() = Base64.getUrlEncoder().withoutPadding().encodeToString(Entropy.bytes(32))

    override suspend fun post(url: String, body: ByteArray, authorization: String): Pair<Int, String> {
        val path = url.removePrefix(endpoint)
        requests += path
        val event = NostrEvent.fromJson(Json.parseToJsonElement(String(Base64.getDecoder().decode(authorization.removePrefix("Nostr ")))))
        if (event.kind != 27235 || !Events.verify(event) || event.tagValue("u") != url || event.tagValue("method") != "POST" ||
            event.tagValue("payload") != Digests.sha256(body).toHex()) return 401 to """{"error":"Sign in again."}"""
        val signer = event.pubkey
        val b = Json.parseToJsonElement(String(body)).jsonObject
        fun s(k: String) = b[k]?.jsonPrimitive?.content
        fun refuse(code: Int, m: String) = code to """{"error":"$m"}"""
        return when (path) {
            "/v1/pairings/claim" -> {
                if (!codes.remove(s("code"))) return refuse(403, "Approval required.")
                val id = token(); pairings[id] = signer
                200 to buildJsonObject { put("version", 1); put("id", id); put("endpoint", endpoint) }.toString()
            }
            "/v1/pairings/remove-self" -> { pairings.remove(s("id")); 200 to "{}" }
            "/v1/grants" -> {
                val id = s("pairing")!!
                if (pairings[id] != signer) return refuse(403, "Approval required.")
                val g = grants.getOrPut(s("scope")!!) { Grant(token(), id, 0) }
                g.expiresAt = clock + 30L * 86400
                200 to buildJsonObject { put("v", 1); put("endpoint", endpoint); put("token", g.token); put("expiresAt", g.expiresAt) }.toString()
            }
            "/v1/grants/remove" -> {
                val g = grants.values.firstOrNull { it.token == s("grant") && pairings[it.pairing] == signer } ?: return refuse(403, "Approval required.")
                grants.values.remove(g); 200 to """{"removed":true}"""
            }
            "/v1/grants/devices" -> {
                val g = grants.values.firstOrNull { it.token == s("grant") } ?: return refuse(403, "Call access has expired.")
                if (pairings[g.pairing] != signer || g.pairing != s("pairing")) return refuse(403, "Approval required.")
                val rev = b["revision"]!!.jsonPrimitive.content.toLong()
                if (rev <= g.revision) return refuse(409, "Out of date. Try again.")
                g.revision = rev
                b["remove"]!!.jsonArray.forEach { g.confirmed -= it.jsonPrimitive.content; g.vouched -= it.jsonPrimitive.content }
                b["add"]!!.jsonArray.forEach { g.confirmed += it.jsonPrimitive.content; g.vouched -= it.jsonPrimitive.content }
                if (b["seal"]?.jsonPrimitive?.booleanOrNull == true) g.sealed = true
                200 to buildJsonObject { put("v", 1); put("sealed", g.sealed); put("enforced", g.sealed); put("devices", g.confirmed.size + g.vouched.size) }.toString()
            }
            "/v1/grants/vouch" -> {
                val g = grants.values.firstOrNull { it.token == s("grant") } ?: return refuse(403, "Call access has expired.")
                if (signer !in g.confirmed) return refuse(403, "Call access has expired.")
                val add = b["add"]!!.jsonArray.map { it.jsonPrimitive.content }
                add.filter { it !in g.confirmed }.forEach { g.vouched += it }
                200 to buildJsonObject { put("v", 1); put("added", add.size) }.toString()
            }
            "/v1/credentials" -> {
                val g = grants.values.firstOrNull { it.token == s("grant") && it.expiresAt > clock } ?: return refuse(403, "Call access has expired.")
                if (g.sealed && signer !in g.confirmed && signer !in g.vouched) return refuse(403, "Call access has expired.")
                loginCount++
                val exp = clock + 300
                200 to buildJsonObject {
                    put("urls", buildJsonArray { add("turn:$host:3478?transport=udp"); add("turns:turn.$host:443?transport=tcp") })
                    put("username", "$exp:" + Entropy.bytes(12).toHex()); put("credential", Base64.getEncoder().encodeToString(Entropy.bytes(20)))
                    put("expiresAt", exp); put("accessExpiresAt", g.expiresAt)
                }.toString()
            }
            else -> refuse(404, "Not found.")
        }
    }
}

class SpryTest {
    private val node = FakeSpry()
    private val client = SpryClient(node) { node.clock }

    private fun room(pair: SpryPairing?, roomId: String, made: Boolean, roster: () -> List<SpryRosterRow>, published: MutableList<dev.forgesworn.kithmoot.protocol.SpryOffer>,
                     who: String = "aa".repeat(32)): Pair<RoomSpry, ByteArray> {
        val sk = Entropy.bytes(32)
        return RoomSpry(client, { pair }, roomId, sk, who, dev.forgesworn.kithmoot.crypto.Schnorr.publicKeyHex(sk), made, { false }, roster, { emptySet() },
            { published += it }, { node.clock }) to sk
    }

    @Test fun aPairingLinkIsClaimedAndRefusedTwice() = runBlocking {
        val link = node.pairingLink()
        val pair = client.pair(SpryPairLink.parse(link, node.clock))
        assertEquals(node.endpoint, pair.endpoint)
        try { client.pair(SpryPairLink.parse(link, node.clock)); fail() } catch (e: SpryException) { assertEquals(403, e.status) }
    }

    @Test fun anExpiredOrForeignLinkIsRefusedBeforeAnyRequest() {
        val link = node.pairingLink()
        try { SpryPairLink.parse(link, node.clock + 400); fail() } catch (_: IllegalArgumentException) {}
        try { SpryPairLink.parse("https://example.org/#spry=bm9wZQ", node.clock); fail() } catch (_: IllegalArgumentException) {}
        assertTrue(node.requests.isEmpty())
    }

    @Test fun theMakerSharesAndAMemberWhoNeverPairedGetsALoginOnceRegistered() = runBlocking {
        val pair = client.pair(SpryPairLink.parse(node.pairingLink(), node.clock))
        val roomId = "11".repeat(32)
        val rows = ArrayList<SpryRosterRow>()
        val published = ArrayList<dev.forgesworn.kithmoot.protocol.SpryOffer>()
        val (mum, _) = room(pair, roomId, made = true, { rows }, published)
        val (kid, _) = room(null, roomId, made = false, { rows }, ArrayList(), who = "bb".repeat(32))
        rows += SpryRosterRow("aa".repeat(32), "d1", mum.publicKey, false)
        rows += SpryRosterRow("bb".repeat(32), "d2", kid.publicKey, false)

        val servers = mum.prepare()
        assertTrue(servers.isNotEmpty() && servers.all { it.username != null })
        assertEquals(1, published.size)
        val grant = node.grants.values.single()
        assertTrue("sealed once everyone present has a key", grant.sealed)
        assertTrue(kid.publicKey in grant.confirmed)

        kid.onSharedOffer(published.single())
        assertTrue(kid.available())
        assertTrue(kid.prepare().isNotEmpty())
    }

    @Test fun aSealedGrantRefusesAKeyNobodyRegistered() = runBlocking {
        val pair = client.pair(SpryPairLink.parse(node.pairingLink(), node.clock))
        val rows = ArrayList<SpryRosterRow>()
        val published = ArrayList<dev.forgesworn.kithmoot.protocol.SpryOffer>()
        val (mum, _) = room(pair, "22".repeat(32), made = true, { rows }, published)
        rows += SpryRosterRow("aa".repeat(32), "d1", mum.publicKey, false)
        mum.prepare()
        val (stranger, _) = room(null, "22".repeat(32), made = false, { rows }, ArrayList(), who = "cc".repeat(32))
        stranger.onSharedOffer(published.single())
        assertTrue(stranger.prepare().isEmpty())
        assertEquals(SPRY_SHARED_UNAVAILABLE, stranger.problem)
    }

    @Test fun aPairedPhoneThatDoesNotShareKeepsItsGrantToItself() = runBlocking {
        val pair = client.pair(SpryPairLink.parse(node.pairingLink(), node.clock))
        val rows = ArrayList<SpryRosterRow>()
        val published = ArrayList<dev.forgesworn.kithmoot.protocol.SpryOffer>()
        val (dad, _) = room(pair, "33".repeat(32), made = false, { rows }, published)
        rows += SpryRosterRow("aa".repeat(32), "d1", dad.publicKey, false)
        rows += SpryRosterRow("bb".repeat(32), "d2", "dd".repeat(32), false)
        assertTrue(dad.prepare().isNotEmpty())
        assertTrue(published.isEmpty())
        assertFalse("dd".repeat(32) in node.grants.values.single().confirmed)
    }

    @Test fun loginsAreFetchedOnlyForCallsAndRenewedNearTheirEnd() = runBlocking {
        val pair = client.pair(SpryPairLink.parse(node.pairingLink(), node.clock))
        val rows = ArrayList<SpryRosterRow>()
        val (mum, _) = room(pair, "44".repeat(32), made = true, { rows }, ArrayList())
        rows += SpryRosterRow("aa".repeat(32), "d1", mum.publicKey, false)
        mum.maintain()
        assertEquals("keeping the grant fetches no login", 0, node.loginCount)
        val first = mum.prepare()
        assertEquals(1, node.loginCount)
        node.clock += 100
        assertEquals(null, mum.renew())
        assertEquals(1, node.loginCount)
        node.clock += 120
        val next = mum.renew()
        assertNotNull(next)
        assertTrue(next != first)
        assertEquals(2, node.loginCount)
    }

    @Test fun aLoginFromAnotherHostIsRefused() {
        val exp = 1_800_000_300L
        val answer = Json.parseToJsonElement(buildJsonObject {
            put("urls", buildJsonArray { add("turn:evil.example.com:3478?transport=udp") })
            put("username", "$exp:" + "ab".repeat(12)); put("credential", "A".repeat(27) + "="); put("expiresAt", exp); put("accessExpiresAt", exp)
        }.toString()) as JsonObject
        try { SpryClient.parseLogin("https://node.example.org", answer, 1_800_000_000); fail() } catch (e: SpryException) { assertEquals(0, e.status) }
    }

    @Test fun onlyPublicHttpsNodesAreAccepted() {
        for (bad in listOf("http://node.example.org", "https://localhost", "https://192.168.1.2", "https://node.example.org/path", "spry:abc"))
            try { spryHttpsEndpoint(bad); fail(bad) } catch (_: IllegalArgumentException) {}
        assertEquals("https://node.example.org", spryHttpsEndpoint("https://Node.Example.org/"))
    }
}
