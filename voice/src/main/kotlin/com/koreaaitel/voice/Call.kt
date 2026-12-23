package com.koreaaitel.voice

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withContext
import java.time.Instant
import java.util.UUID

/** 받기 전 착신 하나. 푸시로 먼저 만들어지고, INVITE 가 오면 이어진다. */
class CallInvite internal constructor(
    private val client: VoiceClient,
    internal val callId: String,
    /** Core-Telecom 통화 ID 로 쓴다. 푸시 `callUuid` = 그 레그 INVITE 의 Call-ID. */
    val uuid: UUID,
    val from: String?,
    /** 걸려 온 회선. */
    val line: String?,
    val expiresAt: Instant,
) {
    @Volatile
    var endReason: VoiceCallEndReason? = null
        private set

    internal var hasSip = false
        private set
    internal var rejectOnArrival = false
    private var sipSignal = CompletableDeferred<Unit>()

    val isExpired: Boolean get() = endReason == VoiceCallEndReason.Expired || !expiresAt.isAfter(Instant.now())

    /** 받기. INVITE 가 아직 안 왔으면 올 때까지(기한까지) 기다린다. */
    suspend fun accept(): Call = withContext(VoiceThread.dispatcher) { client.accept(this@CallInvite) }

    /** 이 기기에서만 거절(603). 다른 기기는 계속 울린다. */
    suspend fun reject() = withContext(VoiceThread.dispatcher) { client.reject(this@CallInvite) }

    internal fun sipArrived() {
        hasSip = true
        if (rejectOnArrival) {
            client.rejectArrived(this)
            return
        }
        sipSignal.complete(Unit)
    }

    internal suspend fun waitForSip() {
        if (hasSip) return
        endReason?.let { throw endError(it) }
        sipSignal.await()
    }

    internal fun end(reason: VoiceCallEndReason) {
        if (endReason != null) return
        endReason = reason
        if (!hasSip) sipSignal.completeExceptionally(endError(reason))
    }

    private fun endError(r: VoiceCallEndReason): VoiceError =
        if (r == VoiceCallEndReason.Expired) VoiceError.Timeout else VoiceError.InvalidState("invite ended")
}

/** 성립 중이거나 성립한 통화 하나. */
class Call internal constructor(
    private val client: VoiceClient,
    internal val callId: String,
    val uuid: UUID,
    /** 상대 번호. */
    val remote: String?,
    /** 착신: 걸려 온 회선 · 발신: 발신번호. */
    val line: String?,
    val direction: Direction,
    internal val media: VoiceMediaSession,
) {
    enum class Direction { INCOMING, OUTGOING }

    sealed interface State {
        data object Connecting : State

        /** 발신: 상대가 울리는 중(180/183). */
        data object Ringing : State
        data object Connected : State
        data class Ended(val reason: VoiceCallEndReason) : State
    }

    @Volatile
    var state: State = State.Connecting
        private set

    @Volatile
    var isMuted: Boolean = false
        private set

    @Volatile
    var connectedAt: Instant? = null
        private set

    /**
     * 발신: 상대 망이 받기 전 소리(183 + SDP — 통신사 연결음·컬러링·안내)를 보내 그 소리가 재생 중이다.
     * false 인 채 [State.Ringing] 이면 소리가 없다 — 앱이 직접 연결음을 들려준다(RFC 3960 §2.1).
     */
    @Volatile
    var hasEarlyMedia: Boolean = false
        private set

    fun setMuted(muted: Boolean) = VoiceThread.run {
        isMuted = muted
        media.setMuted(muted)
        client.notify(this)
    }

    /** DTMF(RFC 4733). ARS 메뉴 등. */
    fun sendDigits(digits: String) = VoiceThread.run { media.sendDigits(digits) }

    /** 지금까지 보낸 음성 패킷 수(모르면 null). 통화 중 이 값이 늘지 않으면 오디오 장치가 돌지 않는 것이다 — [AudioStallDetector] 로 판정한다. */
    suspend fun sentAudioPackets(): Int? = media.sentAudioPackets()

    suspend fun hangup() = withContext(VoiceThread.dispatcher) {
        if (state is State.Ended) return@withContext
        // 종료 신호의 응답을 기다리는 동안 마이크가 나가지 않게 음성부터 닫는다.
        closeMedia()
        client.hangup(this@Call)
    }

    /** 종료 신호를 주고받는 동안에도 마이크가 나가지 않게 음성부터 닫는다. 이어서 [hangup] 을 부른다. */
    internal fun closeMedia() = VoiceThread.run { media.close() }

    internal fun markEarlyMedia() {
        if (hasEarlyMedia || (state != State.Connecting && state != State.Ringing)) return
        hasEarlyMedia = true
        client.notify(this)
    }

    internal fun update(s: State) {
        if (state is State.Ended) return
        state = s
        if (s == State.Connected && connectedAt == null) connectedAt = Instant.now()
        client.notify(this)
    }

    internal fun ended(reason: VoiceCallEndReason) {
        if (state is State.Ended) return
        state = State.Ended(reason)
        media.close()
        client.notify(this)
    }
}
