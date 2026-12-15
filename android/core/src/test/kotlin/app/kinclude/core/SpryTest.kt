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
    /** The node cannot be reached: every request fails as a dead connection does. */
    var down = false
    fun pairingCount() = pairings.size
    /** The owner removes a pairing at the node, as its own screen lets them. */
    fun dropPairings() { pairings.clear(); grants.clear() }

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
        if (down) throw java.io.IOException("unreachable")
        val event = NostrEvent.fromJson(Json.parseToJsonElement(String(Base64.getDecoder().decode(authorization.removePrefix("Nostr ")))))
        if (event.kind != 27235 || !Events.verify(event) || event.tagValue("u") != url || event.tagValue("method") != "POST" ||
            event.tagValue("payload") != Digests.sha256(body).toHex()) return 401 to """{"error":"Sign in again."}"""
        val signer = event.pubkey
        val b = Json.parseToJsonElement(String(body)).jsonObject
        fun s(k: String) = b[k]?.jsonPrimitive?.content
        fun refuse(code: Int, m: String) = code to """{"error":"$m"}"""
        return when (path) {
            "/v1/pairings/claim" -> {
                // As the real node answers (spry-access, "/v1/pairings/claim"): 401 for a link used, expired, or over its 16 pairings.
                if (pairings.size >= 16 || !codes.remove(s("code"))) return refuse(401, "This pairing link has expired. Open Spry and pair again.")
                val id = token(); pairings[id] = signer
                200 to buildJsonObject { put("version", 1); put("id", id); put("endpoint", endpoint) }.toString()
            }
            "/v1/pairings/remove-self" -> {
                if (pairings[s("id")] != signer) return refuse(403, "Approval required.")
                val id = s("id")!!; pairings.remove(id); grants.values.removeAll { it.pairing == id }; 200 to "{}"
            }
            "/v1/grants" -> {
                val id = s("pairing")!!
                if (pairings[id] != signer) return refuse(403, "Spry is no longer paired. Pair it again.")
                // As spry-access renews: the grant for this pairing and scope, in place, same token, its keys kept;
                // a new one only when none stands, and at most 64.
                val key = id + ":" + s("scope")!!
                if (key !in grants && grants.size >= 64) return refuse(429, "Spry is already helping too many calls.")
                val g = grants.getOrPut(key) { Grant(token(), id, 0) }
                g.expiresAt = clock + 30L * 86400
                200 to buildJsonObject { put("v", 1); put("endpoint", endpoint); put("token", g.token); put("expiresAt", g.expiresAt) }.toString()
            }
            "/v1/grants/remove" -> {
                // As spry-access removes: the pairing must be the signer's; a grant already gone is removed
                // (answered as such); another pairing's grant is refused.
                val id = s("pairing")
                if (id == null || pairings[id] != signer) return refuse(403, "Approval required.")
                val g = grants.values.firstOrNull { it.token == s("grant") }
                if (g != null && g.pairing != id) return refuse(403, "Approval required.")
                if (g != null) grants.values.remove(g)
                200 to """{"removed":true}"""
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
        return RoomSpry(client, { pair }, roomId, sk, who, dev.forgesworn.kithmoot.crypto.Schnorr.publicKeyHex(sk), made, { chosen }, roster, { removed },
            { published += it }, { node.clock }, mayUse = { host, _ -> host != null && host in agreed }, onDropped = { dropped++ },
            owed = owedIn.getOrPut(roomId + who) { MemoryRemovalOwed() }, held = heldIn.getOrPut(roomId + who) { MemoryGrantHeld() }) to sk
    }
    /** What the phone keeps on disk for each room, shared by every RoomSpry made for it here, as across a restart. */
    private val owedIn = HashMap<String, MemoryRemovalOwed>()
    private val heldIn = HashMap<String, MemoryGrantHeld>()
    /** The app's answer to the per-host check: the members whose call server the phone under test may use. */
    private val agreed = HashSet<String>()
    private var chosen = false
    private var removed = emptySet<String>()
    private var dropped = 0
    private val mumPk = "aa".repeat(32)

    /** A descriptor arriving from [device] of member [from], newer than anything that device sent before. */
    private var heard = 0L
    private fun RoomSpry.hear(offer: dev.forgesworn.kithmoot.protocol.SpryOffer, from: String, device: String = from) =
        onSharedOffer(dev.forgesworn.kithmoot.protocol.SpryDescriptor(offer, from, ++heard, kotlinx.serialization.json.JsonArray(emptyList()),
            kotlinx.serialization.json.JsonArray(emptyList()), device), "")

    @Test fun aPairingLinkIsClaimedAndRefusedTwice() = runBlocking {
        val link = node.pairingLink()
        val pair = client.pair(SpryPairLink.parse(link, node.clock))
        assertEquals(node.endpoint, pair.endpoint)
        try { client.pair(SpryPairLink.parse(link, node.clock)); fail() } catch (e: SpryException) { assertEquals(401, e.status) }
    }

    @Test fun aRequestThatTimesOutIsAFailureNotACancellation() = runBlocking {
        val slow = SpryClient(object : SpryHttp {
            override suspend fun post(url: String, body: ByteArray, authorization: String): Pair<Int, String> =
                kotlinx.coroutines.withTimeout(20) { kotlinx.coroutines.delay(5_000); 200 to "{}" }
        }) { node.clock }
        try { slow.pair(SpryPairLink.parse(node.pairingLink(), node.clock)); fail() }
        catch (e: SpryException) { assertEquals(0, e.status) }
    }

    @Test fun aCallersOwnTimeoutStaysACancellation() = runBlocking {
        val slow = SpryClient(object : SpryHttp {
            override suspend fun post(url: String, body: ByteArray, authorization: String): Pair<Int, String> {
                kotlinx.coroutines.delay(5_000); return 200 to "{}"
            }
        }) { node.clock }
        val answer = kotlinx.coroutines.withTimeoutOrNull(30) { slow.pair(SpryPairLink.parse(node.pairingLink(), node.clock)) }
        assertEquals(null, answer)
    }

    @Test fun theFakeRemovesAsTheRealNodeDoes() = runBlocking {
        val pair = client.pair(SpryPairLink.parse(node.pairingLink(), node.clock))
        val grant = client.grant(pair, "12".repeat(32))
        assertEquals("renewed in place, same token", grant.token, client.grant(pair, "12".repeat(32)).token)
        client.removeGrant(pair, grant)
        client.removeGrant(pair, grant) // already gone: answered as removed
        val other = client.pair(SpryPairLink.parse(node.pairingLink(), node.clock))
        val theirs = client.grant(other, "13".repeat(32))
        try { client.removeGrant(pair, theirs); fail("removed another pairing's grant") } catch (e: SpryException) { assertEquals(403, e.status) }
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

        kid.hear(published.single(), mumPk)
        assertFalse("not used until the person agrees", kid.available())
        assertTrue(kid.prepare().isEmpty())
        assertEquals("and the node is never asked", 0, node.requests.count { it == "/v1/credentials" } - 1)
        assertEquals(listOf(SharedCallServer(mumPk, node.host, false)), kid.offered())
        agreed += mumPk
        assertTrue(kid.available())
        assertTrue(kid.prepare().isNotEmpty())
    }

    @Test fun anotherMembersOfferDoesNotDisplaceTheOneInUse() = runBlocking {
        val other = FakeSpry("other.example.org", node.clock)
        val elsewhere = SpryClient(other) { node.clock }
        val rows = ArrayList<SpryRosterRow>()
        val roomId = "55".repeat(32)
        val published = ArrayList<dev.forgesworn.kithmoot.protocol.SpryOffer>()
        val (mum, _) = room(client.pair(SpryPairLink.parse(node.pairingLink(), node.clock)), roomId, made = true, { rows }, published)
        val (kid, _) = room(null, roomId, made = false, { rows }, ArrayList(), who = "bb".repeat(32))
        rows += SpryRosterRow(mumPk, "d1", mum.publicKey, false)
        rows += SpryRosterRow("bb".repeat(32), "d2", kid.publicKey, false)
        mum.prepare()
        kid.hear(published.single(), mumPk)
        agreed += mumPk
        assertTrue(kid.prepare().let { it.isNotEmpty() && it.all { s -> s.urls.contains(node.host) } })

        // Somebody else in the room offers their own node: it is listed, never contacted, and changes nothing.
        val theirs = elsewhere.grant(elsewhere.pair(SpryPairLink.parse(other.pairingLink(), node.clock)), roomId)
        val before = other.requests.size
        kid.hear(theirs, "cc".repeat(32))
        assertTrue(kid.prepare().all { it.urls.contains(node.host) })
        assertEquals(before, other.requests.size)
        assertEquals(setOf(SharedCallServer(mumPk, node.host, true), SharedCallServer("cc".repeat(32), other.host, false)), kid.offered().toSet())

        // A member removed from the room takes their offer with them.
        removed = setOf(mumPk)
        assertTrue(kid.offered().none { it.host == mumPk })
        assertFalse(kid.available())
    }

    @Test fun aMarkedCopyNamesNobodyAndTwoUnmarkedPublishersNameNobody() = runBlocking {
        val rows = ArrayList<SpryRosterRow>()
        val roomId = "88".repeat(32)
        val published = ArrayList<dev.forgesworn.kithmoot.protocol.SpryOffer>()
        val (mum, _) = room(client.pair(SpryPairLink.parse(node.pairingLink(), node.clock)), roomId, made = true, { rows }, published)
        val (kid, _) = room(null, roomId, made = false, { rows }, ArrayList(), who = "bb".repeat(32))
        rows += SpryRosterRow(mumPk, "d1", mum.publicKey, false)
        rows += SpryRosterRow("bb".repeat(32), "d2", kid.publicKey, false)
        mum.prepare()
        val offer = published.single()
        agreed += mumPk; agreed += "cc".repeat(32)

        // Only a copy has arrived, from somebody who does not run the server: the room cannot say whose it is.
        kid.hear(offer.copy(relayed = true), "cc".repeat(32))
        assertEquals(listOf(SharedCallServer(null, node.host, false)), kid.offered())
        assertFalse(kid.available())

        // Its owner's own descriptor names them, the copy beside it or not.
        kid.hear(offer, mumPk)
        assertEquals(listOf(SharedCallServer(mumPk, node.host, true)), kid.offered())

        // An older client's unmarked copy makes two publishers: nobody is named.
        kid.hear(offer, "cc".repeat(32))
        assertEquals(listOf(SharedCallServer(null, node.host, false)), kid.offered())
    }

    @Test fun offersAreKeptPerDeviceSoAPersonsTwoPhonesNeitherHideNorUnnameTheirServer() = runBlocking {
        val other = FakeSpry("other.example.org", node.clock)
        val elsewhere = SpryClient(other) { node.clock }
        val rows = ArrayList<SpryRosterRow>()
        val roomId = "77".repeat(32)
        val published = ArrayList<dev.forgesworn.kithmoot.protocol.SpryOffer>()
        val (mum, _) = room(client.pair(SpryPairLink.parse(node.pairingLink(), node.clock)), roomId, made = true, { rows }, published)
        val (kid, _) = room(null, roomId, made = false, { rows }, ArrayList(), who = "bb".repeat(32))
        rows += SpryRosterRow(mumPk, "d1", mum.publicKey, false)
        rows += SpryRosterRow("bb".repeat(32), "d2", kid.publicKey, false)
        mum.prepare()
        val first = published.single()
        val second = elsewhere.grant(elsewhere.pair(SpryPairLink.parse(other.pairingLink(), node.clock)), roomId)

        // One person, two phones, each publishing its own server: both stay listed, both named as theirs.
        kid.hear(first, mumPk, device = "phone-1")
        kid.hear(second, mumPk, device = "phone-2")
        assertEquals(setOf(SharedCallServer(mumPk, node.host, false), SharedCallServer(mumPk, other.host, false)), kid.offered().toSet())

        // Both phones publishing the same offer unmarked still name the one person.
        kid.hear(first, mumPk, device = "phone-2")
        assertEquals(listOf(SharedCallServer(mumPk, node.host, false)), kid.offered())

        // An older descriptor from a device does not replace its newer one.
        kid.onSharedOffer(dev.forgesworn.kithmoot.protocol.SpryDescriptor(second, mumPk, 0, kotlinx.serialization.json.JsonArray(emptyList()),
            kotlinx.serialization.json.JsonArray(emptyList()), "phone-2"), "")
        assertEquals(listOf(SharedCallServer(mumPk, node.host, false)), kid.offered())
    }

    @Test fun aChildsPhoneKeepsOnlyStunLinesTyped() {
        val (kept, refused) = childTypedServers(listOf("stun:stun.example.org:3478", " turn:turn.example.org:3478 user pass ", "turns:t.example.org:443 u p", "STUN:other.example.org", ""))
        assertEquals(listOf("stun:stun.example.org:3478", "STUN:other.example.org"), kept)
        assertEquals(listOf("turn:turn.example.org:3478 user pass", "turns:t.example.org:443 u p"), refused)
    }

    @Test fun aPairingOnAChildsPhoneIsKeptOnlySoItCanBeRemoved() = runBlocking {
        val pair = client.pair(SpryPairLink.parse(node.pairingLink(), node.clock))
        val rows = ArrayList<SpryRosterRow>()
        val published = ArrayList<dev.forgesworn.kithmoot.protocol.SpryOffer>()
        val sk = Entropy.bytes(32)
        chosen = true
        val held = MemoryGrantHeld()
        val kid = RoomSpry(client, { pair }, "66".repeat(32), sk, "bb".repeat(32), dev.forgesworn.kithmoot.crypto.Schnorr.publicKeyHex(sk), true, { chosen }, { rows },
            { removed }, { published += it }, { node.clock }, mayUse = { _, _ -> false }, ownForCalls = { false }, held = held)
        rows += SpryRosterRow("bb".repeat(32), "d1", kid.publicKey, false)
        val before = node.requests.size
        assertFalse("not shared, even in a room it made", kid.sharing())
        assertFalse("not a server this phone can call through", kid.available())
        assertTrue(kid.prepare().isEmpty())
        assertEquals("the node was never asked for a grant or a login", before, node.requests.size)
        assertTrue(published.isEmpty())

        // A grant shared before the rule can still be removed.
        val earlier = RoomSpry(client, { pair }, "66".repeat(32), sk, "bb".repeat(32), kid.publicKey, true, { chosen }, { rows },
            { removed }, { published += it }, { node.clock }, mayUse = { _, _ -> false }, held = held)
        earlier.maintain()
        assertEquals(1, node.grants.size)
        assertTrue(kid.stopSharing())
        assertTrue(node.grants.isEmpty())
        chosen = false
    }

    private val me = "aa".repeat(32); private val mum = "bb".repeat(32); private val friend = "cc".repeat(32)
    private fun adult(consented: Set<String> = emptySet(), declined: Set<String> = emptySet()) =
        CallServerChooser(me, adult = true, guardians = emptySet(), consented, declined)
    private fun child(consented: Set<String> = emptySet(), declined: Set<String> = emptySet(), guardians: Set<String> = setOf(mum)) =
        CallServerChooser(me, adult = false, guardians, consented, declined)
    private val at = "node.example.org"

    @Test fun anAdultsPhoneAsksBeforeUsingAnyoneElsesServer() {
        assertFalse("not chosen: not used", mayUseCallServer(adult(), friend, at))
        assertTrue("its own person's: used", mayUseCallServer(adult(), me, at))
        assertTrue("chosen: used", mayUseCallServer(adult(consented = setOf(friend)), friend, at))
        assertFalse("a choice names one member, not another", mayUseCallServer(adult(consented = setOf(friend)), mum, at))
        assertFalse("nobody named, not chosen", mayUseCallServer(adult(consented = setOf(friend)), null, at))
        assertTrue("nobody named, the address chosen", mayUseCallServer(adult(consented = setOf("@$at")), null, at))
        assertFalse("an address chosen is that address only", mayUseCallServer(adult(consented = setOf("@$at")), null, "other.example.org"))
        assertEquals("@$at", callServerChoice(null, at))
        assertEquals(friend, callServerChoice(friend, at))
    }

    @Test fun stopUsingOverridesAConsent() {
        assertFalse(mayUseCallServer(adult(consented = setOf(friend), declined = setOf(friend)), friend, at))
        assertFalse(mayUseCallServer(adult(consented = setOf("@$at"), declined = setOf("@$at")), null, at))
        assertTrue("and names only that member", mayUseCallServer(adult(consented = setOf(mum), declined = setOf(friend)), mum, at))
    }

    @Test fun aChildsPhoneUsesOnlyAGuardiansServer() {
        assertTrue("a guardian's, without asking", mayUseCallServer(child(), mum, at))
        assertFalse("nobody else's", mayUseCallServer(child(), friend, at))
        assertFalse("even if the child had somehow consented", mayUseCallServer(child(consented = setOf(friend)), friend, at))
        assertFalse("nor one nobody can be named for", mayUseCallServer(child(consented = setOf("@$at")), null, at))
        assertFalse("and not a guardian's the child stopped using", mayUseCallServer(child(declined = setOf(mum)), mum, at))
        assertFalse("a child with no guardian uses none", mayUseCallServer(child(guardians = emptySet()), mum, at))
    }

    @Test fun aGuardianAndAnotherMemberPublishingOneOfferUnmarkedNameNobody() = runBlocking {
        val rows = ArrayList<SpryRosterRow>()
        val roomId = "3a".repeat(32)
        val offer = client.grant(client.pair(SpryPairLink.parse(node.pairingLink(), node.clock)), roomId)
        val guardians = setOf(mumPk)
        val friendPk = "cc".repeat(32)
        val sk = Entropy.bytes(32)
        val kid = RoomSpry(client, { null }, roomId, sk, "bb".repeat(32), dev.forgesworn.kithmoot.crypto.Schnorr.publicKeyHex(sk), false, { false }, { rows },
            { removed }, { }, { node.clock }, mayUse = { host, where -> mayUseCallServer(CallServerChooser("bb".repeat(32), false, guardians, emptySet(), emptySet()), host, where) })
        kid.hear(offer, mumPk)
        assertEquals("the guardian alone: named and used", listOf(SharedCallServer(mumPk, node.host, true)), kid.offered())

        // Another member publishes the same offer unmarked: nobody is named, and the child's phone does not use it.
        kid.hear(offer, friendPk)
        assertEquals(listOf(SharedCallServer(null, node.host, false)), kid.offered())
        assertFalse(kid.available())
        val before = node.requests.size
        assertTrue(kid.prepare().isEmpty())
        assertEquals("and the node is never asked", before, node.requests.size)

        // An adult's phone, nobody named: the choice is the address, and it is still asked first.
        assertFalse(mayUseCallServer(adult(), null, node.host))
        assertTrue(mayUseCallServer(adult(consented = setOf("@${node.host}")), null, node.host))
    }

    @Test fun onlyAPhoneBothRecordsCallAnAdultsIsOne() {
        assertTrue(knownAdult(identitySaysChild = false, householdSaysChild = false))
        for ((identity, household) in listOf(true to true, true to false, false to true, null to false, false to null, null to null, null to true, true to null))
            assertFalse("identity $identity, household $household", knownAdult(identity, household))
    }

    @Test fun aPhoneNotKnownToBeAnAdultsIsAChilds() {
        // The app passes adult = true only when the saved identity and the household both say so.
        val unknown = CallServerChooser(me, adult = false, guardians = emptySet(), consented = setOf(friend), declined = emptySet())
        assertFalse(mayUseCallServer(unknown, friend, at))
        assertFalse(mayUseCallServer(unknown, null, at))
    }

    @Test fun turningSharingOffIsNotDoneUntilTheNodeConfirms() = runBlocking {
        val pair = client.pair(SpryPairLink.parse(node.pairingLink(), node.clock))
        val rows = ArrayList<SpryRosterRow>()
        val published = ArrayList<dev.forgesworn.kithmoot.protocol.SpryOffer>()
        chosen = true
        val (dad, _) = room(pair, "66".repeat(32), made = false, { rows }, published)
        rows += SpryRosterRow(mumPk, "d1", dad.publicKey, false)
        dad.maintain()
        val shared = published.single()

        // The node cannot be reached: sharing is off on the phone at once, and the answer says it was not confirmed.
        node.down = true
        chosen = false
        assertFalse("a withdrawal the node never heard is not reported as done", dad.stopSharing())
        node.down = false
        assertEquals("the grant still stands at the node", shared.token, node.grants.values.single().token)
        assertTrue(dad.removalOwed())
        val renewals = node.requests.count { it == "/v1/grants" }

        // Still away: nothing new is asked for, so the grant is not renewed with the others' keys on it.
        node.down = true
        assertTrue(dad.prepare().isEmpty())
        assertEquals(SPRY_REMOVAL_OWED, dad.problem)
        node.down = false

        // The node is back: the removal owed goes first, then a fresh grant carries the phone's own calls.
        assertTrue(dad.prepare().isNotEmpty())
        assertFalse(dad.removalOwed())
        assertEquals("the shared grant was never renewed", renewals + 1, node.requests.count { it == "/v1/grants" })
        assertTrue(node.grants.values.single().token != shared.token)
        assertEquals("nothing more is published", 1, published.size)
    }

    @Test fun leavingARoomRemovesItsGrantOrKeepsTheRemovalOwed() = runBlocking {
        val pair = client.pair(SpryPairLink.parse(node.pairingLink(), node.clock))
        val rows = ArrayList<SpryRosterRow>()
        val left = SpryLeftRooms(client, MemoryLeftStore()) { node.clock }
        fun fresh(id: String) = RoomSpry(client, { pair }, id, Entropy.bytes(32), mumPk, "dd".repeat(32), true, { chosen }, { rows }, { emptySet() },
            { }, { node.clock }, mayUse = { _, _ -> false }, beforeGrant = { left.clearFor(pair, id) })

        // The node there: the grant goes.
        val here = fresh("31".repeat(32)); here.maintain()
        assertEquals(1, node.grants.size)
        left.owe("31".repeat(32), here.leave()!!)
        left.settle(pair)
        assertTrue(node.grants.isEmpty())
        assertFalse(left.owes("31".repeat(32)))

        // The node away: the removal stays owed, and settles once the node is back, with the room gone.
        val away = fresh("32".repeat(32)); away.maintain()
        node.down = true
        left.owe("32".repeat(32), away.leave()!!)
        left.settle(pair)
        node.down = false
        assertTrue(left.owes("32".repeat(32)))
        assertEquals(1, node.grants.size)
        left.settle(pair)
        assertTrue(node.grants.isEmpty())
        assertFalse(left.owes("32".repeat(32)))
    }

    @Test fun aRoomLeftAsksTheNodeForNothingMore() = runBlocking {
        val pair = client.pair(SpryPairLink.parse(node.pairingLink(), node.clock))
        val rows = ArrayList<SpryRosterRow>()
        chosen = true
        val (dad, _) = room(pair, "34".repeat(32), made = false, { rows }, ArrayList())
        rows += SpryRosterRow(mumPk, "d1", dad.publicKey, false)
        dad.maintain()
        val owed = dad.leave()!!
        assertEquals(pair.id + ":" + node.grants.values.single().token, owed)
        // A maintain or a call queued behind the leave asks for no grant and no login.
        val before = node.requests.size
        dad.maintain()
        assertTrue(dad.prepare().isEmpty())
        assertEquals(before, node.requests.size)
        chosen = false
    }

    @Test fun aRoomStillOwingARemovalGetsNoNewGrantUntilItIsSettled() = runBlocking {
        val pair = client.pair(SpryPairLink.parse(node.pairingLink(), node.clock))
        val rows = ArrayList<SpryRosterRow>()
        val roomId = "35".repeat(32)
        val left = SpryLeftRooms(client, MemoryLeftStore()) { node.clock }
        fun fresh() = RoomSpry(client, { pair }, roomId, Entropy.bytes(32), mumPk, "dd".repeat(32), true, { chosen }, { rows }, { emptySet() },
            { }, { node.clock }, mayUse = { _, _ -> false }, beforeGrant = { left.clearFor(pair, roomId) })
        val first = fresh(); first.maintain()
        val old = node.grants.values.single().token

        // Left while the node is away: owed.
        node.down = true
        left.owe(roomId, first.leave()!!)
        left.settle(pair)
        node.down = false

        // Back in the room while the node is still away: no grant is asked for, so the old one is not renewed in place.
        val again = fresh()
        node.down = true
        val grantsAsked = node.requests.count { it == "/v1/grants" }
        again.maintain()
        assertEquals(grantsAsked, node.requests.count { it == "/v1/grants" })
        assertEquals(SPRY_REMOVAL_OWED, again.problem)
        node.down = false

        // The node back: the old grant is removed first, then a new one is made, and no later settlement touches it.
        again.maintain()
        assertFalse(left.owes(roomId))
        val now = node.grants.values.single().token
        assertTrue(now != old)
        left.settle(pair)
        assertEquals(now, node.grants.values.single().token)
    }

    @Test fun aStopCancelledMidRequestStillOwesTheRemoval() = runBlocking {
        val pair = client.pair(SpryPairLink.parse(node.pairingLink(), node.clock))
        val rows = ArrayList<SpryRosterRow>()
        val kept = MemoryRemovalOwed()
        val held = MemoryGrantHeld()
        var stall = false
        val slow = SpryClient(object : SpryHttp {
            override suspend fun post(url: String, body: ByteArray, authorization: String): Pair<Int, String> {
                if (stall) kotlinx.coroutines.delay(5_000)
                return node.post(url, body, authorization)
            }
        }) { node.clock }
        chosen = true
        fun fresh() = RoomSpry(slow, { pair }, "36".repeat(32), Entropy.bytes(32), mumPk, "dd".repeat(32), false, { chosen }, { rows }, { emptySet() },
            { }, { node.clock }, mayUse = { _, _ -> false }, owed = kept, held = held)
        val dad = fresh(); dad.maintain()
        val token = node.grants.values.single().token
        chosen = false
        stall = true
        // The screen that asked is closed while the node is being asked.
        assertEquals(null, kotlinx.coroutines.withTimeoutOrNull(50) { dad.stopSharing() })
        stall = false
        assertEquals("owed with its token, before the node was asked", pair.id + ":" + token, kept.get())
        // So the next grant waits for the removal, and the shared one is never renewed.
        val after = fresh()
        assertTrue(after.prepare().isNotEmpty())
        assertEquals(null, kept.get())
        assertTrue(node.grants.values.single().token != token)
    }

    @Test fun aSharedServerThatStopsWorkingGivesWayToAnother() = runBlocking {
        val other = FakeSpry("other.example.org", node.clock)
        val elsewhere = SpryClient(other) { node.clock }
        val dadPk = "cc".repeat(32)
        val roomId = "37".repeat(32)
        val rows = ArrayList<SpryRosterRow>()
        // The child's phone reaches either node.
        val both = SpryClient(object : SpryHttp {
            override suspend fun post(url: String, body: ByteArray, authorization: String) =
                (if (url.startsWith(other.endpoint)) other else node).post(url, body, authorization)
        }) { node.clock }
        val sk = Entropy.bytes(32)
        val kid = RoomSpry(both, { null }, roomId, sk, "bb".repeat(32), dev.forgesworn.kithmoot.crypto.Schnorr.publicKeyHex(sk), false, { false }, { rows },
            { removed }, { }, { node.clock }, mayUse = { host, _ -> host != null && host in agreed })
        val mumPair = client.pair(SpryPairLink.parse(node.pairingLink(), node.clock))
        val mums = client.grant(mumPair, roomId)
        val dads = elsewhere.grant(elsewhere.pair(SpryPairLink.parse(other.pairingLink(), node.clock)), roomId)
        agreed += mumPk; agreed += dadPk
        kid.hear(dads, dadPk)
        kid.hear(mums, mumPk)
        assertTrue("the newest is used first", kid.prepare().all { it.urls.contains(node.host) })

        // Mum's server goes offline. The next login moves to Dad's, in the same call.
        node.down = true
        node.clock += 400; other.clock = node.clock
        val moved = kid.renew()
        assertNotNull("moved to dad's: ${kid.problem}", moved)
        assertTrue(moved!!.all { it.urls.contains(other.host) })
        assertTrue(kid.prepare().all { it.urls.contains(other.host) })

        // Mum's server recovers as Dad's goes down. Earlier failures must not exclude it.
        node.down = false
        other.down = true
        node.clock += 400; other.clock = node.clock
        val back = kid.renew()
        assertTrue(back != null && back.isNotEmpty() && back.all { it.urls.contains(node.host) })

        // A permanent withdrawal also moves to the other server.
        other.down = false
        client.removeGrant(mumPair, mums)
        node.clock += 400; other.clock = node.clock
        assertTrue(kid.renew()?.any { it.urls.contains(other.host) } == true)
        kid.leave()
        val before = node.requests.size + other.requests.size
        node.clock += 220; other.clock = node.clock
        assertFalse(kid.available())
        assertEquals(null, kid.renew())
        assertEquals(before, node.requests.size + other.requests.size)
    }

    @Test fun aFailedLeaveWriteOrClearHoldsBackNewGrants() = runBlocking {
        val pair = client.pair(SpryPairLink.parse(node.pairingLink(), node.clock))
        val roomId = "42".repeat(32)
        client.grant(pair, roomId)
        var writable = false
        var removable = false
        val storage = object : SpryLeftStore {
            val memory = MemoryLeftStore()
            override fun all() = memory.all()
            override suspend fun set(roomId: String, value: String?): Boolean {
                if (!writable) return false
                memory.set(roomId, value)
                return value != null || removable
            }
        }
        val left = SpryLeftRooms(client, storage) { node.clock }
        val before = node.requests.size
        assertFalse(left.owe(roomId, pair.id + ":"))
        assertFalse(left.clearFor(pair, roomId))
        assertEquals(before, node.requests.size)
        writable = true
        assertFalse(left.clearFor(pair, roomId))
        assertTrue(node.grants.isEmpty())
        val lookups = node.requests.count { it == "/v1/grants" }
        removable = true
        assertTrue(left.clearFor(pair, roomId))
        assertEquals(lookups, node.requests.count { it == "/v1/grants" })
    }

    @Test fun stopDoesNotContactNodeUntilTheRecordIsDurable() = runBlocking {
        val pair = client.pair(SpryPairLink.parse(node.pairingLink(), node.clock))
        var writable = false
        val storage = object : SpryRemovalOwed {
            var value: String? = null
            override fun get() = value
            override suspend fun set(value: String?): Boolean {
                if (writable) this.value = value
                return writable
            }
        }
        val r = RoomSpry(client, { pair }, "41".repeat(32), Entropy.bytes(32), mumPk, "dd".repeat(32), false,
            { chosen }, { emptyList() }, { emptySet() }, {}, { node.clock }, mayUse = { _, _ -> false }, owed = storage)
        chosen = true
        r.maintain()
        chosen = false
        val before = node.requests.size
        assertFalse(r.stopSharing())
        r.maintain()
        assertTrue(r.removalOwed())
        assertEquals(before, node.requests.size)
        writable = true
        assertTrue(r.stopSharing())
        assertTrue(node.grants.isEmpty())
        assertFalse(r.removalOwed())
    }

    @Test fun aPhoneThatNeverHeldAGrantHereAsksNothingWhenItStopsOrLeaves() = runBlocking {
        val pair = client.pair(SpryPairLink.parse(node.pairingLink(), node.clock))
        val rows = ArrayList<SpryRosterRow>()
        // A child's phone with a pairing from before the rule.
        val sk = Entropy.bytes(32)
        val kid = RoomSpry(client, { pair }, "38".repeat(32), sk, "bb".repeat(32), dev.forgesworn.kithmoot.crypto.Schnorr.publicKeyHex(sk), false, { chosen }, { rows },
            { removed }, { }, { node.clock }, mayUse = { _, _ -> false }, ownForCalls = { false })
        // An adult's phone that never made a grant in this room.
        val (dad, _) = room(pair, "39".repeat(32), made = false, { rows }, ArrayList())
        val before = node.requests.size
        assertTrue(kid.stopSharing())
        assertTrue(dad.stopSharing())
        assertEquals(null, kid.leave())
        assertEquals(null, dad.leave())
        assertEquals("the node was asked nothing, so no grant was made only to be removed", before, node.requests.size)
        assertTrue(node.grants.isEmpty())
    }

    @Test fun aRoomLeftWithItsTokenUnknownIsStillSettled() = runBlocking {
        val pair = client.pair(SpryPairLink.parse(node.pairingLink(), node.clock))
        val grant = client.grant(pair, "33".repeat(32))
        node.down = true
        val (stillOwed, _) = settleRoomRemoval(client, pair, "33".repeat(32), pair.id + ":", node.clock)
        assertEquals("unanswered: still owed, token still unknown", pair.id + ":", stillOwed)
        node.down = false
        assertEquals(null to grant.token, settleRoomRemoval(client, pair, "33".repeat(32), pair.id + ":", node.clock))
        assertTrue(node.grants.isEmpty())
        assertEquals("one owed under another pairing went with it", null to null, settleRoomRemoval(client, pair, "33".repeat(32), "other:abc", node.clock))
    }

    @Test fun aRemovalOwedOutlivesARestart() = runBlocking {
        val pair = client.pair(SpryPairLink.parse(node.pairingLink(), node.clock))
        val rows = ArrayList<SpryRosterRow>()
        val kept = MemoryRemovalOwed()
        val held = MemoryGrantHeld()
        fun fresh() = RoomSpry(client, { pair }, "aa".repeat(32), Entropy.bytes(32), mumPk, "dd".repeat(32), false, { chosen }, { rows }, { emptySet() },
            { }, { node.clock }, mayUse = { _, _ -> false }, owed = kept, held = held)
        chosen = true; fresh().maintain(); chosen = false
        val token = node.grants.values.single().token
        node.down = true
        assertFalse(fresh().stopSharing())
        node.down = false
        // Restarted: the new RoomSpry settles what is owed before it asks for a grant.
        val after = fresh()
        assertTrue(after.removalOwed())
        assertTrue(after.prepare().isNotEmpty())
        assertFalse(after.removalOwed())
        assertTrue(node.grants.values.single().token != token)
    }

    @Test fun stoppingSharingWithNoGrantInHandStillRemovesTheOneTheNodeHolds() = runBlocking {
        val pair = client.pair(SpryPairLink.parse(node.pairingLink(), node.clock))
        val rows = ArrayList<SpryRosterRow>()
        val published = ArrayList<dev.forgesworn.kithmoot.protocol.SpryOffer>()
        chosen = true
        val before = room(pair, "99".repeat(32), made = false, { rows }, published).first
        rows += SpryRosterRow(mumPk, "d1", before.publicKey, false)
        before.maintain()
        assertEquals(1, node.grants.size)

        // The app restarts: a fresh RoomSpry for the same room holds nothing in memory.
        chosen = false
        val after = room(pair, "99".repeat(32), made = false, { rows }, ArrayList()).first
        assertTrue(after.stopSharing())
        assertTrue("the grant the node held is gone", node.grants.isEmpty())

        // And with the node away, the answer is not confirmed, not a quiet true.
        chosen = true; room(pair, "99".repeat(32), made = false, { rows }, ArrayList()).first.maintain(); chosen = false
        assertEquals(1, node.grants.size)
        val again = room(pair, "99".repeat(32), made = false, { rows }, ArrayList()).first
        node.down = true
        assertFalse(again.stopSharing())
        node.down = false
        assertEquals(1, node.grants.size)
    }

    @Test fun aPairingTheNodeDroppedIsSaidAndUnpairingWaitsForTheNode() = runBlocking {
        val pair = client.pair(SpryPairLink.parse(node.pairingLink(), node.clock))
        val rows = ArrayList<SpryRosterRow>()
        val (mum, _) = room(pair, "77".repeat(32), made = true, { rows }, ArrayList())
        rows += SpryRosterRow(mumPk, "d1", mum.publicKey, false)

        node.down = true
        try { client.unpair(pair); fail("the key is kept while the node has not confirmed") } catch (_: SpryException) {}
        node.down = false
        assertEquals(1, node.pairingCount())

        node.dropPairings()
        assertTrue(mum.prepare().isEmpty())
        assertEquals(SPRY_DROPPED, mum.problem)
        assertEquals(1, dropped)
        client.unpair(pair) // nothing left to remove there: done
    }

    @Test fun theNodesSixteenPairingsAreItsLimit() = runBlocking {
        repeat(16) { client.pair(SpryPairLink.parse(node.pairingLink(), node.clock)) }
        try { client.pair(SpryPairLink.parse(node.pairingLink(), node.clock)); fail() } catch (e: SpryException) { assertEquals(401, e.status) }
    }

    @Test fun aSealedGrantRefusesAKeyNobodyRegistered() = runBlocking {
        val pair = client.pair(SpryPairLink.parse(node.pairingLink(), node.clock))
        val rows = ArrayList<SpryRosterRow>()
        val published = ArrayList<dev.forgesworn.kithmoot.protocol.SpryOffer>()
        val (mum, _) = room(pair, "22".repeat(32), made = true, { rows }, published)
        rows += SpryRosterRow("aa".repeat(32), "d1", mum.publicKey, false)
        mum.prepare()
        val (stranger, _) = room(null, "22".repeat(32), made = false, { rows }, ArrayList(), who = "cc".repeat(32))
        stranger.hear(published.single(), mumPk)
        agreed += mumPk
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
