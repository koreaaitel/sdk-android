package com.koreaaitel.voice


/**
 * 통화 한 건의 미디어(오디오). SIP 코어는 SDP 문자열만 주고받는다 — WebRTC 는 이 경계 뒤에 있다.
 * 한국AI통신 엣지(rtpengine)는 WSS 단말에 DTLS-SRTP · ICE · rtcp-mux SDP 를 준다(브라우저와 같다).
 */
interface VoiceMediaSession {
    /** 발신: 보낼 offer. */
    suspend fun createOffer(): String

    /** 착신: 받은 offer 에 대한 answer. */
    suspend fun createAnswer(offer: String): String

    /** 발신: 18x 의 SDP — 받기 전 소리(early media, RFC 3960)를 듣는 임시 answer(pranswer). 2xx 가 오면 [setRemoteAnswer]. 기본: 받기 전 소리를 듣지 않는다. */
    suspend fun setRemoteProvisionalAnswer(sdp: String) {}

    /** 발신: 2xx 의 answer. */
    suspend fun setRemoteAnswer(sdp: String)

    /** 지금까지 받은 음성 패킷 수. 모르면 null(그때는 받기 전 SDP 만으로 소리가 있다고 본다). */
    suspend fun receivedAudioPackets(): Int? = null

    /** 지금까지 보낸 음성 패킷 수. 모르면 null. 소리 끔이어도 무음 프레임을 보내므로 늘어난다 — 멈춰 있으면 오디오 장치가 돌지 않는 것이다. */
    suspend fun sentAudioPackets(): Int? = null

    fun setMuted(muted: Boolean)

    /** RFC 4733 전화 이벤트(DTMF). 0-9 * # A-D. */
    fun sendDigits(digits: String)

    fun close()
}

/**
 * 통화 미디어를 만드는 엔진. 오디오 포커스·경로(스피커·블루투스)는 SDK 밖이다 — 앱이 Core-Telecom 으로 다룬다.
 * 앱은 Core-Telecom 콜백에서 아래 훅을 부른다(iOS CallKit `didActivate`·`didDeactivate` 자리).
 */
interface VoiceMediaEngine {
    fun makeSession(iceServers: List<VoiceIceServer>): VoiceMediaSession

    /** 받기·걸기 직전에. 통화 오디오를 준비한다(켜는 것은 [audioSessionDidActivate]). */
    fun prepareAudioSession() {}

    /** 통화 오디오를 켤 때(Core-Telecom `onSetActive`·`addCall` 성공 뒤). 엔진은 여기서 마이크·재생을 연다. */
    fun audioSessionDidActivate() {}

    /** 통화 오디오를 끌 때(Core-Telecom `onSetInactive`·통화 끝). */
    fun audioSessionDidDeactivate() {}

    /** 통화 오디오가 켜져 있는가. */
    val isAudioEnabled: Boolean get() = true

    /** 통화 중인데 오디오가 꺼져 있거나 내 음성이 나가지 않을 때 다시 켠다. 켰으면 true. */
    fun recoverAudioSession(): Boolean = false
}
