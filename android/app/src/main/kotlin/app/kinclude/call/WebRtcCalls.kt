package app.kinclude.call

import android.content.Context
import android.media.AudioManager
import app.kinclude.core.CallEnvironment
import app.kinclude.core.IceServer
import app.kinclude.core.LocalMedia
import app.kinclude.core.PeerConnectionPort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.webrtc.AudioTrack
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.IceCandidateErrorEvent
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** What a remote tile shows: their video, when they send any. */
class RemoteMedia(val video: VideoTrack?)

/**
 * `CallEnvironment` over Google's WebRTC (the maintained
 * `io.github.webrtc-sdk:android` build KithMoot pins). `RoomCall` in
 * `android/core` decides who to connect to and when; this only makes the
 * connections and the camera and microphone. Initialisation follows
 * KithMoot's `WebRtcEngine`: WebRTC's own echo canceller and noise
 * suppressor rather than the handset's.
 */
/** "relay/udp" from an ICE candidate line, never its address. */
internal fun typeOf(sdp: String): String {
    val f = sdp.split(' ')
    return "${f.getOrNull(f.indexOf("typ") + 1)}/${f.getOrNull(2)?.lowercase()}"
}

class WebRtcCalls(private val context: Context, private val log: (String) -> Unit = { println("KincludeCall: $it") }) : CallEnvironment {
    val eglBase: EglBase = EglBase.create()

    private val factory: PeerConnectionFactory by lazy {
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context.applicationContext).createInitializationOptions())
        val audio = JavaAudioDeviceModule.builder(context.applicationContext)
            .setUseHardwareAcousticEchoCanceler(false)
            .setUseHardwareNoiseSuppressor(false)
            .createAudioDeviceModule()
        PeerConnectionFactory.builder()
            .setAudioDeviceModule(audio)
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(eglBase.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(eglBase.eglBaseContext))
            .createPeerConnectionFactory()
    }

    /**
     * Send every call through a call (TURN) server, never straight to the other phone.
     * The person called then never learns this phone's internet address.
     */
    @Volatile var relayOnly = false

    /** The camera and microphone of the call in progress, for the self-view. */
    @Volatile var current: Local? = null
        private set

    override suspend fun startLocal(video: Boolean): LocalMedia = Local(video).also { current = it }

    override fun createPeerConnection(iceServers: List<IceServer>, local: LocalMedia?): PeerConnectionPort =
        Peer(iceServers).also { it.attach(local) }

    inner class Local(withVideo: Boolean) : LocalMedia {
        private val audioSource = factory.createAudioSource(MediaConstraints())
        val audio: AudioTrack = factory.createAudioTrack("kinclude-mic", audioSource)
        private var capturer: CameraVideoCapturer? = null
        private var helper: SurfaceTextureHelper? = null
        val video: VideoTrack?
        private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

        init {
            video = if (withVideo) camera() else null
            @Suppress("DEPRECATION")
            run {
                audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                audioManager.isSpeakerphoneOn = withVideo
            }
        }

        private fun camera(): VideoTrack? {
            val enumerator = Camera2Enumerator(context)
            val name = enumerator.deviceNames.firstOrNull { enumerator.isFrontFacing(it) } ?: enumerator.deviceNames.firstOrNull() ?: return null
            val cap = enumerator.createCapturer(name, null) ?: return null
            val h = SurfaceTextureHelper.create("kinclude-camera", eglBase.eglBaseContext)
            val source = factory.createVideoSource(false)
            cap.initialize(h, context, source.capturerObserver)
            cap.startCapture(640, 480, 24)
            capturer = cap
            helper = h
            return factory.createVideoTrack("kinclude-camera", source)
        }

        // Named in the roster, so a KithMoot phone knows which track is which.
        override val trackIds: Map<String, String> get() = buildMap { put("mic", audio.id()); video?.let { put("camera", it.id()) } }
        override fun setMuted(muted: Boolean) { audio.setEnabled(!muted) }
        override fun setCameraOff(off: Boolean) { video?.setEnabled(!off) }

        override fun stop() {
            if (current === this) current = null
            runCatching { capturer?.stopCapture() }
            capturer?.dispose(); helper?.dispose()
            video?.dispose(); audio.dispose(); audioSource.dispose()
            @Suppress("DEPRECATION")
            run { audioManager.isSpeakerphoneOn = false; audioManager.mode = AudioManager.MODE_NORMAL }
        }
    }

    private inner class Peer(iceServers: List<IceServer>) : PeerConnectionPort {
        override var onIceCandidate: ((String) -> Unit)? = null
        override var onRemoteMedia: ((Any?) -> Unit)? = null
        @Volatile private var attached: Local? = null
        override var onStateChange: (() -> Unit)? = null
        @Volatile private var remoteSet = false

        /**
         * Once closed, the native connection is freed, and touching it again
         * crashes the app outright. Every use from the call's side goes through
         * [live], which holds the same lock as [close]: either it finishes before
         * the connection is freed, or it sees it closed and leaves it alone.
         * WebRTC's own callbacks only read [closed]: they run on WebRTC's
         * signalling thread, which a close waits for, so they cannot outlive it.
         */
        @Volatile private var closed = false
        private val lock = Any()
        private inline fun <T> live(otherwise: T, use: (PeerConnection) -> T): T = synchronized(lock) { if (closed) otherwise else use(pc) }
        private fun gone(): Nothing = throw CancellationException("the connection is closed")
        /** WebRTC fails what was pending when the connection closed: that work is cancelled, not an error. */
        private fun failure(error: String): Exception = if (closed) CancellationException("the connection is closed") else IllegalStateException(error)

        private fun configuration(servers: List<IceServer>) = PeerConnection.RTCConfiguration(servers.map { s ->
            PeerConnection.IceServer.builder(s.urls).apply {
                s.username?.let { setUsername(it) }
                s.credential?.let { setPassword(it) }
            }.createIceServer()
        }).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            if (relayOnly) iceTransportsType = PeerConnection.IceTransportsType.RELAY
        }

        private val pc: PeerConnection = requireNotNull(factory.createPeerConnection(
            configuration(iceServers),
            object : PeerConnection.Observer {
                override fun onSignalingChange(state: PeerConnection.SignalingState?) = Unit
                override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                    log("ice ${state?.name?.lowercase()}")
                    if (!closed && (state == PeerConnection.IceConnectionState.CONNECTED || state == PeerConnection.IceConnectionState.COMPLETED)) logRoute()
                }
                override fun onIceCandidateError(event: IceCandidateErrorEvent?) {
                    event?.let { log("call server ${it.url} refused: ${it.errorCode} ${it.errorText}") }
                }
                override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
                override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) { log("gathering ${state?.name?.lowercase()}") }
                override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) = Unit
                override fun onAddStream(stream: MediaStream?) = Unit
                override fun onRemoveStream(stream: MediaStream?) = Unit
                override fun onDataChannel(channel: DataChannel?) = Unit
                override fun onRenegotiationNeeded() = Unit
                override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) = Unit
                override fun onConnectionChange(newState: PeerConnection.PeerConnectionState?) { onStateChange?.invoke() }
                override fun onIceCandidate(candidate: IceCandidate?) {
                    val c = candidate ?: return
                    log("gathered ${typeOf(c.sdp)}")
                    // The browser's RTCIceCandidateInit, so a phone and the web
                    // harness read each other's candidates.
                    onIceCandidate?.invoke(buildJsonObject {
                        put("candidate", c.sdp); put("sdpMid", c.sdpMid); put("sdpMLineIndex", c.sdpMLineIndex)
                    }.toString())
                }
                override fun onTrack(transceiver: RtpTransceiver?) {
                    val track = transceiver?.receiver?.track()
                    onRemoteMedia?.invoke(RemoteMedia(track as? VideoTrack))
                }
            },
        ))

        /** Which way the call actually went: straight between the phones, or through a call server. */
        fun logRoute() = pc.getStats { report ->
            val stats = report.statsMap
            val pair = stats.values.firstOrNull { it.type == "transport" }?.members?.get("selectedCandidatePairId")?.let { stats[it] }
                ?: stats.values.firstOrNull { it.type == "candidate-pair" && it.members["nominated"] == true && it.members["state"] == "succeeded" }
                ?: return@getStats log("route: no pair chosen yet")
            fun side(id: Any?) = stats[id]?.members?.let { m ->
                "${m["candidateType"]}/${m["protocol"]}" + (m["relayProtocol"]?.let { " via $it" } ?: "")
            } ?: "?"
            log("route: this phone ${side(pair.members["localCandidateId"])}, other phone ${side(pair.members["remoteCandidateId"])}" +
                (if (relayOnly) " (relay only)" else ""))
        }

        override fun attach(local: LocalMedia?) { attached = local as Local?; live(Unit) { apply(offering = false) } }

        /**
         * Put the attached media on the connection's sections: the microphone on the
         * first audio section and the camera on the first video one, both ways; the
         * rest only receive. With nothing attached every section is inactive, so
         * nothing goes either way. An offerer opens one audio and one video section
         * of its own; an answerer only uses the other phone's, since sections it
         * opened itself could not take the other phone's media.
         */
        private fun apply(offering: Boolean) {
            val l = attached
            val stream = listOf(STREAM)
            if (offering) {
                val kinds = pc.transceivers.filter { !it.isStopped }.map { it.mediaType }
                val off = RtpTransceiver.RtpTransceiverDirection.INACTIVE
                if (MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO !in kinds)
                    pc.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO, RtpTransceiver.RtpTransceiverInit(off, stream))
                if (MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO !in kinds)
                    pc.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO, RtpTransceiver.RtpTransceiverInit(off, stream))
            }
            var mic = false; var cam = false
            for (t in pc.transceivers) {
                if (t.isStopped) continue
                val track: MediaStreamTrack? = when (t.mediaType) {
                    MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO -> if (!mic) { mic = true; l?.audio } else null
                    MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO -> if (!cam) { cam = true; l?.video } else null
                    else -> null
                }
                t.sender.setTrack(track, false)
                // KithMoot's Android app needs the stream id in the description to show what is sent.
                if (track != null) runCatching { t.sender.setStreams(stream) }
                t.direction = when {
                    l == null -> RtpTransceiver.RtpTransceiverDirection.INACTIVE
                    track != null -> RtpTransceiver.RtpTransceiverDirection.SEND_RECV
                    else -> RtpTransceiver.RtpTransceiverDirection.RECV_ONLY
                }
            }
        }

        private suspend fun create(offer: Boolean): String = suspendCancellableCoroutine { k ->
            val observer = object : SdpObserver {
                override fun onCreateSuccess(d: SessionDescription?) { if (k.isActive) k.resume(d!!.description) }
                override fun onCreateFailure(error: String?) { if (k.isActive) k.resumeWithException(failure(error ?: "create failed")) }
                override fun onSetSuccess() = Unit
                override fun onSetFailure(error: String?) = Unit
            }
            live(false) { if (offer) it.createOffer(observer, MediaConstraints()) else it.createAnswer(observer, MediaConstraints()); true } || gone()
        }

        private suspend fun set(local: Boolean, type: String, sdp: String) = suspendCancellableCoroutine<Unit> { k ->
            val observer = object : SdpObserver {
                override fun onSetSuccess() { if (k.isActive) k.resume(Unit) }
                override fun onSetFailure(error: String?) { if (k.isActive) k.resumeWithException(failure(error ?: "set failed")) }
                override fun onCreateSuccess(d: SessionDescription?) = Unit
                override fun onCreateFailure(error: String?) = Unit
            }
            val desc = SessionDescription(SessionDescription.Type.fromCanonicalForm(type), sdp)
            log("${if (local) "this phone's" else "the other phone's"} $type: ${sdpShape(sdp)}")
            live(false) { if (local) it.setLocalDescription(observer, desc) else it.setRemoteDescription(observer, desc); true } || gone()
        }

        override suspend fun createOffer(): String { live(false) { apply(offering = true); true } || gone(); return create(offer = true) }
        override suspend fun createAnswer(): String { live(false) { apply(offering = false); true } || gone(); return create(offer = false) }
        override suspend fun setLocal(type: String, sdp: String) = set(true, type, sdp)
        override suspend fun setRemote(type: String, sdp: String) { set(false, type, sdp); remoteSet = true; remote = sdp }
        @Volatile private var remote: String? = null
        override val remoteSdp: String? get() = remote

        override suspend fun addIceCandidate(json: String) {
            val o = Json.parseToJsonElement(json).jsonObject
            log("received ${typeOf(o.getValue("candidate").jsonPrimitive.content)}")
            val candidate = IceCandidate(o["sdpMid"]?.jsonPrimitive?.content, o["sdpMLineIndex"]?.jsonPrimitive?.int ?: 0, o.getValue("candidate").jsonPrimitive.content)
            live(Unit) { it.addIceCandidate(candidate) }
        }

        override val signaling: String get() = live("closed") { it.signalingState().name.lowercase().replace('_', '-') }
        override fun setIceServers(servers: List<IceServer>) {
            if (!live(true) { it.setConfiguration(configuration(servers)) }) log("call servers not taken")
        }
        override fun restartIce() { live(Unit) { log("ice restart"); it.restartIce() } }
        override suspend fun rollback() = set(true, "rollback", "")

        override val hasRemote: Boolean get() = remoteSet
        override val state: String get() = live("closed") { it.connectionState().name.lowercase() }
        override fun close() {
            synchronized(lock) { if (closed) return; closed = true }
            runCatching { pc.close(); pc.dispose() }
        }
    }

    companion object {
        private const val STREAM = "kinclude"
        fun ice(line: String): IceServer = parseIceLine(line)
    }
}

/** "audio sendrecv, video recvonly": each media section and its direction, for the call log. No keys or addresses. */
internal fun sdpShape(sdp: String): String {
    val out = ArrayList<String>()
    var kind: String? = null; var dir = "sendrecv"; var port = ""
    fun flush() { kind?.let { out += "$it${if (port == "0") " rejected" else " $dir"}" } }
    for (line in sdp.lineSequence()) {
        val l = line.trim()
        if (l.startsWith("m=")) { flush(); val parts = l.substring(2).split(' '); kind = parts[0]; port = parts.getOrElse(1) { "" }; dir = "sendrecv" }
        else if (l == "a=sendrecv" || l == "a=sendonly" || l == "a=recvonly" || l == "a=inactive") dir = l.substring(2)
    }
    flush()
    return out.joinToString(", ")
}
