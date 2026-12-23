package com.koreaaitel.voice

import android.content.Context
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.JavaAudioDeviceModule
import java.util.Collections
import java.util.WeakHashMap
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * libwebrtc 오디오 엔진. 엣지(rtpengine)가 WSS 단말에 주는 DTLS-SRTP · ICE · rtcp-mux SDP 를 그대로 받는다.
 *
 * SIP 에는 trickle ICE 가 없다 — offer/answer 를 만들면 후보 수집이 끝날 때까지(최대 [gatheringTimeout]) 기다렸다가
 * 후보가 든 SDP 를 돌려준다.
 *
 * Android + Core-Telecom:
 * - 오디오 포커스·경로(수화부·스피커·블루투스)는 앱이 Core-Telecom 으로 다룬다. 엔진은 경로를 바꾸지 않는다.
 * - 엔진은 처음에 통화 오디오(마이크·재생)를 꺼 둔다. 통화가 활성이 되면 [VoiceClient.audioSessionDidActivate],
 *   비활성·끝이면 [VoiceClient.audioSessionDidDeactivate] 를 부른다(iOS CallKit `didActivate`·`didDeactivate` 자리).
 * - 앱에 하나만 만들어 모든 [VoiceClient] 가 함께 쓴다.
 */
class WebRTCMediaEngine @JvmOverloads constructor(
    context: Context,
    internal val gatheringTimeout: Duration = 2500.milliseconds,
) : VoiceMediaEngine {
    private val factory: PeerConnectionFactory = sharedFactory(context.applicationContext)
    private val sessions: MutableSet<WebRTCMediaSession> = Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))

    @Volatile
    private var audioEnabled = false

    override fun makeSession(iceServers: List<VoiceIceServer>): VoiceMediaSession {
        val s = WebRTCMediaSession(factory, iceServers, gatheringTimeout) { sessions.remove(it) }
        sessions.add(s)
        s.setAudioEnabled(audioEnabled)
        return s
    }

    /** 받기·걸기 직전에. 기본 엔진은 할 일이 없다 — 통화 오디오 모드는 Core-Telecom 이 맞춘다. */
    override fun prepareAudioSession() {}

    override fun audioSessionDidActivate() {
        audioEnabled = true
        liveSessions().forEach { it.setAudioEnabled(true) }
    }

    override fun audioSessionDidDeactivate() {
        audioEnabled = false
        liveSessions().forEach { it.setAudioEnabled(false) }
    }

    override val isAudioEnabled: Boolean get() = audioEnabled

    /**
     * 통화 오디오를 다시 켠다. 통화가 진행 중일 때만 부른다. 마이크·재생을 껐다 켜 오디오 장치를 다시 연다.
     * 켤 통화가 없으면 false.
     */
    override fun recoverAudioSession(): Boolean {
        audioEnabled = true
        val live = liveSessions()
        live.forEach {
            it.setAudioEnabled(false)
            it.setAudioEnabled(true)
        }
        return live.isNotEmpty()
    }

    private fun liveSessions(): List<WebRTCMediaSession> = synchronized(sessions) { sessions.toList() }

    private companion object {
        @Volatile
        private var factory: PeerConnectionFactory? = null

        /** 팩토리는 프로세스에 하나. 오디오만 쓰므로 영상 코덱 팩토리는 넣지 않는다. */
        fun sharedFactory(context: Context): PeerConnectionFactory = factory ?: synchronized(this) {
            factory ?: run {
                PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions())
                val adm = JavaAudioDeviceModule.builder(context)
                    .setUseHardwareAcousticEchoCanceler(true)
                    .setUseHardwareNoiseSuppressor(true)
                    .createAudioDeviceModule()
                PeerConnectionFactory.builder().setAudioDeviceModule(adm).createPeerConnectionFactory().also { factory = it }
            }
        }
    }
}

/** WebRTC 미디어 오류. */
class VoiceMediaException(message: String) : Exception(message)

/** 통화 한 건의 PeerConnection. */
internal class WebRTCMediaSession(
    factory: PeerConnectionFactory,
    iceServers: List<VoiceIceServer>,
    private val gatheringTimeout: Duration,
    private val onClose: (WebRTCMediaSession) -> Unit,
) : VoiceMediaSession {
    private val pc: PeerConnection
    private val source: AudioSource
    private val track: AudioTrack
    private val lock = Any()
    private var gathering = CompletableDeferred<Unit>()

    @Volatile
    private var closed = false

    init {
        val config = PeerConnection.RTCConfiguration(
            iceServers.map { s ->
                PeerConnection.IceServer.builder(s.urls)
                    .setUsername(s.username ?: "")
                    .setPassword(s.credential ?: "")
                    .createIceServer()
            },
        ).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            // 브라우저 기본값과 같은 balanced. 엣지의 SDP 에는 a=group:BUNDLE 이 없다 — max-bundle 이면 착신 offer 와
            // 발신 answer 를 WebRTC 가 거절한다(RFC 8843: BUNDLE 은 협상 결과이지 필수가 아니다).
            bundlePolicy = PeerConnection.BundlePolicy.BALANCED
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
            tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.DISABLED
        }
        pc = factory.createPeerConnection(config, Observer()) ?: throw VoiceMediaException("PeerConnection 생성 실패")
        source = factory.createAudioSource(MediaConstraints())
        track = factory.createAudioTrack("kat-audio", source)
        pc.addTrack(track, listOf("kat"))
    }

    private val audioConstraints: MediaConstraints
        get() = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"))
        }

    override suspend fun createOffer(): String {
        val offer = describe { pc.createOffer(it, audioConstraints) }
        apply { pc.setLocalDescription(it, offer) }
        return gatheredLocalSdp()
    }

    override suspend fun createAnswer(offer: String): String {
        apply { pc.setRemoteDescription(it, SessionDescription(SessionDescription.Type.OFFER, offer)) }
        val answer = describe { pc.createAnswer(it, audioConstraints) }
        apply { pc.setLocalDescription(it, answer) }
        return gatheredLocalSdp()
    }

    override suspend fun setRemoteProvisionalAnswer(sdp: String) {
        apply { pc.setRemoteDescription(it, SessionDescription(SessionDescription.Type.PRANSWER, sdp)) }
    }

    override suspend fun setRemoteAnswer(sdp: String) {
        apply { pc.setRemoteDescription(it, SessionDescription(SessionDescription.Type.ANSWER, sdp)) }
    }

    override suspend fun receivedAudioPackets(): Int? = mediaStats()?.packetsReceived

    override suspend fun sentAudioPackets(): Int? = mediaStats()?.packetsSent

    override fun setMuted(muted: Boolean) {
        if (closed) return
        track.setEnabled(!muted)
    }

    override fun sendDigits(digits: String) {
        if (closed) return
        val tones = digits.filter { it in ALLOWED_DIGITS }
        if (tones.isEmpty()) return
        val dtmf = pc.senders.firstOrNull { it.track()?.kind() == "audio" }?.dtmf() ?: return
        if (!dtmf.canInsertDtmf()) return
        dtmf.insertDtmf(tones, 100, 70)
    }

    /** 통화 오디오(마이크·재생)를 켜고 끈다. */
    fun setAudioEnabled(enabled: Boolean) {
        if (closed) return
        pc.setAudioRecording(enabled)
        pc.setAudioPlayout(enabled)
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
        }
        onClose(this)
        synchronized(lock) { gathering }.complete(Unit)
        pc.dispose()
        runCatching { source.dispose() }
    }

    data class Stats(val connection: PeerConnection.PeerConnectionState, val packetsReceived: Int, val packetsSent: Int)

    /** 시험·진단용: 지금 연결 상태와 RTP 패킷 수. 닫혔으면 null. */
    suspend fun mediaStats(): Stats? {
        if (closed) return null
        return suspendCancellableCoroutine { c ->
            pc.getStats { report ->
                var rx = 0
                var tx = 0
                for (s in report.statsMap.values) {
                    if (s.type == "inbound-rtp") (s.members["packetsReceived"] as? Number)?.let { rx += it.toInt() }
                    if (s.type == "outbound-rtp") (s.members["packetsSent"] as? Number)?.let { tx += it.toInt() }
                }
                val state = if (closed) PeerConnection.PeerConnectionState.CLOSED else pc.connectionState()
                c.resumeSafely(Stats(state, rx, tx))
            }
        }
    }

    // 도우미

    private suspend fun describe(start: (SdpObserver) -> Unit): SessionDescription = suspendCancellableCoroutine { c ->
        // 정리된 PeerConnection 을 건드리면 네이티브에서 죽는다. 닫기도 같은 SDK 스레드에서 한다.
        if (closed) return@suspendCancellableCoroutine c.failSafely(VoiceMediaException("closed"))
        start(object : SdpObserverAdapter() {
            override fun onCreateSuccess(sdp: SessionDescription?) {
                if (sdp != null) c.resumeSafely(sdp) else c.failSafely(VoiceMediaException("no description"))
            }

            override fun onCreateFailure(error: String?) = c.failSafely(VoiceMediaException(error ?: "create failed"))
        })
    }

    private suspend fun apply(start: (SdpObserver) -> Unit): Unit = suspendCancellableCoroutine { c ->
        // 정리된 PeerConnection 을 건드리면 네이티브에서 죽는다. 닫기도 같은 SDK 스레드에서 한다.
        if (closed) return@suspendCancellableCoroutine c.failSafely(VoiceMediaException("closed"))
        start(object : SdpObserverAdapter() {
            override fun onSetSuccess() = c.resumeSafely(Unit)
            override fun onSetFailure(error: String?) = c.failSafely(VoiceMediaException(error ?: "set failed"))
        })
    }

    /** 후보 수집이 끝나거나 시간이 다 되면 그때의 local SDP(후보 포함). */
    private suspend fun gatheredLocalSdp(): String {
        val wait = synchronized(lock) { gathering }
        withTimeoutOrNull(gatheringTimeout) { wait.await() }
        if (closed) throw VoiceMediaException("closed")
        return pc.localDescription?.description ?: throw VoiceMediaException("no local description")
    }

    private inner class Observer : PeerConnection.Observer {
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
            when (state) {
                PeerConnection.IceGatheringState.COMPLETE -> synchronized(lock) { gathering }.complete(Unit)
                PeerConnection.IceGatheringState.GATHERING -> synchronized(lock) {
                    if (gathering.isCompleted) gathering = CompletableDeferred()
                }
                else -> {}
            }
        }

        override fun onSignalingChange(state: PeerConnection.SignalingState) {}
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {}
        override fun onIceConnectionReceivingChange(receiving: Boolean) {}
        override fun onIceCandidate(candidate: IceCandidate) {}
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) {}
        override fun onAddStream(stream: MediaStream) {}
        override fun onRemoveStream(stream: MediaStream) {}
        override fun onDataChannel(channel: DataChannel) {}
        override fun onRenegotiationNeeded() {}
        override fun onAddTrack(receiver: RtpReceiver, streams: Array<out MediaStream>) {}
    }

    private companion object {
        const val ALLOWED_DIGITS = "0123456789*#ABCDabcd"
    }
}

private open class SdpObserverAdapter : SdpObserver {
    override fun onCreateSuccess(sdp: SessionDescription?) {}
    override fun onSetSuccess() {}
    override fun onCreateFailure(error: String?) {}
    override fun onSetFailure(error: String?) {}
}

private fun <T> CancellableContinuation<T>.resumeSafely(value: T) {
    if (isActive) resume(value)
}

private fun <T> CancellableContinuation<T>.failSafely(e: Throwable) {
    if (isActive) resumeWithException(e)
}
