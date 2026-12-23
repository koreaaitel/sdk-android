package com.koreaaitel.voice

import android.Manifest
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** 통화 상태. 앱의 통화 화면은 이 값에 맞춰 그린다. */
sealed interface VoiceCallPhase {
    /** 통화가 없다. [reason] 은 방금 끝난 통화의 이유, 아직 통화가 없었으면 null. */
    data class Idle(val reason: VoiceCallEndReason? = null) : VoiceCallPhase

    /** 거는 중. 상대가 아직 받지 않았다. */
    data object Connecting : VoiceCallPhase

    /** 통화 중. */
    data class Active(val since: Instant) : VoiceCallPhase
}

/**
 * 서버가 허가한 통화를 Android 시스템 통화로 건다. 마이크, 소리 경로, 통화 중 서비스를 맡는다. 화면은 앱이 만든다.
 *
 * 앱에 하나만 만들어 계속 쓴다. 메인 스레드에서 부른다. 착신을 직접 Core-Telecom 으로 다루는 앱은 통화 중에 함께 쓰지 않는다.
 */
class VoiceCalls internal constructor(
    private val media: VoiceMediaEngine,
    private val system: SystemCalls,
    private val hasMicrophone: () -> Boolean,
    private val makeClient: (VoiceCredential, UUID) -> VoiceClient,
    private val scope: CoroutineScope,
) {
    /**
     * @param notification 통화하는 동안 보여 줄 알림. 앱이 화면에서 사라져도 통화를 이어 가려면 필요하다.
     *   두 번째 값은 알림의 종료 버튼에 연결한다.
     */
    constructor(context: Context, notification: (number: String, hangUp: PendingIntent) -> Notification) :
        this(context.applicationContext, WebRTCMediaEngine(context.applicationContext), notification)

    private constructor(app: Context, media: VoiceMediaEngine, notification: (String, PendingIntent) -> Notification) : this(
        media, TelecomCalls(app, notification),
        { app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED },
        { credential, instanceId -> VoiceClient(credential, instanceId, media) },
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    )

    private val mutablePhase = MutableStateFlow<VoiceCallPhase>(VoiceCallPhase.Idle())
    val phase: StateFlow<VoiceCallPhase> = mutablePhase.asStateFlow()

    private val mutableSpeaker = MutableStateFlow(false)
    val isSpeakerOn: StateFlow<Boolean> = mutableSpeaker.asStateFlow()

    private val mutableMuted = MutableStateFlow(false)
    val isMuted: StateFlow<Boolean> = mutableMuted.asStateFlow()

    private class Current(val client: VoiceClient) {
        val ended = CompletableDeferred<VoiceCallEndReason>()
        var call: Call? = null
        var controls: SystemCalls.Controls? = null
    }
    private var current: Current? = null

    /**
     * 전화를 건다. 값은 허가 응답(`CallerCallAccess`)의 것을 그대로 넣는다.
     * @param callId 허가 응답의 통화 ID. 다른 값을 쓰면 서버가 받지 않는다.
     * @param instanceId 앱을 설치할 때 한 번 만들어 저장한 값.
     * @return 다른 통화 중이거나 마이크 권한이 없거나 허가 시간이 지났으면 false.
     */
    fun startCall(
        to: String, line: String, callId: UUID, expiresAt: Instant, credential: VoiceCredential, instanceId: UUID,
    ): Boolean {
        if (current != null || !hasMicrophone() || !expiresAt.isAfter(Instant.now()) || !DESTINATION.matches(to)) return false
        val mine = Current(makeClient(credential, instanceId))
        current = mine
        mutableMuted.value = false
        mutableSpeaker.value = false
        mutablePhase.value = VoiceCallPhase.Connecting
        mine.client.delegate = object : VoiceClientDelegate {
            override fun callDidChange(client: VoiceClient, call: Call) {
                scope.launch { changed(mine, call.state) }
            }
        }
        scope.launch {
            val failure = try {
                system.place(to, object : SystemCalls.Events {
                    override fun hangUp() = end(mine)
                    override fun audio(active: Boolean) = this@VoiceCalls.audio(mine, active)
                    override fun speaker(on: Boolean) { if (current === mine) mutableSpeaker.value = on }
                }) { controls ->
                    mine.controls = controls
                    if (!mine.ended.isCompleted) {
                        // 받기 전부터 마이크를 켠다. 서버는 이 폰과 소리가 오가는 것을 확인한 뒤에 상대에게 건다.
                        audio(mine, true)
                        mine.client.prepareAudioSession()
                        mine.call = mine.client.connect(to, line, callId)
                    }
                    controls.disconnect(mine.ended.await())
                }
                VoiceCallEndReason.LocalHangup
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                VoiceCallEndReason.Failed(VoiceError.InvalidState("system call: ${e.javaClass.simpleName}"))
            }
            // 시스템이 먼저 끝냈거나 시작하지 못했다.
            finish(mine, failure)
        }
        return true
    }

    private fun changed(mine: Current, state: Call.State) {
        if (current !== mine) return
        when (state) {
            Call.State.Connected -> if (mutablePhase.value == VoiceCallPhase.Connecting) {
                mutablePhase.value = VoiceCallPhase.Active(mine.call?.connectedAt ?: Instant.now())
                scope.launch { runCatching { mine.controls?.setActive() } }
            }
            is Call.State.Ended -> finish(mine, state.reason)
            else -> Unit
        }
    }

    private fun audio(mine: Current, active: Boolean) {
        if (current !== mine) return
        if (active) media.audioSessionDidActivate() else media.audioSessionDidDeactivate()
    }

    private fun end(mine: Current) {
        if (current === mine) finish(mine, VoiceCallEndReason.LocalHangup)
    }

    private fun finish(mine: Current, reason: VoiceCallEndReason) {
        mine.ended.complete(reason)
        if (current !== mine) return
        media.audioSessionDidDeactivate()
        // 바로 다시 걸면 엔진이 마이크를 켠다. 그 소리가 이 통화로 새지 않게 먼저 닫는다.
        mine.call?.closeMedia()
        current = null
        mutableSpeaker.value = false
        mutableMuted.value = false
        mutablePhase.value = VoiceCallPhase.Idle(reason)
        scope.launch {
            runCatching { mine.call?.hangup() }
            // 종료 신호가 나갈 시간을 준 뒤 이 통화 전용 연결을 닫는다.
            delay(2_000)
            mine.client.disconnectIfIdle()
        }
    }

    /** 전화를 끊는다. 거는 중에도 쓸 수 있다. */
    fun end() { current?.let(::end) }

    fun setMuted(muted: Boolean) {
        val call = current?.call ?: return
        mutableMuted.value = muted
        call.setMuted(muted)
    }

    /** 통화 중 키패드 입력. 숫자, *, # 을 보낸다. */
    fun sendDigits(digits: String) {
        if (mutablePhase.value is VoiceCallPhase.Active && DIGITS.matches(digits)) current?.call?.sendDigits(digits)
    }

    /** 바뀐 결과는 [isSpeakerOn] 으로 온다. */
    fun setSpeaker(on: Boolean) {
        val controls = current?.controls ?: return
        scope.launch { runCatching { controls.setSpeaker(on) } }
    }

    private companion object {
        val DESTINATION = Regex("[0-9]{3,15}")
        val DIGITS = Regex("[0-9*#]+")
    }
}

/** Android 시스템 통화와의 경계. */
internal interface SystemCalls {
    interface Events {
        /** 알림, 자동차, 이어폰 등 시스템 쪽에서 끊었다. */
        fun hangUp()
        fun audio(active: Boolean)
        fun speaker(on: Boolean)
    }
    interface Controls {
        suspend fun setActive()
        suspend fun setSpeaker(on: Boolean)
        suspend fun disconnect(reason: VoiceCallEndReason)
    }

    /** 시스템 통화가 끝날 때까지 돌아오지 않는다. 만들지 못하면 예외. */
    suspend fun place(number: String, events: Events, started: suspend (Controls) -> Unit)
}
