package app.kinclude.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
        override val trackIds = mapOf("mic" to "kinclude-mic")
        override fun setMuted(muted: Boolean) {}
        override fun setCameraOff(off: Boolean) {}
        override fun stop() {}
    }

    private inner class FakePc(var servers: List<IceServer>, val hangOffers: Boolean = false) : PeerConnectionPort {
        private val closing = CompletableDeferred<Unit>()
        /** What this phone would send, and what its last offer or answer said it sends. */
        var attached: FakeLocal? = null
        var committed: FakeLocal? = null
        private var shown: Any? = null
        override fun attach(local: LocalMedia?) { attached = local as FakeLocal? }
        val id = "pc${ids.incrementAndGet()}"
        var other: FakePc? = null
        /** Closed, as WebRTC frees a connection; anything asked of it after that would crash a phone. */
        var closed = false
        var usedAfterClose = 0
        private fun use() { if (closed) usedAfterClose++ }
        private var sig = "stable"
        override var signaling: String get() { use(); return sig } set(v) { sig = v }
        var restarts = 0
        override fun setIceServers(servers: List<IceServer>) { use(); this.servers = servers }
        override fun restartIce() { use(); restarts++ }
        var rollbacks = 0
        override suspend fun rollback() { use(); signaling = "stable"; rollbacks++ }
        override var hasRemote = false
        override var remoteSdp: String? = null
        private var st = "new"
        override var state: String get() { use(); return st } set(v) { st = v }
        override var onIceCandidate: ((String) -> Unit)? = null
        override var onRemoteMedia: ((Any?) -> Unit)? = null
        override var onStateChange: (() -> Unit)? = null
        init { registry[id] = this }
        // Like real ones, each description differs (an ICE restart brings new credentials).
        private var made = 0
        override suspend fun createOffer(): String { use(); committed = attached; return "offer:$id:${made++}" }
        override suspend fun createAnswer(): String { use(); committed = attached; return "answer:$id:${made++}" }
        var onNextOffer: (suspend () -> Unit)? = null
        override suspend fun setLocal(type: String, sdp: String) {
            use()
            // As WebRTC does: an offer still being set when the connection closes fails.
            if (hangOffers && type == "offer") { closing.await(); throw IllegalStateException("closed") }
            signaling = if (type == "offer") "have-local-offer" else "stable"
            if (type == "offer") onNextOffer?.let { onNextOffer = null; it() }
            onIceCandidate?.invoke("{\"candidate\":\"cand:$id\"}")
        }
        override suspend fun setRemote(type: String, sdp: String) {
            use()
            check(type != "answer" || signaling == "have-local-offer") { "an answer with no offer out" }
            check(type != "offer" || signaling == "stable") { "an offer while one of ours is out" }
            signaling = if (type == "offer") "have-remote-offer" else "stable"
            hasRemote = true
            remoteSdp = sdp
            other = registry.getValue(sdp.split(':')[1])
            if (type == "answer") { link(); other!!.link() }
        }
        override suspend fun addIceCandidate(json: String) { use() }
        /** Connected once an answer lands; media flows only while both ends' descriptions send it. */
        fun link() {
            val o = other!!
            val media = if (committed != null && o.committed != null) o.committed!!.owner else null
            if (media != shown) { shown = media; onRemoteMedia?.invoke(media) }
            if (st == "connected") return
            state = "connected"
            onStateChange?.invoke()
        }
        override fun close() { closed = true; state = "closed"; closing.complete(Unit) }
    }

    private inner class FakeEnv(val owner: String, val hangOffers: Boolean = false) : CallEnvironment {
        val asked = ArrayList<Boolean>()
        override suspend fun startLocal(video: Boolean): LocalMedia { asked += video; return FakeLocal(owner) }
        val pcs = ArrayList<FakePc>()
        override fun createPeerConnection(iceServers: List<IceServer>, local: LocalMedia?): PeerConnectionPort =
            FakePc(iceServers, hangOffers).also { it.attach(local); pcs += it }
    }

    private fun call(room: CallRoom, env: CallEnvironment, servers: List<IceServer> = emptyList(), heartbeatMs: Long = 30_000) =
        RoomCall(room, env, servers, heartbeatMs, lookMs = 200, politeOfferMs = 300)

    private suspend fun settle(h: TestHousehold) { repeat(3) { quiet(h.relay, h.rooms); delay(30) } }
    /** Settle until [done], or give up after a while: a first silent contact renegotiates once it carries a call. */
    private suspend fun settleUntil(h: TestHousehold, done: suspend () -> Boolean) { repeat(40) { if (done()) return; settle(h) } }
    private suspend fun both(h: TestHousehold, a: RoomCall, b: RoomCall) =
        settleUntil(h) { connectedTo(a).size == 1 && connectedTo(b).size == 1 }
    private suspend fun connectedTo(call: RoomCall) = call.peers().filter { it.connection == "connected" && it.media != null }.map { it.media as String }.sorted()

    @Test fun twoPeopleCallAndTheJoinGoesFirst() = runBlocking {
        val h = household(Tier.FIRST_MESSAGES)
        val samCall = call(h.samRoom, FakeEnv("Sam"))
        val dadCall = call(h.dadRoom, FakeEnv("Dad"))
        val before = h.relay.log.size
        samCall.join(withVideo = true)
        settle(h)
        val keys = h.samRoom.callContext().epoch!!
        val sent = h.relay.log.drop(before)
        val onCall = sent.indexOfFirst { e -> e.kind == SIGNAL_WRAP_KIND || e.kind == dev.forgesworn.kithmoot.protocol.KIND_CALL_BELL ||
            (e.kind == dev.forgesworn.kithmoot.protocol.KIND_ROSTER && dev.forgesworn.kithmoot.protocol.decodeRosterEvent(e, keys.id, keys.key, now(), h.samRoom.roomId)?.call != null) }
        val record = sent.indexOfFirst { it.kind == KIND_CHAT && it.pubkey == h.samRoom.device }
        assertTrue("the durable join record goes out before anything says Sam is on the call", record in 0 until onCall)
        assertEquals(listOf(h.sam.pk), h.dadRoom.view().call!!.on.map { it.participant })

        dadCall.join(withVideo = true)
        both(h, samCall, dadCall)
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
        val samCall = call(h.samRoom, FakeEnv("Sam"), heartbeatMs = 400)
        val dadCall = call(h.dadRoom, FakeEnv("Dad"), heartbeatMs = 3_600_000)
        samCall.join(withVideo = false); settle(h)
        dadCall.join(withVideo = false); both(h, samCall, dadCall)
        assertEquals(listOf("Dad"), connectedTo(samCall))
        // Dad's presence stops arriving (a relay is rate-limiting) while the call itself is fine.
        Clock.t += ROSTER_STALE_SECONDS - 10
        delay(1_000) // at least two of Sam's heartbeats, each reconciling
        assertEquals("a slow relay does not hang up a live call", listOf("Dad"), connectedTo(samCall))
        dadCall.leave(); settle(h); delay(100)
        assertTrue("saying goodbye still ends it", samCall.peers().isEmpty())
        samCall.close(); dadCall.close(); h.close()
    }

    @Test fun leavingBlocksNewAndRememberedCallsWithTheRoomCreatorOffline() = runBlocking {
        val h = household(Tier.FIRST_MESSAGES)
        val mum = call(h.mumRoom, FakeEnv("Mum"))
        val calls = RoomCalls()
        val id = h.samRoom.roomId
        val env = FakeEnv("Sam")
        val old = calls.getOrCreate(id) { call(h.samRoom, env) }!!
        try {
            mum.join(withVideo = false)
            settle(h)
            h.dadRoom.close() // nobody can publish the membership update yet
            calls.leave(id)
            h.samRoom.remove(h.sam.pk)
            val view = h.samRoom.view()
            assertTrue(view.reading && view.call != null)
            assertTrue(!calls.allowed(id))
            assertNull(calls.getOrCreate(id) { error("created another call") })
            try { old.join(false); fail("joined after leaving") } catch (_: CallException) {}
            assertTrue(env.asked.isEmpty())
        } finally { old.close(); mum.close(); h.close() }
    }

    @Test fun alwaysRelayCallsRefusesACallWithNothingToRelayThrough() = runBlocking {
        val h = household(Tier.FIRST_MESSAGES)
        val env = FakeEnv("Sam")
        // Only an address-lookup server typed in: with "Always relay calls" on, the call is not started.
        val stunOnly = call(h.samRoom, env, listOf(IceServer("stun:stun.example:3478"))).also { it.relayOnly = { true } }
        try { stunOnly.join(withVideo = false); org.junit.Assert.fail("joined with no relay") } catch (e: CallException) {
            assertTrue(e.message!!.contains("Always relay calls"))
        }
        assertEquals(RoomCall.Status.IDLE, stunOnly.status)
        assertTrue("the microphone was never opened", env.asked.isEmpty())
        // With a relay typed in, the same setting lets it start.
        val relayed = call(h.samRoom, FakeEnv("Sam"), listOf(IceServer("turn:node.example:3478", "1000:a", "x"))).also { it.relayOnly = { true } }
        relayed.join(withVideo = false)
        assertEquals(RoomCall.Status.ON, relayed.status)
        assertEquals(null, relayed.notice)
        relayed.leave()
    }

    @Test fun aFreshCallServerLoginReachesALiveCallWithoutDroppingIt() = runBlocking {
        val h = household(Tier.FIRST_MESSAGES)
        val first = listOf(IceServer("turn:node.example:3478", "1000:a", "x"))
        val fresh = listOf(IceServer("turn:node.example:3478", "1300:a", "y"))
        val samEnv = FakeEnv("Sam"); val dadEnv = FakeEnv("Dad")
        val samCall = call(h.samRoom, samEnv, first)
        val dadCall = call(h.dadRoom, dadEnv)
        samCall.join(withVideo = false); settle(h)
        dadCall.join(withVideo = false); both(h, samCall, dadCall)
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
        val samCall = call(h.samRoom, samEnv)
        val dadCall = call(h.dadRoom, dadEnv)
        samCall.join(withVideo = false); settle(h)
        dadCall.join(withVideo = false); both(h, samCall, dadCall)
        settle(h)
        val sams = samEnv.pcs.single(); val dads = dadEnv.pcs.single()
        // The initial negotiation can itself cross. Count only the rollbacks during renewal.
        val before = sams.rollbacks + dads.rollbacks
        // Neither offer can leave its phone until the other has a local offer too.
        val samReady = CompletableDeferred<Unit>(); val dadReady = CompletableDeferred<Unit>()
        sams.onNextOffer = { samReady.complete(Unit); dadReady.await() }
        dads.onNextOffer = { dadReady.complete(Unit); samReady.await() }
        val fresh = listOf(IceServer("turn:node.example:3478", "1300:a", "y"))
        withTimeout(10_000) {
            launch { samCall.updateIceServers(fresh) }
            launch { dadCall.updateIceServers(fresh) }
        }
        settle(h)
        assertEquals("both restarted", listOf(1, 1), listOf(sams.restarts, dads.restarts))
        assertEquals("one phone gave way during renewal", 1, sams.rollbacks + dads.rollbacks - before)
        assertEquals("crossed offers settle", listOf("stable", "stable"), listOf(sams.signaling, dads.signaling))
        assertEquals(listOf("Dad"), connectedTo(samCall))
        assertEquals(listOf("Sam"), connectedTo(dadCall))
        samCall.close(); dadCall.close(); h.close()
    }

    @Test fun anOfferInFlightWhenItsConnectionClosesLeavesTheConnectionAlone() = runBlocking {
        val h = household(Tier.FIRST_MESSAGES)
        val samEnv = FakeEnv("Sam"); val dadEnv = FakeEnv("Dad")
        val samCall = call(h.samRoom, samEnv)
        val dadCall = call(h.dadRoom, dadEnv)
        samCall.join(withVideo = false); settle(h)
        dadCall.join(withVideo = false); both(h, samCall, dadCall)
        settle(h)
        val sams = samEnv.pcs.single()
        // Sam's offer is part-way through being set when Sam leaves, and with no room
        // screen open the connection closes, as on the phone that crashed.
        val paused = CompletableDeferred<Unit>(); val go = CompletableDeferred<Unit>()
        sams.onNextOffer = { paused.complete(Unit); go.await() }
        val renewing = launch { samCall.updateIceServers(listOf(IceServer("turn:node.example:3478", "1300:a", "y"))) }
        withTimeout(5_000) { paused.await() }
        samCall.leave()
        assertTrue("leaving closed the connection", sams.closed)
        go.complete(Unit)
        withTimeout(5_000) { renewing.join() }
        delay(1_500) // past the first time an unanswered offer is sent again
        assertEquals("nothing touched the closed connection", 0, sams.usedAfterClose)
        samCall.close(); dadCall.close(); h.close()
    }

    @Test fun aConnectionThatFailsAsItClosesDoesNotStopTheApp() = runBlocking {
        val escaped = java.util.Collections.synchronizedList(ArrayList<Throwable>())
        val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, t -> escaped += t }
        try {
            val h = household(Tier.FIRST_MESSAGES)
            val samEnv = FakeEnv("Sam", hangOffers = true); val dadEnv = FakeEnv("Dad", hangOffers = true)
            val samCall = call(h.samRoom, samEnv)
            val dadCall = call(h.dadRoom, dadEnv)
            samCall.join(withVideo = false); settle(h)
            dadCall.join(withVideo = false); settle(h)
            delay(500) // the polite side's own offer is pending too
            assertTrue("an offer is waiting", samEnv.pcs.isNotEmpty() && dadEnv.pcs.isNotEmpty())
            samCall.leave(); dadCall.leave(); settle(h); delay(200)
            assertTrue("the connections closed", (samEnv.pcs + dadEnv.pcs).all { it.closed })
            assertEquals("nothing escaped to stop the app", emptyList<Throwable>(), escaped.toList())
            samCall.close(); dadCall.close(); h.close()
        } finally { Thread.setDefaultUncaughtExceptionHandler(before) }
    }

    @Test fun nearlyGrownGuardianCannotJoin() = runBlocking {
        val h = household(Tier.NEARLY_GROWN)
        val samCall = call(h.samRoom, FakeEnv("Sam"))
        val mumEnv = FakeEnv("Mum")
        val mumCall = call(h.mumRoom, mumEnv)
        samCall.join(withVideo = false)
        settle(h)
        try { mumCall.join(withVideo = false); fail("joined without the key") } catch (e: IllegalStateException) { assertTrue(e.message!!.contains("cannot read this room")) }
        assertTrue("the camera and microphone were never asked for", mumEnv.asked.isEmpty())
        assertTrue(samCall.onCall().isEmpty())
        samCall.close(); h.close()
    }

    @Test fun firstMessagesGuardianJoinsInSightAndStepsOffAtNearlyGrown() = runBlocking {
        val h = household(Tier.FIRST_MESSAGES)
        val samCall = call(h.samRoom, FakeEnv("Sam"))
        val mumCall = call(h.mumRoom, FakeEnv("Mum"))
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
        val samCall = call(h.samRoom, FakeEnv("Sam"))
        val dadCall = call(h.dadRoom, FakeEnv("Dad"))
        coroutineScope {
            launch { samCall.join(withVideo = false) }
            launch { dadCall.join(withVideo = false) }
        }
        both(h, samCall, dadCall)
        assertEquals(samCall.id, dadCall.id)
        assertEquals(listOf("Dad"), connectedTo(samCall))
        samCall.close(); dadCall.close(); h.close()
    }

    @Test fun signalsOpenOnlyForTheirRecipientWhileFresh() = runBlocking {
        val h = household(Tier.FIRST_MESSAGES)
        val sam = h.samRoom.callContext()
        val dad = h.dadRoom.callContext()
        val ids = setOf(dad.roomId, dad.epoch!!.id)
        val wrap = encodeSignal(sam.deviceSk, dad.device, SignalBody("offer", sam.roomId, "v=0"), now())
        assertEquals(listOf("p", "expiration"), wrap.tags.map { it[0] })
        assertEquals(sam.device, decodeSignal(wrap, dad.deviceSk, ids, now())!!.from)
        assertNull(decodeSignal(wrap, sam.deviceSk, ids, now()))
        assertNull(decodeSignal(wrap, dad.deviceSk, setOf("cd".repeat(32)), now()))
        assertNull(decodeSignal(wrap, dad.deviceSk, ids, now() + 21))
        // KithMoot's Android app names the epoch instead of the room: that is this room too.
        val byEpoch = encodeSignal(sam.deviceSk, dad.device, SignalBody("offer", sam.epoch!!.id, "v=0"), now())
        assertEquals(sam.device, decodeSignal(byEpoch, dad.deviceSk, ids, now())!!.from)
        h.close()
    }

    @Test fun bellsRingTheOthersAndAnAnswerAnywhereStopsThem() = runBlocking {
        val h = household(Tier.FIRST_MESSAGES)
        val samCall = call(h.samRoom, FakeEnv("Sam"))
        val dadCall = call(h.dadRoom, FakeEnv("Dad"))
        samCall.join(withVideo = false); settle(h)
        assertEquals(h.sam.pk, h.dadRoom.view().ringing?.from)
        assertNull("nobody rings for their own call", h.samRoom.view().ringing)
        dadCall.join(withVideo = false); both(h, samCall, dadCall)
        assertNull("Dad answered, so Dad's phones stop", h.dadRoom.view().ringing)
        val bells = h.relay.log.filter { it.kind == dev.forgesworn.kithmoot.protocol.KIND_CALL_BELL }
        assertEquals(2, bells.size)
        dadCall.leave(); settle(h)
        assertEquals("Sam is still on it: no end yet", 2, h.relay.log.count { it.kind == dev.forgesworn.kithmoot.protocol.KIND_CALL_BELL })
        samCall.leave(); settle(h)
        assertEquals(3, h.relay.log.count { it.kind == dev.forgesworn.kithmoot.protocol.KIND_CALL_BELL })
        samCall.close(); dadCall.close(); h.close()
    }

    @Test fun anOfferThatBeatsTheRosterWaitsForIt() = runBlocking {
        val h = household(Tier.FIRST_MESSAGES)
        val samCall = call(h.samRoom, FakeEnv("Sam"))
        val dadCall = call(h.dadRoom, FakeEnv("Dad"))
        samCall.join(withVideo = false); settle(h)
        dadCall.join(withVideo = false); both(h, samCall, dadCall)
        assertEquals(listOf("Dad"), connectedTo(samCall))
        assertEquals(listOf("Sam"), connectedTo(dadCall))
        samCall.close(); dadCall.close(); h.close()
    }

    /** KithMoot's app connects to everyone in a room, on a call or not. Kinclude does the same while a
     *  room is open, so the two agree, but nothing is sent or received until both ends are on the call. */
    @Test fun anOpenRoomConnectsSilentlyAndCarriesMediaOnlyOnTheCall() = runBlocking {
        val h = household(Tier.FIRST_MESSAGES)
        val samEnv = FakeEnv("Sam"); val dadEnv = FakeEnv("Dad")
        val samCall = call(h.samRoom, samEnv)
        val dadCall = call(h.dadRoom, dadEnv)
        val closeSam = samCall.open()
        val closeDad = dadCall.open()
        settle(h); settle(h)
        fun silent(env: FakeEnv) = env.pcs.filter { it.state == "connected" }
        assertEquals("open rooms connect", 1, silent(samEnv).size)
        assertTrue("but carry nothing", (samEnv.pcs + dadEnv.pcs).all { it.committed == null })
        assertEquals("and are not a call", emptyList<CallPeer>(), samCall.peers())

        samCall.join(withVideo = false); settle(h)
        assertTrue("Sam on the call sends Dad nothing: Dad is not on it", dadEnv.pcs.all { it.committed == null })
        assertEquals(emptyList<String>(), connectedTo(samCall))

        dadCall.join(withVideo = false); settle(h); settle(h)
        assertEquals(listOf("Dad"), connectedTo(samCall))
        assertEquals(listOf("Sam"), connectedTo(dadCall))

        dadCall.leave(); settle(h); settle(h)
        assertEquals("Dad left the call but not the room", emptyList<String>(), connectedTo(samCall))
        assertTrue(dadEnv.pcs.filter { it.state != "closed" }.all { it.committed == null })
        assertEquals("still connected, silently", 1, dadEnv.pcs.count { it.state == "connected" })

        closeDad(); settle(h)
        assertTrue("closing the room ends the connection", dadEnv.pcs.all { it.state == "closed" })
        closeSam(); samCall.close(); dadCall.close(); h.close()
    }

    @Test fun theCallKithMootWouldPickWins() {
        val a = "a".repeat(32); val b = "b".repeat(32)
        val calls = liveCalls(listOf("d1" to dev.forgesworn.kithmoot.protocol.CallMembership(b, 10), "d2" to dev.forgesworn.kithmoot.protocol.CallMembership(b, 12),
            "d3" to dev.forgesworn.kithmoot.protocol.CallMembership(a, 5)))
        assertEquals("most people first", b, calls.first().id)
        val even = liveCalls(listOf("d1" to dev.forgesworn.kithmoot.protocol.CallMembership(b, 5), "d2" to dev.forgesworn.kithmoot.protocol.CallMembership(a, 5)))
        assertEquals("then the oldest, then the lowest id", a, even.first().id)
    }

    @Test fun aBellRingsUntilItsCallEndsOrThisPersonAnswers() {
        val me = "a".repeat(64); val gran = "b".repeat(64); val call = dev.forgesworn.kithmoot.protocol.CallMembership("c".repeat(32), 1_000)
        fun bell(state: dev.forgesworn.kithmoot.protocol.CallBellState, who: String?, c: dev.forgesworn.kithmoot.protocol.CallMembership = call) =
            dev.forgesworn.kithmoot.protocol.CallBell(state, c, "d".repeat(64), c.since, who)
        val start = bell(dev.forgesworn.kithmoot.protocol.CallBellState.START, gran)
        assertEquals(gran, ringFromBells(listOf(start), me, 1_010) { null }?.from)
        assertNull(ringFromBells(listOf(start, bell(dev.forgesworn.kithmoot.protocol.CallBellState.ANSWER, me, call.copy(since = 1_005))), me, 1_010) { null })
        assertEquals("somebody else answering does not stop it", gran,
            ringFromBells(listOf(start, bell(dev.forgesworn.kithmoot.protocol.CallBellState.ANSWER, "e".repeat(64))), me, 1_010) { null }?.from)
        assertNull(ringFromBells(listOf(start, bell(dev.forgesworn.kithmoot.protocol.CallBellState.END, gran)), me, 1_010) { null })
        assertNull(ringFromBells(listOf(start), me, 1_000 + RING_SECONDS + 1) { null })
        assertNull("its own bell never rings", ringFromBells(listOf(bell(dev.forgesworn.kithmoot.protocol.CallBellState.START, me)), me, 1_010) { null })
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
