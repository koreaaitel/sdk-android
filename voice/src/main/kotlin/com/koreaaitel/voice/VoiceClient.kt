package com.koreaaitel.voice

import com.koreaaitel.voice.transport.SIPTransport
import com.koreaaitel.voice.transport.WebSocketTransport
import com.koreaaitel.voice.ua.SIPUserAgent
import com.koreaaitel.voice.ua.UAConfig
import com.koreaaitel.voice.ua.UAEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executor
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** [VoiceClient] 의 일을 받는다. 기본으로 메인 스레드에서 부른다. */
interface VoiceClientDelegate {
    fun registrationStateDidChange(client: VoiceClient, state: VoiceRegistrationState) {}

    /** 푸시 없이 온 착신(앱이 연결돼 있을 때). 푸시로 온 착신은 [VoiceClient.handleIncomingPush] 가 돌려준 초대에 이어진다. */
    fun didReceive(client: VoiceClient, invite: CallInvite) {}

    /** 받기 전에 끝난 착신. Core-Telecom 통화를 그 이유로 끝낸다. */
    fun inviteDidEnd(client: VoiceClient, invite: CallInvite, reason: VoiceCallEndReason) {}

    fun callDidChange(client: VoiceClient, call: Call) {}
}

/**
 * 한국AI통신 음성 SDK 의 시작점. 설치 하나에(회선 자격마다) 하나를 둔다.
 *
 * 착신(RFC 8599):
 * 1. [register] — 받기를 켤 때·앱을 열 때·토큰이 바뀔 때.
 * 2. FCM 착신 푸시(`type=incoming_call`)를 받으면 [handleIncomingPush] 를 **바로** 부르고, 돌려받은 초대로 착신 화면을 띄운다.
 *    SDK 는 이어서 재등록하고, 엣지는 그 재등록을 보고 INVITE 를 보낸다.
 * 3. 사용자가 받으면 [CallInvite.accept]. INVITE 가 아직 안 왔으면 올 때까지 기다린다.
 *
 * 어느 스레드에서 불러도 된다. [delegate] 는 메인 스레드에서 부른다.
 */
class VoiceClient internal constructor(
    val credential: VoiceCredential,
    /** 설치마다 한 번 만들어 저장해 둔 값(RFC 5626 `+sip.instance`). */
    val instanceId: UUID,
    private val media: VoiceMediaEngine,
    private val uaConfig: UAConfig,
    private val makeTransport: (String) -> SIPTransport,
    private val callbackExecutor: Executor,
) {
    /**
     * @param instanceId 설치마다 한 번 만들어 저장해 둔 값(RFC 5626 `+sip.instance`).
     * @param media 보통 앱에 하나 둔 [WebRTCMediaEngine].
     */
    constructor(credential: VoiceCredential, instanceId: UUID, media: VoiceMediaEngine) : this(
        credential, instanceId, media, UAConfig(credential, instanceId), { WebSocketTransport(it) }, MainThreadExecutor,
    )

    @Volatile
    var delegate: VoiceClientDelegate? = null

    @Volatile
    var registrationState: VoiceRegistrationState = VoiceRegistrationState.Unregistered
        private set

    // 예상 못 한 예외가 앱을 죽이지 않게 한다(SDK 스레드의 처리되지 않은 예외는 프로세스를 끝낸다). 오류는 상태·이벤트로 알린다.
    private val scope = CoroutineScope(SupervisorJob() + VoiceThread.dispatcher + CoroutineExceptionHandler { _, _ -> })
    private var ua: SIPUserAgent? = null
    private var eventJob: Job? = null

    /** 여는 중인 연결([connectedUA]). 동시에 부른 쪽들이 이것 하나를 기다린다. */
    private var connecting: CompletableDeferred<SIPUserAgent>? = null
    private var push: VoicePushBinding? = null

    /** Call-ID(소문자) → 받기 전 초대. */
    private val invites = mutableMapOf<String, CallInvite>()
    private val calls = mutableMapOf<String, Call>()

    /** 푸시 뒤 INVITE 를 기다리는 여유(기한 뒤). */
    internal var inviteGrace: Duration = 2.seconds

    // 등록

    /** 연결(없으면)하고 등록한다. push 가 있으면 RFC 8599 바인딩을 함께 보낸다. */
    suspend fun register(push: VoicePushBinding?): VoiceRegistrationState = withContext(VoiceThread.dispatcher) {
        this@VoiceClient.push = push
        registerOnCurrentConnection(retry = true)
    }

    /**
     * 지금 연결(없으면 새로)로 등록한다. 그새 연결이 바뀌었으면(착신 푸시가 새로 열었다) 새 연결로 한 번 더 —
     * 버린 연결의 결과로 상태를 덮거나, 실패로 돌려주지 않는다.
     */
    private suspend fun registerOnCurrentConnection(retry: Boolean): VoiceRegistrationState {
        val ua = connectedUA()
        try {
            val state = ua.register(push)
            if (this.ua !== ua) {
                return if (retry) registerOnCurrentConnection(false) else registrationState
            }
            setRegistration(state)
            return state
        } catch (e: VoiceError) {
            if (this.ua !== ua) {
                return if (retry) registerOnCurrentConnection(false) else registrationState
            }
            setRegistration(VoiceRegistrationState.Failed(e))
            throw e
        }
    }

    /**
     * 푸시 바인딩만 바꾼다(등록은 하지 않는다). 꺼진 앱이 착신 푸시로 켜지면 등록 전에 푸시부터 오므로,
     * [handleIncomingPush] 전에 불러 두면 그 재등록이 RFC 8599 바인딩을 싣는다.
     */
    fun setPushBinding(push: VoicePushBinding?) = VoiceThread.run { this.push = push }

    /**
     * 착신 푸시 뒤의 재등록. 앱이 백그라운드에 있던 동안 OS 가 WebSocket 을 끊어도 SDK 는 그걸 알 수 없다 —
     * 멈춘 소켓으로 보낸 REGISTER 는 응답이 없고, 엣지는 재등록을 짧게(10초)만 기다린 뒤 이 기기 레그를 끝낸다.
     * 그래서 통화가 없으면 연결을 버리고 새로 열어 등록한다.
     */
    private suspend fun reregisterForIncomingPush() {
        // 이 연결로 이미 울리는 INVITE 가 있으면 그 연결은 살아 있다 — 버리면 그 착신을 잃는다.
        if (calls.isEmpty() && invites.values.none { it.hasSip }) dropConnection()
        runCatching { registerOnCurrentConnection(retry = true) }
    }

    /**
     * 통화·착신이 없으면 연결을 닫는다(등록 해제는 하지 않는다 — 착신은 푸시가 깨운다).
     * 앱이 백그라운드로 갈 때 부른다: OS 가 곧 소켓을 끊는데 SDK 는 그걸 알 수 없어, 다음에 쓸 때 멈춘 소켓을 잡는다.
     */
    suspend fun disconnectIfIdle() = withContext(VoiceThread.dispatcher) {
        if (calls.isNotEmpty() || invites.isNotEmpty()) return@withContext
        dropConnection()
    }

    /** 등록 해제 없이 연결만 버린다. 버린 연결이 닫히며 내는 이벤트는 받지 않는다. */
    private fun dropConnection() {
        val old = ua ?: return
        eventJob?.cancel()
        eventJob = null
        ua = null
        old.stop()
    }

    /** 등록 해제(해제 REGISTER 에는 pn-prid 를 싣지 않는다) 후 연결을 닫는다. */
    suspend fun unregister() = withContext(VoiceThread.dispatcher) {
        val ua = ua ?: return@withContext
        ua.unregister()
        ua.stop()
        this@VoiceClient.ua = null
        eventJob?.cancel()
        eventJob = null
        setRegistration(VoiceRegistrationState.Unregistered)
    }

    /**
     * 연결은 하나만 연다 — 여는 중에 또 부르면(앞으로 나오며 등록 + 착신 푸시 재등록) 같은 연결을 기다린다.
     * 둘이 따로 열면 INVITE 가 버려진 쪽으로 와서 받을 수 없게 된다.
     */
    private suspend fun connectedUA(): SIPUserAgent {
        ua?.let { return it }
        connecting?.let { return it.await() }
        val d = CompletableDeferred<SIPUserAgent>()
        connecting = d
        scope.launch {
            try {
                d.complete(openUA())
            } catch (e: Throwable) {
                d.completeExceptionally(e)
            } finally {
                if (connecting === d) connecting = null
            }
        }
        return d.await()
    }

    private suspend fun openUA(): SIPUserAgent {
        val ua = SIPUserAgent(uaConfig, makeTransport(credential.webSocketUrl), scope)
        val events = ua.eventStream()
        val job = scope.launch { for (e in events) handle(e) }
        try {
            ua.start()
        } catch (e: CancellationException) {
            job.cancel()
            throw e
        } catch (e: Exception) {
            job.cancel()
            throw VoiceError.Transport(e.toString())
        }
        eventJob = job
        this.ua = ua
        return ua
    }

    private fun setRegistration(s: VoiceRegistrationState) {
        registrationState = s
        callbackExecutor.execute { delegate?.registrationStateDidChange(this, s) }
    }

    // 착신

    /**
     * 착신 푸시(FCM `RemoteMessage.data`)를 받은 즉시 부른다. 착신 푸시가 아니면 null.
     * 기한이 지난 푸시면 `invite.isExpired` 가 true 다 — 착신 화면을 띄우지 않거나 바로 끝낸다.
     */
    fun handleIncomingPush(data: Map<String, Any?>): CallInvite? = VoiceThread.run {
        val p = VoicePushPayload.from(data) ?: return@run null
        val raw = (data["callUuid"] as? String) ?: p.callUuid.toString()
        val key = raw.lowercase()
        invites[key]?.let { return@run it }
        val invite = CallInvite(this, raw, p.callUuid, p.from, p.line, p.expiresAt)
        invites[key] = invite
        if (p.isExpired) {
            finishInvite(invite, VoiceCallEndReason.Expired)
            return@run invite
        }
        // 엣지는 이 설치 AoR 의 재등록을 기다린다 — 연결이 살아 보여도 새로 열어 다시 등록한다(reregisterForIncomingPush).
        scope.launch { reregisterForIncomingPush() }
        val waitMillis = java.time.Duration.between(Instant.now(), p.expiresAt).toMillis() + inviteGrace.inWholeMilliseconds
        scope.launch {
            delay(maxOf(0, waitMillis))
            val inv = invites[key] ?: return@launch
            if (inv.hasSip) return@launch
            finishInvite(inv, VoiceCallEndReason.Expired)
        }
        invite
    }

    private fun handle(e: UAEvent) {
        when (e) {
            is UAEvent.Registration -> setRegistration(e.state)
            is UAEvent.IncomingInvite -> {
                val key = e.callId.lowercase()
                val existing = invites[key]
                if (existing != null) {
                    existing.sipArrived()
                } else {
                    val uuid = VoicePushPayload.parseUuid(e.callId) ?: UUID.randomUUID()
                    val inv = CallInvite(this, e.callId, uuid, e.from, e.to, Instant.MAX)
                    invites[key] = inv
                    inv.sipArrived()
                    callbackExecutor.execute { delegate?.didReceive(this, inv) }
                }
            }
            is UAEvent.InviteEnded -> invites[e.callId.lowercase()]?.let { finishInvite(it, e.reason) }
            is UAEvent.CallConnected -> calls[e.callId.lowercase()]?.update(Call.State.Connected)
            is UAEvent.CallEnded -> {
                val key = e.callId.lowercase()
                calls.remove(key)?.ended(e.reason)
                invites[key]?.let { finishInvite(it, e.reason) }
            }
            UAEvent.TransportClosed -> {
                ua = null
                eventJob = null
                setRegistration(VoiceRegistrationState.Unregistered)
                val reason = VoiceCallEndReason.Failed(VoiceError.Transport("closed"))
                // INVITE 수신 후에는 만료 타이머 대신 SIP CANCEL을 기다리므로 연결 종료 시 직접 정리한다.
                invites.values.filter { it.hasSip }.forEach { finishInvite(it, reason) }
                for (call in calls.values) call.ended(reason)
                calls.clear()
            }
        }
    }

    internal fun finishInvite(inv: CallInvite, reason: VoiceCallEndReason) {
        val key = inv.callId.lowercase()
        if (invites[key] !== inv) return
        invites.remove(key)
        if (inv.endReason != null) return // INVITE 전 거절은 화면 종료를 이미 알렸다.
        inv.end(reason)
        callbackExecutor.execute { delegate?.inviteDidEnd(this, inv, reason) }
    }

    internal suspend fun accept(inv: CallInvite): Call {
        inv.waitForSip()
        val ua = ua
        val offer = ua?.inviteOffer(inv.callId)
        if (ua == null || invites[inv.callId.lowercase()] !== inv || offer == null) {
            throw VoiceError.InvalidState("invite gone")
        }
        val session = media.makeSession(credential.iceServers)
        val answer = try {
            session.createAnswer(offer)
        } catch (e: CancellationException) {
            session.close()
            throw e
        } catch (e: Exception) {
            session.close()
            ua.rejectInvite(inv.callId, 488, "Not Acceptable Here")
            throw VoiceError.Media(e.toString())
        }
        if (invites[inv.callId.lowercase()] !== inv) {
            session.close()
            throw VoiceError.InvalidState("invite gone")
        }
        val call = Call(this, inv.callId, inv.uuid, inv.from, inv.line, Call.Direction.INCOMING, session)
        invites.remove(inv.callId.lowercase())
        calls[inv.callId.lowercase()] = call
        call.update(Call.State.Connecting)
        try {
            ua.acceptInvite(inv.callId, answer)
        } catch (e: Exception) {
            // ICE 수집 중에 거절·CANCEL 로 초대가 없어졌다 — 미디어를 닫고 통화를 지운다(마이크를 잡은 채 남지 않게).
            calls.remove(inv.callId.lowercase())
            session.close()
            throw e
        }
        return call
    }

    internal suspend fun reject(inv: CallInvite) {
        if (inv.endReason != null || invites[inv.callId.lowercase()] !== inv) return
        val ua = ua
        if (inv.hasSip && ua != null) {
            ua.rejectInvite(inv.callId)
        } else {
            // INVITE 가 아직 안 왔다 — 오면 바로 거절하도록 표시만 하고, 화면은 지금 끝낸다.
            inv.rejectOnArrival = true
            finishInvite(inv, VoiceCallEndReason.Declined)
            invites[inv.callId.lowercase()] = inv
        }
    }

    internal fun rejectArrived(inv: CallInvite) {
        invites.remove(inv.callId.lowercase())
        val ua = ua ?: return
        scope.launch { ua.rejectInvite(inv.callId) }
    }

    // 발신

    /**
     * 발신. 바로 [Call] 을 돌려주고 진행은 [VoiceClientDelegate.callDidChange] 로 알린다.
     * @param to 받는 번호(국내 표기 또는 E.164 숫자).
     * @param callerId 발신번호. 이 SIP 자격에 허용된 번호여야 한다(엣지가 From user 를 검사한다).
     * @param uuid 통화 UUID. Core-Telecom 통화를 먼저 만들었으면 그 ID 를 넘긴다 — Call-ID 도 이 값에서 만든다.
     */
    @JvmOverloads
    fun connect(to: String, callerId: String, uuid: UUID = UUID.randomUUID()): Call = VoiceThread.run {
        val callId = uuid.toString().lowercase()
        val session = media.makeSession(credential.iceServers)
        val call = Call(this, callId, uuid, to, callerId, Call.Direction.OUTGOING, session)
        calls[callId] = call
        call.update(Call.State.Connecting)
        scope.launch { runOutgoing(call, session, to, callerId, callId) }
        call
    }

    private suspend fun runOutgoing(call: Call, session: VoiceMediaSession, destination: String, callerId: String, callId: String) {
        try {
            val ua = connectedUA()
            // 연결을 여는 동안 끊었다 — INVITE 를 보내지 않는다.
            if (call.state is Call.State.Ended) {
                calls.remove(callId)
                return
            }
            val offer = session.createOffer()
            // 받기 전 소리(183 + SDP, RFC 3960): 임시 answer(pranswer)로 먼저 적용해 그 소리를 듣는다. 적용은 하나씩
            // 차례로 — 최종 answer 는 앞선 pranswer 가 끝난 뒤에 건다. 같은 SDP 가 다시 와도(재전송) 한 번만.
            val early = EarlyMediaApplier(scope, session, call)
            val answer = ua.invite(destination, callerId, offer, callId) { _, sdp ->
                // 적용 순서는 응답이 온 순서 그대로 — 여기서 바로(동기) 줄을 세운다.
                if (sdp != null) early.apply(sdp)
                scope.launch { if (call.state == Call.State.Connecting) call.update(Call.State.Ringing) }
            }
            val earlySdp = early.settled()
            // 2xx 에 SDP 가 없으면(신뢰성 없는 183 만 answer 를 실었다) 받기 전 SDP 가 최종 answer 다.
            val final = if (answer.isEmpty()) earlySdp ?: answer else answer
            session.setRemoteAnswer(final)
            call.update(Call.State.Connected)
        } catch (e: CancellationException) {
            throw e
        } catch (e: VoiceError) {
            calls.remove(callId)
            if (e is VoiceError.Rejected) {
                call.ended(if (e.code == 487) VoiceCallEndReason.LocalHangup else VoiceCallEndReason.Rejected(e.code, e.reason))
            } else {
                call.ended(VoiceCallEndReason.Failed(e))
            }
        } catch (e: Exception) {
            calls.remove(callId)
            call.ended(VoiceCallEndReason.Failed(VoiceError.Media(e.toString())))
        }
    }

    internal suspend fun hangup(call: Call) {
        val ua = ua
        if (ua == null) {
            // 연결을 여는 중인 발신 — 끝난 것으로 두면 발신 작업이 INVITE 를 보내지 않는다.
            calls.remove(call.callId.lowercase())
            call.ended(VoiceCallEndReason.LocalHangup)
            return
        }
        ua.hangup(call.callId)
        if (calls.remove(call.callId.lowercase()) != null) call.ended(VoiceCallEndReason.LocalHangup)
    }

    internal fun notify(call: Call) {
        callbackExecutor.execute { delegate?.callDidChange(this, call) }
    }

    // 오디오(Core-Telecom)

    /** 받기·걸기 직전에 부른다. 통화 오디오를 준비한다. */
    fun prepareAudioSession() = media.prepareAudioSession()

    /** 통화 오디오를 켤 때 부른다(Core-Telecom 통화가 활성이 된 뒤 — iOS CallKit `didActivate` 자리). */
    fun audioSessionDidActivate() = media.audioSessionDidActivate()

    /** 통화 오디오를 끌 때 부른다(Core-Telecom 통화가 비활성·끝 — iOS CallKit `didDeactivate` 자리). */
    fun audioSessionDidDeactivate() = media.audioSessionDidDeactivate()

    /** 통화 오디오가 켜져 있는가. */
    val isAudioEnabled: Boolean get() = media.isAudioEnabled

    /** 통화 중 오디오가 꺼져 있거나 내 음성이 나가지 않을 때 다시 켠다([AudioStallDetector] 로 판정). 켰으면 true. */
    fun recoverAudioSession(): Boolean = media.recoverAudioSession()
}

/**
 * 발신 한 건의 받기 전 소리 적용(pranswer). 18x 콜백에서 동기로 줄을 세우고, 적용은 차례로 돈다.
 * [settled] 뒤로는 더 걸지 않는다 — 최종 answer 다음에 pranswer 가 걸리면 안 된다.
 * SDK 스레드에서만 쓴다.
 */
internal class EarlyMediaApplier(
    private val scope: CoroutineScope,
    private val session: VoiceMediaSession,
    private val call: Call,
) {
    /** pranswer 적용 줄. settled() 가 기다린다. */
    private var chain: Job? = null
    private var lastSdp: String? = null
    private var closed = false

    fun apply(sdp: String) {
        if (closed || sdp == lastSdp) return
        lastSdp = sdp
        val prev = chain
        chain = scope.launch {
            prev?.join()
            try {
                session.setRemoteProvisionalAnswer(sdp)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return@launch // 받기 전 소리를 못 열어도 통화는 계속 — 200 의 answer 로 연결된다.
            }
            // 소리 확인은 따로 돈다(settled 가 기다리지 않는다).
            scope.launch { watchAudio() }
        }
    }

    /**
     * 소리가 실제로 들어올 때 「받기 전 소리 있음」 — SDP 만 주고 RTP 를 안 보내는 상대(PBX 등)면 앱 연결음을 유지한다
     * (RFC 3960: 받기 전 소리가 없으면 단말이 연결음을 낸다). 받거나 끝나면 그만 본다. 최대 30초.
     */
    private suspend fun watchAudio() {
        repeat(150) {
            val state = call.state
            if (state != Call.State.Connecting && state != Call.State.Ringing) return
            val n = session.receivedAudioPackets()
            if (n != null && n == 0) {
                delay(200)
                return@repeat
            }
            call.markEarlyMedia()
            return
        }
    }

    /** 지금까지 줄 선 pranswer 적용이 끝날 때까지 기다리고 마지막 받기 전 SDP 를 돌려준다. 그 뒤 온 18x 는 걸지 않는다. */
    suspend fun settled(): String? {
        closed = true
        val sdp = lastSdp
        chain?.join()
        return sdp
    }
}
