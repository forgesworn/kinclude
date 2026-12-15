package app.kinclude.core

import dev.forgesworn.kithmoot.crypto.Entropy
import dev.forgesworn.kithmoot.crypto.Nip44
import dev.forgesworn.kithmoot.crypto.Schnorr
import dev.forgesworn.kithmoot.crypto.hexToBytes
import dev.forgesworn.kithmoot.protocol.Events
import dev.forgesworn.kithmoot.protocol.NostrEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.int
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A bunker on a relay: its own key ([bunkerSk]) answers requests for the
 * person's key ([userSk]), as My Signet on another phone or a Heartwood
 * would. [mode] makes it misbehave in the ways a test needs.
 */
private class FakeBunker(private val relay: MemoryRelay, val secret: String? = "s3cret") {
    val bunkerSk = Entropy.bytes(32)
    val userSk = Entropy.bytes(32)
    val bunker = Schnorr.publicKeyHex(bunkerSk)
    val user = Schnorr.publicKeyHex(userSk)
    var mode = "ok" // ok | refuse | authFirst | wrongKey | silent
    val approval = CompletableDeferred<Unit>()
    val methods = mutableListOf<String>()
    val nullParams = mutableListOf<String>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val transport = relay.connect()

    init {
        transport.subscribe(listOf(Filter.of(NIP46_KIND, p = bunker)), { e ->
            scope.launch { try { answer(e) } catch (t: Throwable) { System.err.println("FakeBunker failed on ${e.id.take(8)}: $t") } }
        })
    }

    private suspend fun reply(to: String, body: JsonObject) {
        val content = Nip44.encrypt(body.toString(), Nip44.conversationKey(bunkerSk, to.hexToBytes()))
        transport.publish(Events.sign(bunkerSk, NIP46_KIND, System.currentTimeMillis() / 1000, listOf(listOf("p", to)), content))
    }

    private suspend fun answer(e: NostrEvent) {
        val req = Json.parseToJsonElement(Nip44.decrypt(e.content, Nip44.conversationKey(bunkerSk, e.pubkey.hexToBytes()))).jsonObject
        val id = req["id"]!!.jsonPrimitive.content
        val method = req["method"]!!.jsonPrimitive.content
        if (req["params"] !is kotlinx.serialization.json.JsonArray) nullParams += method
        val params = req["params"]!!.jsonArray.map { it.jsonPrimitive.content }
        methods += method
        if (mode == "silent") return
        if (mode == "refuse" && method != "connect" && method != "get_public_key") { reply(e.pubkey, buildJsonObject { put("id", id); put("result", ""); put("error", "not allowed") }); return }
        if (mode == "authFirst" && method == "sign_event") {
            reply(e.pubkey, buildJsonObject { put("id", id); put("result", "auth_url"); put("error", "https://signer.example/approve") })
            // The real signer waits for approval. Two immediate replies can arrive in either order.
            approval.await()
        }
        val result = when (method) {
            "connect" -> if (secret == null || params.getOrNull(1) == secret) "ack" else null
            "get_public_key" -> user
            "sign_event" -> {
                val u = Json.parseToJsonElement(params[0]).jsonObject
                val key = if (mode == "wrongKey") Entropy.bytes(32) else userSk
                Events.sign(key, u["kind"]!!.jsonPrimitive.int, u["created_at"]!!.jsonPrimitive.long,
                    u["tags"]!!.jsonArray.map { t -> t.jsonArray.map { it.jsonPrimitive.content } }, u["content"]!!.jsonPrimitive.content).toJson().toString()
            }
            "nip44_encrypt" -> Nip44.encrypt(params[1], Nip44.conversationKey(userSk, params[0].hexToBytes()))
            "nip44_decrypt" -> Nip44.decrypt(params[1], Nip44.conversationKey(userSk, params[0].hexToBytes()))
            else -> null
        }
        reply(e.pubkey, buildJsonObject { put("id", id); if (result != null) put("result", result) else { put("result", ""); put("error", "bad secret") } })
    }

    /** Answers a nostrconnect code, as a signer does when it scans one. */
    suspend fun scan(code: String) {
        val uri = java.net.URI(code)
        val client = uri.host
        val secret = Regex("secret=([^&]+)").find(uri.rawQuery)!!.groupValues[1]
        reply(client, buildJsonObject { put("id", "x1"); put("result", secret) })
    }
}

class Nip46Test {
    private fun link(b: FakeBunker, secret: String? = b.secret) = "bunker://${b.bunker}?relay=wss%3A%2F%2Frelay.example&relay=wss://two.example" + (secret?.let { "&secret=$it" } ?: "")

    @Test fun aBunkerLinkReads() {
        val b = BunkerLink.parse("bunker://" + "ab".repeat(32) + "?relay=wss%3A%2F%2Frelay.example&relay=wss://two.example&secret=xyz")!!
        assertEquals("ab".repeat(32), b.signer)
        assertEquals(listOf("wss://relay.example", "wss://two.example"), b.relays)
        assertEquals("xyz", b.secret)
        assertNull(BunkerLink.parse("bunker://" + "ab".repeat(32)))  // no relay to reach it on
        assertNull(BunkerLink.parse("bunker://npub1xyz?relay=wss://r"))
        assertNull(BunkerLink.parse("nostrconnect://" + "ab".repeat(32) + "?relay=wss://r"))
    }

    @Test fun signsAndSealsThroughABunkerAndNeverSendsNullParams() = runBlocking<Unit> {
        val relay = newRelay()
        val b = FakeBunker(relay)
        val signer = Nip46Signer.connect(BunkerLink.parse(link(b))!!, Nip46Session(Entropy.bytes(32), relay.connect()))
        assertEquals(b.user, signer.pubkey)
        assertEquals(b.bunker, signer.signer)

        val e = signer.signEvent(30078, 1_800_000_000, listOf(listOf("d", "x")), "hello")
        assertTrue(Events.verify(e)); assertEquals(b.user, e.pubkey)

        val peerSk = Entropy.bytes(32); val peer = Schnorr.publicKeyHex(peerSk)
        val sealed = signer.nip44Encrypt(peer, "for you")
        assertEquals("for you", Nip44.decrypt(sealed, Nip44.conversationKey(peerSk, b.user.hexToBytes())))
        assertEquals("back", signer.nip44Decrypt(peer, Nip44.encrypt("back", Nip44.conversationKey(peerSk, b.user.hexToBytes()))))
        assertEquals(listOf("connect", "get_public_key", "sign_event", "nip44_encrypt", "nip44_decrypt"), b.methods)
        assertEquals(emptyList<String>(), b.nullParams)
        signer.close()
    }

    @Test fun aWrongSecretOrARefusalIsAnError() = runBlocking<Unit> {
        val relay = newRelay()
        val b = FakeBunker(relay)
        assertThrows(Nip46Exception::class.java) { runBlocking { Nip46Signer.connect(BunkerLink.parse(link(b, "wrong"))!!, Nip46Session(Entropy.bytes(32), relay.connect())) } }
        val signer = Nip46Signer.connect(BunkerLink.parse(link(b))!!, Nip46Session(Entropy.bytes(32), relay.connect()))
        b.mode = "refuse"
        val err = assertThrows(Nip46Exception::class.java) { runBlocking { signer.signEvent(1, 1, emptyList(), "") } }
        assertTrue(err.message!!.contains("not allowed"))
    }

    @Test fun aSignatureFromAnotherKeyIsRefused() = runBlocking<Unit> {
        val relay = newRelay()
        val b = FakeBunker(relay)
        val signer = Nip46Signer.connect(BunkerLink.parse(link(b))!!, Nip46Session(Entropy.bytes(32), relay.connect()))
        b.mode = "wrongKey"
        assertThrows(Nip46Exception::class.java) { runBlocking { signer.signEvent(1, 1, emptyList(), "") } }
    }

    @Test fun anApprovalPageIsHandedOnAndTheRequestWaitsForTheRealAnswer() = runBlocking<Unit> {
        val relay = newRelay()
        val b = FakeBunker(relay)
        val pages = mutableListOf<String>()
        val shown = CompletableDeferred<Unit>()
        val session = Nip46Session(Entropy.bytes(32), relay.connect(), onAuthUrl = { pages += it; shown.complete(Unit) })
        val signer = Nip46Signer.connect(BunkerLink.parse(link(b))!!, session)
        b.mode = "authFirst"
        try {
            withTimeout(10_000) {
                val pending = async { signer.signEvent(1, 1, emptyList(), "") }
                shown.await()
                assertEquals(listOf("https://signer.example/approve"), pages)
                assertTrue("still waiting for approval", pending.isActive)
                b.approval.complete(Unit)
                assertTrue(Events.verify(pending.await()))
            }
        } finally {
            b.approval.cancel()
            signer.close()
        }
    }

    @Test fun aChildsSignerIsNeverAskedToSeal() = runBlocking<Unit> {
        val relay = newRelay()
        val b = FakeBunker(relay)
        val child = DependantSigner(Nip46Signer.connect(BunkerLink.parse(link(b))!!, Nip46Session(Entropy.bytes(32), relay.connect())))
        assertEquals(b.user, child.pubkey)
        assertTrue(Events.verify(child.signEvent(1, 1, emptyList(), "")))
        assertThrows(SealRefused::class.java) { runBlocking { child.nip44Encrypt(b.user, "x") } }
        assertThrows(SealRefused::class.java) { runBlocking { child.nip44Decrypt(b.user, "x") } }
        assertEquals(listOf("connect", "get_public_key", "sign_event"), b.methods)
    }

    @Test fun aKeyKeptForAChildStillRefusesToSeal() = runBlocking<Unit> {
        val kept = LocalSigner(Entropy.bytes(32), dependant = true)
        assertThrows(SealRefused::class.java) { runBlocking { kept.nip44Encrypt(kept.pubkey, "x") } }
    }

    @Test fun aSignerThatNeverAnswersTimesOut() = runBlocking<Unit> {
        val relay = newRelay()
        val b = FakeBunker(relay)
        b.mode = "silent"
        assertThrows(Nip46Exception::class.java) { runBlocking { Nip46Signer.connect(BunkerLink.parse(link(b))!!, Nip46Session(Entropy.bytes(32), relay.connect()), timeoutMs = 300) } }
    }

    @Test fun aSignerScansANostrConnectCode() = runBlocking<Unit> {
        val relay = newRelay()
        val b = FakeBunker(relay, secret = null)
        val code = NostrConnect.create(listOf("wss://relay.example"))
        val uri = code.uri()
        assertTrue(uri.startsWith("nostrconnect://${code.clientPubkey}?relay=wss%3A%2F%2Frelay.example&secret="))
        assertTrue(uri.contains("perms=sign_event%3A20460"))
        val session = Nip46Session(code.clientSecretKey, relay.connect())
        val waiting = async { Nip46Signer.accept(code, session, timeoutMs = 5_000) }
        kotlinx.coroutines.delay(100)
        b.scan(uri)
        val signer = waiting.await()
        assertEquals(b.bunker, signer.signer)
        assertEquals(b.user, signer.pubkey)
        assertTrue(Events.verify(signer.signEvent(1, 1, emptyList(), "")))
    }

    @Test fun aNostrConnectAnswerWithTheWrongSecretIsIgnored() = runBlocking<Unit> {
        val relay = newRelay()
        val b = FakeBunker(relay, secret = null)
        val code = NostrConnect.create(listOf("wss://relay.example"))
        val session = Nip46Session(code.clientSecretKey, relay.connect())
        val waiting = async { runCatching { Nip46Signer.accept(code, session, timeoutMs = 500) } }
        kotlinx.coroutines.delay(100)
        b.scan(code.uri().replace(Regex("secret=[^&]+"), "secret=forged"))
        assertTrue(waiting.await().exceptionOrNull() is Nip46Exception)
    }
}
