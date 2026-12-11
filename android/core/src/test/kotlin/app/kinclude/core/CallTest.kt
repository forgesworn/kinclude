package app.kinclude.core

import dev.forgesworn.kithmoot.crypto.hexToBytes
import dev.forgesworn.kithmoot.crypto.toHex
import dev.forgesworn.kithmoot.protocol.RoomEpoch
import dev.forgesworn.kithmoot.protocol.deriveEpoch
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** `test/call.test.ts`, in Kotlin, over a stand-in for WebRTC. */
class CallTest {
    private val registry = ConcurrentHashMap<String, FakePc>()
    private val ids = AtomicInteger()

    private inner class FakeLocal(val owner: String) : LocalMedia {
        override fun setMuted(muted: Boolean) {}
        override fun setCameraOff(off: Boolean) {}
        override fun stop() {}
    }

    private inner class FakePc(val local: FakeLocal, var servers: List<IceServer>) : PeerConnectionPort {
        val id = "pc${ids.incrementAndGet()}"
        var other: FakePc? = null
        override var signaling = "stable"
        var restarts = 0
        override fun setIceServers(servers: List<IceServer>) { this.servers = servers }
        override fun restartIce() { restarts++ }
        var rollbacks = 0
        override suspend fun rollback() { signaling = "stable"; rollbacks++ }
        override var hasRemote = false
        override var state = "new"
        override var onIceCandidate: ((String) -> Unit)? = null
        override var onRemoteMedia: ((Any) -> Unit)? = null
        override var onStateChange: (() -> Unit)? = null
        init { registry[id] = this }
        // Like real ones, each description differs (an ICE restart brings new credentials).
        private var made = 0
        override suspend fun createOffer() = "offer:$id:${made++}"
        override suspend fun createAnswer() = "answer:$id:${made++}"
        override suspend fun setLocal(type: String, sdp: String) {
            signaling = if (type == "offer") "have-local-offer" else "stable"
            onIceCandidate?.invoke("{\"candidate\":\"cand:$id\"}")
        }
        override suspend fun setRemote(type: String, sdp: String) {
            check(type != "answer" || signaling == "have-local-offer") { "an answer with no offer out" }
            check(type != "offer" || signaling == "stable") { "an offer while one of ours is out" }
            signaling = if (type == "offer") "have-remote-offer" else "stable"
            hasRemote = true
            other = registry.getValue(sdp.split(':')[1])
            if (type == "answer") { link(); other!!.link() }
        }
        override suspend fun addIceCandidate(json: String) {}
        fun link() {
            if (state == "connected") return
            state = "connected"
            onRemoteMedia?.invoke(other!!.local.owner)
            onStateChange?.invoke()
        }
        override fun close() { state = "closed" }
    }

    private inner class FakeEnv(val owner: String) : CallEnvironment {
        val asked = ArrayList<Boolean>()
        override suspend fun startLocal(video: Boolean): LocalMedia { asked += video; return FakeLocal(owner) }
        val pcs = ArrayList<FakePc>()
        override fun createPeerConnection(iceServers: List<IceServer>, local: LocalMedia): PeerConnectionPort =
            FakePc(local as FakeLocal, iceServers).also { pcs += it }
    }

    private suspend fun settle(h: TestHousehold) { repeat(3) { quiet(h.relay, h.rooms); delay(30) } }
    private suspend fun connectedTo(call: RoomCall) = call.peers().filter { it.connection == "connected" }.map { it.media as String }.sorted()

    @Test fun twoPeopleCallAndTheJoinGoesFirst() = runBlocking {
        val h = household(Tier.FIRST_MESSAGES)
        val samCall = RoomCall(h.samRoom, FakeEnv("Sam"))
        val dadCall = RoomCall(h.dadRoom, FakeEnv("Dad"))
        val before = h.relay.log.size
        samCall.join(withVideo = true)
        settle(h)
        val first = h.relay.log.drop(before).first { it.pubkey == h.samRoom.device || it.kind == SIGNAL_WRAP_KIND || it.kind == PRESENCE_KIND }
        assertEquals("the durable join record goes out first", KIND_CHAT, first.kind)
        assertEquals(listOf(h.sam.pk), h.dadRoom.view().call!!.on.map { it.participant })

        dadCall.join(withVideo = true)
        settle(h)
        assertEquals(samCall.id, dadCall.id)
        assertEquals(listOf("Dad"), connectedTo(samCall))
        assertEquals(listOf("Sam"), connectedTo(dadCall))
        dadCall.leave()
        settle(h)
        assertEquals(listOf(true, true, false), h.samRoom.view().callLog.map { it.join })
        samCall.close(); dadCall.close(); h.close()
    }

    @Test fun aConnectedPeerStaysWhenItsPresenceIsLateButGoesWhenItLeaves() = runBlocking {
        val h = household(Tier.FIRST_MESSAGES)
        val samCall = RoomCall(h.samRoom, FakeEnv("Sam"), heartbeatMs = 400)
        val dadCall = RoomCall(h.dadRoom, FakeEnv("Dad"), heartbeatMs = 3_600_000)
        samCall.join(withVideo = false); settle(h)
        dadCall.join(withVideo = false); settle(h)
        assertEquals(listOf("Dad"), connectedTo(samCall))
        // Dad's presence stops arriving (a relay is rate-limiting) while the call itself is fine.
        Clock.t += 2 * PRESENCE_STALE_SECONDS
        delay(1_000) // at least two of Sam's heartbeats, each reconciling
        assertEquals("a slow relay does not hang up a live call", listOf("Dad"), connectedTo(samCall))
        dadCall.leave(); settle(h); delay(100)
        assertTrue("saying goodbye still ends it", samCall.peers().isEmpty())
        samCall.close(); dadCall.close(); h.close()
    }

    @Test fun aFreshCallServerLoginReachesALiveCallWithoutDroppingIt() = runBlocking {
        val h = household(Tier.FIRST_MESSAGES)
        val first = listOf(IceServer("turn:node.example:3478", "1000:a", "x"))
        val fresh = listOf(IceServer("turn:node.example:3478", "1300:a", "y"))
        val samEnv = FakeEnv("Sam"); val dadEnv = FakeEnv("Dad")
        val samCall = RoomCall(h.samRoom, samEnv, first)
        val dadCall = RoomCall(h.dadRoom, dadEnv)
        samCall.join(withVideo = false); settle(h)
        dadCall.join(withVideo = false); settle(h)
        assertEquals(listOf("Dad"), connectedTo(samCall))
        val sams = samEnv.pcs.single(); val dads = dadEnv.pcs.single()
        assertEquals(first, sams.servers)

        samCall.updateIceServers(fresh); settle(h)
        assertEquals("the live connection takes the new login", fresh, sams.servers)
        assertEquals(1, sams.restarts)
        assertEquals("the restart was answered", listOf("stable", "stable"), listOf(sams.signaling, dads.signaling))
        assertEquals("the call carried on", listOf("Dad"), connectedTo(samCall))
        assertEquals(listOf("Sam"), connectedTo(dadCall))
        samCall.close(); dadCall.close(); h.close()
    }

    @Test fun twoPhonesRenewingAtOnceStillSettle() = runBlocking {
        val h = household(Tier.FIRST_MESSAGES)
        val samEnv = FakeEnv("Sam"); val dadEnv = FakeEnv("Dad")
        val samCall = RoomCall(h.samRoom, samEnv)
        val dadCall = RoomCall(h.dadRoom, dadEnv)
        samCall.join(withVideo = false); settle(h)
        dadCall.join(withVideo = false); settle(h)
        val fresh = listOf(IceServer("turn:node.example:3478", "1300:a", "y"))
        coroutineScope {
            launch { samCall.updateIceServers(fresh) }
            launch { dadCall.updateIceServers(fresh) }
        }
        settle(h)
        val sams = samEnv.pcs.single(); val dads = dadEnv.pcs.single()
        assertEquals("both restarted", listOf(1, 1), listOf(sams.restarts, dads.restarts))
        assertEquals("one phone gave way", 1, sams.rollbacks + dads.rollbacks)
        assertEquals("crossed offers settle", listOf("stable", "stable"), listOf(sams.signaling, dads.signaling))
        assertEquals(listOf("Dad"), connectedTo(samCall))
        assertEquals(listOf("Sam"), connectedTo(dadCall))
        samCall.close(); dadCall.close(); h.close()
    }

    @Test fun nearlyGrownGuardianCannotJoin() = runBlocking {
        val h = household(Tier.NEARLY_GROWN)
        val samCall = RoomCall(h.samRoom, FakeEnv("Sam"))
        val mumEnv = FakeEnv("Mum")
        val mumCall = RoomCall(h.mumRoom, mumEnv)
        samCall.join(withVideo = false)
        settle(h)
        try { mumCall.join(withVideo = false); fail("joined without the key") } catch (e: IllegalStateException) { assertTrue(e.message!!.contains("cannot read this room")) }
        assertTrue("the camera and microphone were never asked for", mumEnv.asked.isEmpty())
        assertTrue(samCall.onCall().isEmpty())
        samCall.close(); h.close()
    }

    @Test fun firstMessagesGuardianJoinsInSightAndStepsOffAtNearlyGrown() = runBlocking {
        val h = household(Tier.FIRST_MESSAGES)
        val samCall = RoomCall(h.samRoom, FakeEnv("Sam"))
        val mumCall = RoomCall(h.mumRoom, FakeEnv("Mum"))
        samCall.join(withVideo = true)
        settle(h)
        mumCall.join(withVideo = false)
        settle(h)
        assertEquals(listOf(h.mum.pk), samCall.onCall().map { it.participant })
        assertEquals(listOf("Mum"), connectedTo(samCall))
        moveTier(h, Tier.NEARLY_GROWN, 1, h.genesis)
        settle(h)
        assertEquals(RoomCall.Status.IDLE, mumCall.status)
        assertTrue(mumCall.ended!!.contains("can no longer read this room"))
        assertTrue(samCall.peers().isEmpty())
        samCall.close(); h.close()
    }

    @Test fun twoStartersEndUpOnOneCall() = runBlocking {
        val h = household(Tier.FIRST_MESSAGES)
        val samCall = RoomCall(h.samRoom, FakeEnv("Sam"))
        val dadCall = RoomCall(h.dadRoom, FakeEnv("Dad"))
        coroutineScope {
            launch { samCall.join(withVideo = false) }
            launch { dadCall.join(withVideo = false) }
        }
        settle(h); settle(h)
        assertEquals(samCall.id, dadCall.id)
        assertEquals(listOf("Dad"), connectedTo(samCall))
        samCall.close(); dadCall.close(); h.close()
    }

    @Test fun signalsOpenOnlyForTheirRecipientWhileFresh() = runBlocking {
        val h = household(Tier.FIRST_MESSAGES)
        val sam = h.samRoom.callContext()
        val dad = h.dadRoom.callContext()
        val call = "ab".repeat(16)
        val wrap = encodeSignal(sam.deviceSk, dad.device, SignalBody("offer", sam.roomId, call, "v=0"), now())
        assertEquals(listOf("p", "expiration"), wrap.tags.map { it[0] })
        assertEquals(sam.device, decodeSignal(wrap, dad.deviceSk, dad.roomId, now())!!.from)
        assertNull(decodeSignal(wrap, sam.deviceSk, sam.roomId, now()))
        assertNull(decodeSignal(wrap, dad.deviceSk, "cd".repeat(32), now()))
        assertNull(decodeSignal(wrap, dad.deviceSk, dad.roomId, now() + 21))
        val forged = encodePresence(Presence(call, true, h.dad.pk, sam.device, sam.credential, false, now()), sam.deviceSk, sam.epoch!!.second)
        assertNull(decodePresence(forged, sam.roomId, dad.epoch!!.second, now()))
        h.close()
    }

    @Test fun presenceKeysMatchTheTypeScript() {
        val key = deriveEpoch(RoomEpoch(1, Vectors.str("keys", "epoch1Secret").hexToBytes())).key
        val (tag, k) = presenceKeys(key)
        assertEquals(Vectors.str("derived", "presenceTag"), tag)
        assertEquals(Vectors.str("derived", "presenceKey"), k.toHex())
    }

    @Test fun answeringOnOneDeviceStopsTheOthersRinging() {
        val me = "a".repeat(64); val gran = "b".repeat(64); val call = "c".repeat(32)
        val now = 1_000L
        val rung = CallNow(call, listOf(CallRecord(gran, call, true, false, now - 5)))
        assertTrue(shouldRing(rung, me, reading = true, onThisPhone = false, now = now))
        // The same person joined from another phone (or another app in the room).
        val answered = CallNow(call, rung.on + CallRecord(me, call, true, false, now - 1))
        assertEquals(false, shouldRing(answered, me, reading = true, onThisPhone = false, now = now))
        assertEquals(false, shouldRing(rung, me, reading = true, onThisPhone = true, now = now))
        assertEquals(false, shouldRing(rung, me, reading = false, onThisPhone = false, now = now))
        assertEquals(false, shouldRing(rung, me, reading = true, onThisPhone = false, now = now + RING_SECONDS + 10))
        assertEquals(false, shouldRing(null, me, reading = true, onThisPhone = false, now = now))
    }
}
