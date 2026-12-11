package app.kinclude.net

import app.kinclude.core.LocalSigner
import app.kinclude.core.RoomRoster
import app.kinclude.core.SignalBody
import app.kinclude.core.createRoomCredential
import app.kinclude.core.decodeSignal
import app.kinclude.core.encodeSignal
import app.kinclude.core.ringFromBells
import dev.forgesworn.kithmoot.crypto.Entropy
import dev.forgesworn.kithmoot.crypto.Schnorr
import dev.forgesworn.kithmoot.crypto.toHex
import dev.forgesworn.kithmoot.protocol.CallBellState
import dev.forgesworn.kithmoot.protocol.CallMembership
import dev.forgesworn.kithmoot.protocol.EncodeCallBellOptions
import dev.forgesworn.kithmoot.protocol.KIND_ROSTER
import dev.forgesworn.kithmoot.protocol.NostrEvent
import dev.forgesworn.kithmoot.protocol.RoomEpoch
import dev.forgesworn.kithmoot.protocol.SpryKey
import dev.forgesworn.kithmoot.protocol.SpryOffer
import dev.forgesworn.kithmoot.protocol.TrackRef
import dev.forgesworn.kithmoot.protocol.decodeCallBellEvent
import dev.forgesworn.kithmoot.protocol.decodeRosterEvent
import dev.forgesworn.kithmoot.protocol.deriveEpoch
import dev.forgesworn.kithmoot.protocol.deriveRoom
import dev.forgesworn.kithmoot.protocol.encodeCallBellEvent
import dev.forgesworn.kithmoot.protocol.encodeSpryDescriptor
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Kinclude's call wire against KithMoot's own code (test/kithmoot-call-wire.mjs,
 * which loads a built KithMoot checkout named by `KITHMOOT_DIR`): KithMoot
 * reads Kinclude's roster entry on a call, its bell, its signal and its call
 * server offer; Kinclude reads KithMoot's. In epoch 1, so the room's stable id
 * and its epoch id differ. Skipped when there is no checkout.
 */
class KithMootCallWireTest {
    private val root = File(System.getProperty("kinclude.root") ?: "../..")
    private val kithmoot = System.getenv("KITHMOOT_DIR")?.let(::File)

    private class Capture : app.kinclude.core.RelayTransport {
        val sent = CopyOnWriteArrayList<NostrEvent>()
        override suspend fun publish(event: NostrEvent) { sent += event }
        override fun subscribe(filters: List<app.kinclude.core.Filter>, onEvent: (NostrEvent) -> Unit, onEose: (() -> Unit)?): () -> Unit = {}
    }

    @Test fun eachAppReadsTheOthersCallEvents() = runBlocking {
        assumeTrue("set KITHMOOT_DIR to a built KithMoot checkout", kithmoot != null && File(kithmoot, "dist/src/index.js").isFile)
        val now = System.currentTimeMillis() / 1000
        val secret = Entropy.bytes(32)
        val room = deriveRoom(secret)
        val epoch = deriveEpoch(RoomEpoch(1, Entropy.bytes(32)))
        val mumSk = Entropy.bytes(32); val mum = LocalSigner(mumSk)
        val deviceSk = Entropy.bytes(32); val device = Schnorr.publicKeyHex(deviceSk)
        val credential = createRoomCredential(mum, device, room.roomId, now + 86_400, now)
        val call = CallMembership("ab".repeat(16), now - 3)

        // Kinclude's own roster, on a call with a microphone.
        val relay = Capture()
        val roster = RoomRoster(relay, mum.pubkey, device, deviceSk, { credential }, "Mum", room.roomId, { epoch }, { now })
        roster.set(call, listOf(TrackRef("kinclude-mic", "mic")))
        val entry = relay.sent.last { it.kind == KIND_ROSTER }
        roster.close()
        val bell = encodeCallBellEvent(EncodeCallBellOptions(room.roomId, epoch.key, deviceSk, CallBellState.START, call, now, credential = credential))
        val kmDeviceSk = Entropy.bytes(32); val kmDevice = Schnorr.publicKeyHex(kmDeviceSk)
        val signal = encodeSignal(deviceSk, kmDevice, SignalBody("offer", room.roomId, "v=0\r\no=- 7 2 IN IP4 127.0.0.1\r\n"), now)
        val offer = SpryOffer("https://node.example.org", "A".repeat(43), now + 86_400)
        val descriptor = encodeSpryDescriptor(offer, epoch, mum.pubkey, credential, deviceSk, now)

        val kmParticipantSk = Entropy.bytes(32)
        val request = buildJsonObject {
            put("roomId", room.roomId); put("roomKey", room.roomKey.toHex()); put("epochId", epoch.id); put("epochKey", epoch.key.toHex()); put("now", now)
            put("kinclude", buildJsonObject {
                put("roster", Json.parseToJsonElement(entry.toCompactJson())); put("bell", Json.parseToJsonElement(bell.toCompactJson()))
                put("signal", Json.parseToJsonElement(signal.toCompactJson())); put("descriptor", Json.parseToJsonElement(descriptor.toCompactJson()))
                put("device", device)
            })
            put("kithmoot", buildJsonObject {
                put("deviceSk", kmDeviceSk.toHex()); put("participantSk", kmParticipantSk.toHex()); put("callId", call.id)
                put("spryKey", SpryKey.publicKeyHex(kmDeviceSk))
            })
        }
        val file = File.createTempFile("call-wire", ".json").apply { writeText(request.toString()); deleteOnExit() }
        val p = ProcessBuilder("node", File(root, "test/kithmoot-call-wire.mjs").absolutePath, kithmoot!!.absolutePath, file.absolutePath)
            .redirectErrorStream(false).start()
        val text = p.inputStream.bufferedReader().readText()
        val err = p.errorStream.bufferedReader().readText()
        assertEquals("node: $err", 0, p.waitFor())
        val out = Json.parseToJsonElement(text).jsonObject
        fun JsonObject.s(k: String) = (this[k] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull

        // KithMoot reads Kinclude.
        val r = out["roster"] as? JsonObject
        assertNotNull("KithMoot read Kinclude's roster entry", r)
        assertEquals(mum.pubkey, r!!.s("participant"))
        assertEquals(call.id, r["call"]!!.jsonObject.s("id"))
        assertEquals(SpryKey.publicKeyHex(deviceSk), r.s("spryKey"))
        assertEquals("kinclude-mic", r["tracks"]!!.jsonArray.single().jsonObject.s("trackId"))
        val b = out["bell"] as? JsonObject
        assertNotNull("KithMoot read Kinclude's bell", b)
        assertEquals("start", b!!.s("state")); assertEquals(mum.pubkey, b.s("participant"))
        val s = out["signal"] as? JsonObject
        assertNotNull("KithMoot opened Kinclude's offer", s)
        assertEquals(device, s!!.s("from")); assertEquals("offer", s.s("type"))
        val d = out["descriptor"] as? JsonObject
        assertNotNull("KithMoot read Kinclude's call server offer", d)
        assertEquals(offer.token, d!!["spry"]!!.jsonObject.s("token"))

        // Kinclude reads KithMoot.
        val km = out["kithmoot"]!!.jsonObject
        val kmRoster = decodeRosterEvent(NostrEvent.fromJson(km["roster"]!!), epoch.id, epoch.key, now, credentialRoomId = room.roomId)
        assertNotNull("Kinclude read KithMoot's roster entry", kmRoster)
        assertEquals(call.id, kmRoster!!.call?.id)
        assertEquals(SpryKey.publicKeyHex(kmDeviceSk), kmRoster.spryKey)
        val kmBell = decodeCallBellEvent(NostrEvent.fromJson(km["bell"]!!), room.roomId, epoch.key, now)
        assertNotNull("Kinclude read KithMoot's bell", kmBell)
        assertEquals(km.s("participant"), ringFromBells(listOf(kmBell!!), mum.pubkey, now) { null }?.from)
        val kmSignal = decodeSignal(NostrEvent.fromJson(km["signal"]!!), deviceSk, setOf(room.roomId, epoch.id), System.currentTimeMillis() / 1000)
        assertNotNull("Kinclude opened KithMoot's offer", kmSignal)
        assertEquals(kmDevice, kmSignal!!.from)
        assertEquals("offer", kmSignal.body.type)
        @Suppress("UNUSED_VARIABLE") val unused = listOf(JsonNull, delay(0))
    }
}
