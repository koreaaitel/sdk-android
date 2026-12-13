package com.koreaaitel.voice.ua

import com.koreaaitel.voice.KoreaAITelVoice
import com.koreaaitel.voice.VoiceCallEndReason
import com.koreaaitel.voice.VoiceCredential
import com.koreaaitel.voice.VoiceError
import com.koreaaitel.voice.VoicePushBinding
import com.koreaaitel.voice.VoiceRegistrationState
import com.koreaaitel.voice.sip.DigestAuth
import com.koreaaitel.voice.sip.DigestChallenge
import com.koreaaitel.voice.sip.DigestCredentials
import com.koreaaitel.voice.sip.SIPHeaders
import com.koreaaitel.voice.sip.SIPIdentifiers
import com.koreaaitel.voice.sip.SIPMessage
import com.koreaaitel.voice.sip.SIPNameAddr
import com.koreaaitel.voice.sip.SIPURI
import com.koreaaitel.voice.transport.SIPTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.UUID
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** UA 가 바깥(공개 API)으로 내보내는 일. */
internal sealed interface UAEvent {
    data class Registration(val state: VoiceRegistrationState) : UAEvent

    /** 새 착신 INVITE. callId 는 푸시의 callUuid 와 같다. */
    data class IncomingInvite(val callId: String, val from: String?, val to: String?) : UAEvent

    /** 받기 전에 끝난 착신(CANCEL 등). */
    data class InviteEnded(val callId: String, val reason: VoiceCallEndReason) : UAEvent

    /** 다이얼로그가 성립했다(착신 200 에 ACK, 발신 2xx). */
    data class CallConnected(val callId: String) : UAEvent
    data class CallEnded(val callId: String, val reason: VoiceCallEndReason) : UAEvent
    data object TransportClosed : UAEvent
}

internal data class UAConfig(
    val credential: VoiceCredential,
    /** RFC 5626 `+sip.instance` — 설치마다 고정. 엣지는 이것과 AoR 로 기기를 본다. */
    val instanceId: UUID,
    val userAgent: String = "KoreaAITelVoice-Android/${KoreaAITelVoice.VERSION}",
    /** 요청한 등록 만료(초). 앱이 잠들어 있어도 푸시 바인딩이 살아 있도록 길게 둔다(RFC 8599 §5). 엣지가 줄이면 그 값으로 갱신한다. */
    val registerExpires: Int = 604_800,
    /** RFC 3261 T1. */
    val t1: Duration = 500.milliseconds,
    val t2: Duration = 4.seconds,
)

/**
 * SIP UA 코어. 연결 하나(WSS) 위에서 등록·착신(UAS)·발신(UAC)·다이얼로그를 다룬다.
 * WSS 는 신뢰 전송이라 요청 재전송은 없다. 예외는 RFC 3261 §13.3.1.4 의 2xx 재전송(ACK 를 받을 때까지).
 * 모든 함수는 SDK 스레드([com.koreaaitel.voice.VoiceThread])에서만 부른다 — [scope] 도 그 스레드에서 돈다.
 */
internal class SIPUserAgent(
    val config: UAConfig,
    private val transport: SIPTransport,
    private val scope: CoroutineScope,
) {
    private val localHost = SIPIdentifiers.invalidHost()
    private var events: Channel<UAEvent>? = null
    private var readLoop: Job? = null

    // 클라이언트 트랜잭션: 맨 위 Via branch|메서드 → 기다리는 쪽.
    private val pending = mutableMapOf<String, PendingRequest>()

    // 성립한 다이얼로그: Call-ID → 다이얼로그.
    private val dialogs = mutableMapOf<String, Dialog>()

    // 받기 전 착신: Call-ID → 서버 INVITE.
    private val invites = mutableMapOf<String, ServerInvite>()

    // 발신 중(최종 응답 전): Call-ID → 클라이언트 INVITE.
    private val outgoing = mutableMapOf<String, ClientInvite>()

    /** INVITE 를 보내기 전에 끊은 발신 Call-ID. 끊기와 INVITE 가 엇갈려도 INVITE 가 나가지 않게 한다. */
    private val abandonedOutgoing = mutableSetOf<String>()

    // 등록
    private val registerCallId = SIPIdentifiers.callId()
    private var registerCSeq = 0L
    private var registerRefresh: Job? = null
    private var push: VoicePushBinding? = null
    private var authCache: AuthCache? = null

    private data class AuthCache(val challenge: DigestChallenge, val header: String, val count: Long)

    fun eventStream(): ReceiveChannel<UAEvent> = Channel<UAEvent>(Channel.UNLIMITED).also { events = it }

    private fun emit(e: UAEvent) {
        events?.trySend(e)
    }

    // 연결

    suspend fun start() {
        if (readLoop != null) return
        val stream = transport.incoming()
        transport.connect()
        readLoop = scope.launch {
            for (text in stream) receive(text)
            transportDidClose()
        }
    }

    fun stop() {
        registerRefresh?.cancel()
        readLoop?.cancel()
        readLoop = null
        // 기다리던 요청은 바로 끝낸다(안 그러면 Timer F·B 까지 매달린다).
        for (p in pending.values) {
            p.timeout?.cancel()
            p.deferred.completeExceptionally(VoiceError.Transport("closed"))
        }
        pending.clear()
        abandonedOutgoing.clear()
        transport.close()
    }

    private fun transportDidClose() {
        readLoop = null
        registerRefresh?.cancel()
        for (p in pending.values) p.deferred.completeExceptionally(VoiceError.Transport("closed"))
        pending.clear()
        emit(UAEvent.TransportClosed)
    }

    // 받은 메시지

    suspend fun receive(text: String) {
        val msg = runCatching { SIPMessage.parse(text) }.getOrNull() ?: return
        if (msg.isRequest) handleRequest(msg) else handleResponse(msg)
    }

    private suspend fun handleResponse(r: SIPMessage) {
        val branch = r.topViaBranch ?: return
        val code = r.statusCode ?: return
        val method = r.cseq?.method ?: return
        // CANCEL 응답은 INVITE 와 같은 branch 로 온다 — 메서드까지 같아야 짝이다(RFC 3261 §17.1.3).
        val key = txKey(branch, method)
        val p = pending[key]
        if (p != null) {
            if (code < 200) {
                // INVITE 는 1xx 를 받으면 Timer B 를 멈춘다 — 그 뒤로는 울리는 동안 최종 응답을 기다린다.
                if (method == "INVITE") {
                    p.timeout?.cancel()
                    p.timeout = null
                }
                p.onProvisional?.invoke(r)
                return
            }
            pending.remove(key)
            p.timeout?.cancel()
            p.deferred.complete(r)
            return
        }
        // 이미 최종 응답을 넘긴 INVITE 의 늦은 2xx: 재전송이면 ACK 를 다시, 다른 to-tag(포킹)면 ACK 후 BYE(RFC 3261 §13.2.2.4).
        val callId = r.callId
        if (code in 200..299 && method == "INVITE" && callId != null) handleLate2xx(r, callId)
    }

    private suspend fun handleRequest(req: SIPMessage) {
        val method = req.method ?: return
        val callId = req.callId ?: return
        when (method) {
            "INVITE" -> if (req.toTag == null) handleNewInvite(req, callId) else handleReInvite(req, callId)
            "ACK" -> handleAck(callId)
            "CANCEL" -> handleCancel(req, callId)
            "BYE" -> handleBye(req, callId)
            "OPTIONS", "UPDATE", "INFO", "NOTIFY" -> respond(req, 200, "OK")
            else -> respond(req, 405, "Method Not Allowed", listOf("Allow" to ALLOW))
        }
    }

    // 보내기

    private suspend fun send(m: SIPMessage) {
        runCatching { transport.send(m.serialized()) }
    }

    /** 요청 하나를 보내고 최종 응답을 기다린다(Timer B/F = 64·T1). */
    private suspend fun request(m: SIPMessage, onProvisional: ((SIPMessage) -> Unit)? = null): SIPMessage {
        val viaBranch = m.topViaBranch
        val method = m.method
        if (viaBranch == null || method == null) throw VoiceError.InvalidState("no branch")
        val key = txKey(viaBranch, method)
        val deferred = CompletableDeferred<SIPMessage>()
        val timeout = scope.launch {
            delay(config.t1 * 64)
            expire(key)
        }
        pending[key] = PendingRequest(deferred, onProvisional, timeout)
        scope.launch { send(m) }
        return deferred.await()
    }

    private fun expire(key: String) {
        val p = pending.remove(key) ?: return
        p.deferred.completeExceptionally(VoiceError.Timeout)
    }

    private fun via(branch: String = SIPIdentifiers.branch()): String =
        "SIP/2.0/${transport.viaTransport} $localHost;branch=$branch;rport"

    private val aorUri: String get() = "sip:${config.credential.username}@${config.credential.realm}"

    private val contactUri: String
        get() = "sip:${config.credential.username}@$localHost;transport=${transport.contactTransport}"

    /** 요청에 대한 응답(RFC 3261 §8.2.6). Via·From·Call-ID·CSeq 를 복사하고 To 에 tag 를 붙인다. */
    private fun response(req: SIPMessage, code: Int, reason: String, toTag: String?): SIPMessage {
        val h = SIPHeaders()
        for (v in req.headers.lines("Via")) h.add("Via", v)
        req.headers.first("From")?.let { h.add("From", it) }
        req.headers.first("To")?.let(SIPNameAddr::parse)?.let { to ->
            if (toTag != null && to.param("tag") == null) to.params.set("tag", toTag)
            h.add("To", to.toString())
        }
        req.callId?.let { h.add("Call-ID", it) }
        req.headers.first("CSeq")?.let { h.add("CSeq", it) }
        h.add("User-Agent", config.userAgent)
        return SIPMessage(SIPMessage.StartLine.Response(code, reason), h)
    }

    private suspend fun respond(req: SIPMessage, code: Int, reason: String, extra: List<Pair<String, String>> = emptyList()) {
        val r = response(req, code, reason, dialogs[req.callId ?: ""]?.localTag ?: SIPIdentifiers.tag())
        for ((k, v) in extra) r.headers.add(k, v)
        send(r)
    }

    /** 401/407 에 맞춰 Authorization 을 붙인다. 같은 challenge 를 다시 쓰면 nc 를 올린다. */
    private fun authorize(m: SIPMessage, challengeResponse: SIPMessage): Boolean {
        val header = if (challengeResponse.statusCode == 407) "Proxy-Authenticate" else "WWW-Authenticate"
        val authHeader = if (challengeResponse.statusCode == 407) "Proxy-Authorization" else "Authorization"
        // 인증 헤더 값 안에는 쉼표가 있다 — 줄 단위로 읽는다(values 는 쉼표로 나눈다).
        val raw = challengeResponse.headers.lines(header).firstOrNull { it.lowercase().startsWith("digest") } ?: return false
        val ch = DigestChallenge.parse(raw) ?: return false
        if (!ch.supported) return false
        // 자격의 realm 이 아닌 challenge 에는 답하지 않는다. 엣지(Kamailio)는 요청 호스트 = 회선 realm 으로만 묻는다.
        if (!ch.realm.equals(config.credential.realm, ignoreCase = true)) return false
        val method = m.method ?: return false
        val uri = m.requestUri ?: return false
        val cache = authCache
        val count = if (cache != null && cache.challenge.nonce == ch.nonce) cache.count + 1 else 1
        val value = DigestAuth.authorization(
            ch,
            DigestCredentials(config.credential.username, config.credential.password),
            method, uri, count,
        )
        m.headers.set(authHeader, value)
        authCache = AuthCache(ch, authHeader, count)
        return true
    }

    // 등록

    /** REGISTER. push 가 있으면 RFC 8599 파라미터를 Contact 에 싣는다. expires=0 이면 해제(해제에는 pn-prid 를 싣지 않는다). */
    suspend fun register(push: VoicePushBinding?): VoiceRegistrationState {
        this.push = push
        emit(UAEvent.Registration(VoiceRegistrationState.Registering))
        val state = sendRegister(config.registerExpires)
        emit(UAEvent.Registration(state))
        return state
    }

    suspend fun unregister() {
        registerRefresh?.cancel()
        runCatching { sendRegister(0) }
        emit(UAEvent.Registration(VoiceRegistrationState.Unregistered))
    }

    private fun registerContact(expires: Int): String {
        var uri = contactUri
        val push = push
        if (push != null && expires > 0) {
            uri += ";pn-provider=${push.provider.rawValue};pn-param=${push.param};pn-prid=${push.token}"
        } else if (push != null) {
            uri += ";pn-provider=${push.provider.rawValue};pn-param=${push.param}"
        }
        return "<$uri>;+sip.instance=\"<urn:uuid:${config.instanceId.toString().lowercase()}>\";reg-id=1;expires=$expires"
    }

    private fun buildRegister(expires: Int): SIPMessage {
        registerCSeq += 1
        val h = SIPHeaders()
        h.add("Via", via())
        h.add("Max-Forwards", "70")
        h.add("From", "<$aorUri>;tag=${SIPIdentifiers.tag()}")
        h.add("To", "<$aorUri>")
        h.add("Call-ID", registerCallId)
        h.add("CSeq", "$registerCSeq REGISTER")
        h.add("Contact", registerContact(expires))
        h.add("Expires", "$expires")
        h.add("Allow", ALLOW)
        h.add("User-Agent", config.userAgent)
        return SIPMessage(SIPMessage.StartLine.Request("REGISTER", "sip:${config.credential.realm}"), h)
    }

    private suspend fun sendRegister(expires: Int): VoiceRegistrationState {
        var req = buildRegister(expires)
        var resp = request(req)
        var attempts = 0
        while (resp.statusCode == 401 || resp.statusCode == 407) {
            attempts += 1
            // 같은 nonce 로 또 401 이면 비밀번호가 틀린 것이다(stale 은 예외).
            val challenge = resp.headers.lines(if (resp.statusCode == 407) "Proxy-Authenticate" else "WWW-Authenticate")
                .firstOrNull()?.let(DigestChallenge::parse)
            if (attempts > 2 || (attempts > 1 && challenge?.stale != true && challenge?.nonce == authCache?.challenge?.nonce)) {
                throw VoiceError.AuthenticationFailed
            }
            req = buildRegister(expires)
            if (!authorize(req, resp)) throw VoiceError.AuthenticationFailed
            resp = request(req)
        }
        val code = resp.statusCode ?: 0
        if (code !in 200..299) throw VoiceError.Rejected(code, resp.reason)
        if (expires == 0) return VoiceRegistrationState.Unregistered
        val granted = grantedExpires(resp) ?: expires
        val pushOk = resp.headers.values("Feature-Caps").any { it.contains("+sip.pns") }
        scheduleRefresh(granted)
        return VoiceRegistrationState.Registered(granted.toLong(), pushOk)
    }

    /** 200 OK 의 Contact 중 우리 것의 expires(RFC 3261 §10.2.4), 없으면 Expires 헤더. */
    private fun grantedExpires(resp: SIPMessage): Int? {
        for (c in resp.headers.values("Contact")) {
            val na = SIPNameAddr.parse(c) ?: continue
            val uri = SIPURI.parse(na.uri) ?: continue
            if (uri.host.lowercase() == localHost ||
                na.param("+sip.instance")?.contains(config.instanceId.toString().lowercase()) == true
            ) {
                na.param("expires")?.toIntOrNull()?.let { return it }
            }
        }
        return resp.headers.first("Expires")?.trim()?.toIntOrNull()
    }

    /** 연결이 살아 있는 동안 만료 전에 갱신한다(엣지가 줄여 준 값이 있으면 그 값 기준). */
    private fun scheduleRefresh(granted: Int) {
        registerRefresh?.cancel()
        val delaySeconds = maxOf(30.0, granted - minOf(granted * 0.15, 300.0))
        registerRefresh = scope.launch {
            delay((delaySeconds * 1000).toLong())
            if (!isActive) return@launch
            // 다음 갱신 예약이 지금 돌고 있는 이 작업을 취소하지 않게 비운다.
            registerRefresh = null
            runCatching { register(push) }
        }
    }

    // 착신(UAS)

    private suspend fun handleNewInvite(req: SIPMessage, callId: String) {
        val existing = invites[callId]
        if (existing != null) {
            // 같은 INVITE 재전송 — 마지막 응답을 다시 보낸다.
            existing.lastResponse?.let { send(it) }
            return
        }
        val inv = ServerInvite(req, SIPIdentifiers.tag())
        invites[callId] = inv
        val ringing = response(req, 180, "Ringing", inv.localTag)
        addDialogHeaders(ringing, req)
        inv.lastResponse = ringing
        send(ringing)
        val from = req.headers.first("From")?.let(SIPNameAddr::parse)?.let { SIPURI.parse(it.uri)?.user }
        val to = req.headers.first("To")?.let(SIPNameAddr::parse)?.let { SIPURI.parse(it.uri)?.user }
        emit(UAEvent.IncomingInvite(callId, from, to))
    }

    /** 다이얼로그를 만드는 응답(18x·2xx)에는 Record-Route 를 그대로 돌려주고 Contact 를 싣는다(RFC 3261 §12.1.1). */
    private fun addDialogHeaders(r: SIPMessage, req: SIPMessage) {
        for (rr in req.headers.lines("Record-Route")) r.headers.add("Record-Route", rr)
        r.headers.add("Contact", "<$contactUri>")
        r.headers.add("Allow", ALLOW)
    }

    fun inviteOffer(callId: String): String? = invites[callId]?.request?.body

    fun hasInvite(callId: String): Boolean = invites.containsKey(callId)

    /** 받기: answer SDP 로 200 OK. ACK 가 올 때까지 T1 부터 두 배로(T2 상한) 다시 보낸다. 64·T1 안에 안 오면 BYE. */
    suspend fun acceptInvite(callId: String, answerSdp: String) {
        val inv = invites[callId]
        if (inv == null || inv.answered) throw VoiceError.InvalidState("no pending invite")
        inv.answered = true
        val ok = response(inv.request, 200, "OK", inv.localTag)
        addDialogHeaders(ok, inv.request)
        ok.headers.add("Content-Type", "application/sdp")
        ok.body = answerSdp
        inv.lastResponse = ok

        val req = inv.request
        val remoteTarget = req.headers.first("Contact")?.let(SIPNameAddr::parse)?.uri
            ?: req.headers.first("From")?.let(SIPNameAddr::parse)?.uri ?: ""
        dialogs[callId] = Dialog(
            callId = callId,
            localTag = inv.localTag,
            remoteTag = req.fromTag ?: "",
            localUri = req.headers.first("To")?.let(SIPNameAddr::parse)?.uri ?: aorUri,
            remoteUri = req.headers.first("From")?.let(SIPNameAddr::parse)?.uri ?: "",
            remoteTarget = remoteTarget,
            routeSet = req.headers.values("Record-Route"),
            localCSeq = Random.nextLong(1, 10_001),
            confirmed = false,
            localSdp = answerSdp,
        )
        send(ok)
        val t1 = config.t1
        val t2 = config.t2
        inv.retransmit = scope.launch {
            var interval = t1
            var elapsed = Duration.ZERO
            while (elapsed < t1 * 64) {
                delay(interval)
                elapsed += interval
                interval = minOf(interval * 2, t2)
                resend200(callId)
            }
            ackTimeout(callId)
        }
    }

    private suspend fun resend200(callId: String) {
        invites[callId]?.lastResponse?.let { send(it) }
    }

    private suspend fun ackTimeout(callId: String) {
        if (!invites.containsKey(callId)) return
        invites.remove(callId)
        runCatching { sendBye(callId) }
        emit(UAEvent.CallEnded(callId, VoiceCallEndReason.Failed(VoiceError.Timeout)))
    }

    /** 거절(603 Decline 등). 이 레그만 끝난다 — 다른 기기는 계속 울린다. */
    suspend fun rejectInvite(callId: String, code: Int = 603, reason: String = "Decline") {
        val inv = invites[callId] ?: return
        if (inv.answered) return // 200 OK 후 ACK 대기 중인 상태를 유지한다.
        invites.remove(callId)
        send(response(inv.request, code, reason, inv.localTag))
        emit(UAEvent.InviteEnded(callId, VoiceCallEndReason.Declined))
    }

    private fun handleAck(callId: String) {
        val inv = invites[callId] ?: return
        // non-2xx 의 ACK 는 흡수한다. 2xx 의 ACK 면 다이얼로그 성립.
        inv.retransmit?.cancel()
        invites.remove(callId)
        val d = dialogs[callId]
        if (inv.answered && d != null) {
            d.confirmed = true
            emit(UAEvent.CallConnected(callId))
        }
    }

    private suspend fun handleCancel(req: SIPMessage, callId: String) {
        // CANCEL 은 그 자체로 200, 대상 INVITE 는 487(RFC 3261 §9.2). 이미 받았으면 CANCEL 만 200.
        send(response(req, 200, "OK", null))
        val inv = invites[callId] ?: return
        if (inv.request.topViaBranch != req.topViaBranch || inv.answered) return
        invites.remove(callId)
        send(response(inv.request, 487, "Request Terminated", inv.localTag))
        emit(UAEvent.InviteEnded(callId, cancelReason(req)))
    }

    private suspend fun handleReInvite(req: SIPMessage, callId: String) {
        val d = dialogs[callId]
        if (d == null) {
            respond(req, 481, "Call/Transaction Does Not Exist")
            return
        }
        // 미디어 재협상은 아직 하지 않는다 — 지금 SDP 로 답한다(세션 타이머 갱신·hold 해제 등).
        val ok = response(req, 200, "OK", d.localTag)
        addDialogHeaders(ok, req)
        ok.headers.add("Content-Type", "application/sdp")
        ok.body = d.localSdp
        send(ok)
    }

    private suspend fun handleBye(req: SIPMessage, callId: String) {
        if (!dialogs.containsKey(callId)) {
            respond(req, 481, "Call/Transaction Does Not Exist")
            return
        }
        dialogs.remove(callId)
        invites[callId]?.retransmit?.cancel()
        invites.remove(callId)
        respond(req, 200, "OK")
        emit(UAEvent.CallEnded(callId, VoiceCallEndReason.RemoteHangup))
    }

    // 다이얼로그 안 요청

    private fun inDialogRequest(method: String, d: Dialog): SIPMessage {
        d.localCSeq += 1
        val h = SIPHeaders()
        h.add("Via", via())
        h.add("Max-Forwards", "70")
        // 루즈 라우팅만 가정한다(엣지 Record-Route 는 ;lr). Request-URI = 상대 Contact.
        for (r in d.routeSet) h.add("Route", r)
        h.add("From", "<${d.localUri}>;tag=${d.localTag}")
        h.add("To", "<${d.remoteUri}>;tag=${d.remoteTag}")
        h.add("Call-ID", d.callId)
        h.add("CSeq", "${d.localCSeq} $method")
        h.add("User-Agent", config.userAgent)
        return SIPMessage(SIPMessage.StartLine.Request(method, d.remoteTarget), h)
    }

    suspend fun sendBye(callId: String): SIPMessage? {
        val d = dialogs.remove(callId) ?: return null
        val bye = inDialogRequest("BYE", d)
        var resp = request(bye)
        if (resp.statusCode == 401 || resp.statusCode == 407) {
            if (authorize(bye, resp)) {
                bye.headers.set("Via", via())
                d.localCSeq += 1
                bye.headers.set("CSeq", "${d.localCSeq} BYE")
                resp = request(bye)
            }
        }
        return resp
    }

    /** 이쪽에서 끊기. 받기 전 착신이면 거절, 발신 중이면 CANCEL, 통화 중이면 BYE. */
    suspend fun hangup(callId: String) {
        val inv = invites[callId]
        if (inv != null && !inv.answered) {
            rejectInvite(callId)
            return
        }
        if (outgoing.containsKey(callId)) {
            cancelOutgoing(callId)
            return
        }
        // 아직 INVITE 를 보내지 않은 발신(오퍼를 만드는 중) — 곧 올 INVITE 를 막는다.
        if (!dialogs.containsKey(callId) && !invites.containsKey(callId)) abandonedOutgoing.add(callId)
        invites[callId]?.retransmit?.cancel()
        invites.remove(callId)
        runCatching { sendBye(callId) }
        emit(UAEvent.CallEnded(callId, VoiceCallEndReason.LocalHangup))
    }

    // 발신(UAC)

    /**
     * 발신. INVITE 를 보내고 2xx 까지 기다린다. 401/407 은 한 번 인증해 다시 보낸다. 2xx 면 ACK 하고 answer SDP 를 돌려준다.
     * 1xx(180 이상)마다 `onProvisional(상태 코드, SDP 본문 또는 null)` — 183 + SDP 는 받기 전 소리(RFC 3960 early media)다.
     * 돌려주는 값은 2xx 의 SDP(본문이 없으면 빈 문자열 — 호출부가 받기 전 SDP 를 최종 answer 로 쓴다).
     */
    suspend fun invite(
        destination: String,
        callerId: String,
        offerSdp: String,
        callId: String,
        onProvisional: (Int, String?) -> Unit,
    ): String {
        val target = "sip:$destination@${config.credential.realm}"
        val from = "<sip:$callerId@${config.credential.realm}>;tag=${SIPIdentifiers.tag()}"
        var cseq = 1L
        fun build(): SIPMessage {
            val h = SIPHeaders()
            h.add("Via", via())
            h.add("Max-Forwards", "70")
            h.add("From", from)
            h.add("To", "<$target>")
            h.add("Call-ID", callId)
            h.add("CSeq", "$cseq INVITE")
            h.add("Contact", "<$contactUri>")
            h.add("Allow", ALLOW)
            h.add("Content-Type", "application/sdp")
            h.add("User-Agent", config.userAgent)
            return SIPMessage(SIPMessage.StartLine.Request("INVITE", target), h, offerSdp)
        }
        if (abandonedOutgoing.remove(callId)) throw VoiceError.Rejected(487, "Request Terminated")
        var req = build()
        var authed = false
        while (true) {
            val ci = ClientInvite(req)
            outgoing[callId] = ci
            val resp = try {
                request(req) { r ->
                    val code = r.statusCode ?: 0
                    if (code >= 180) {
                        val isSdp = (r.headers.first("Content-Type") ?: "").lowercase().startsWith("application/sdp")
                        onProvisional(code, if (isSdp && r.body.isNotEmpty()) r.body else null)
                    }
                }
            } catch (e: Exception) {
                outgoing.remove(callId)
                throw e
            }
            val code = resp.statusCode ?: 0
            if (code >= 300) {
                ackNon2xx(req, resp)
                if ((code == 401 || code == 407) && !authed && !ci.cancelled) {
                    cseq += 1
                    req = build()
                    if (!authorize(req, resp)) {
                        outgoing.remove(callId)
                        throw VoiceError.AuthenticationFailed
                    }
                    authed = true
                    continue
                }
                outgoing.remove(callId)
                if (ci.cancelled) throw VoiceError.Rejected(487, "Request Terminated")
                throw VoiceError.Rejected(code, resp.reason)
            }
            // 2xx — 다이얼로그 성립. CANCEL 과 엇갈린 2xx 면 ACK 하고 바로 BYE 로 닫는다(RFC 3261 §9.1).
            outgoing.remove(callId)
            val crossedCancel = ci.cancelled
            val d = Dialog(
                callId = callId,
                localTag = req.fromTag ?: "",
                remoteTag = resp.toTag ?: "",
                localUri = "sip:$callerId@${config.credential.realm}",
                remoteUri = target,
                remoteTarget = resp.headers.first("Contact")?.let(SIPNameAddr::parse)?.uri ?: target,
                routeSet = resp.headers.values("Record-Route").reversed(),
                localCSeq = cseq,
                confirmed = true,
                localSdp = offerSdp,
                ackCSeq = cseq,
            )
            dialogs[callId] = d
            sendAck2xx(d)
            if (crossedCancel) {
                runCatching { sendBye(callId) }
                throw VoiceError.Rejected(487, "Request Terminated")
            }
            emit(UAEvent.CallConnected(callId))
            return resp.body
        }
    }

    /** non-2xx 최종 응답의 ACK 는 INVITE 와 같은 branch, 응답의 To 를 쓴다(RFC 3261 §17.1.1.3). */
    private suspend fun ackNon2xx(inv: SIPMessage, resp: SIPMessage) {
        val h = SIPHeaders()
        inv.headers.lines("Via").firstOrNull()?.let { h.add("Via", it) }
        h.add("Max-Forwards", "70")
        for (r in inv.headers.lines("Route")) h.add("Route", r)
        inv.headers.first("From")?.let { h.add("From", it) }
        resp.headers.first("To")?.let { h.add("To", it) }
        inv.callId?.let { h.add("Call-ID", it) }
        inv.cseq?.number?.let { h.add("CSeq", "$it ACK") }
        send(SIPMessage(SIPMessage.StartLine.Request("ACK", inv.requestUri ?: ""), h))
    }

    /** 2xx 의 ACK 는 새 트랜잭션이고 다이얼로그 경로로 간다(RFC 3261 §13.2.2.4). */
    private suspend fun sendAck2xx(d: Dialog) {
        val h = SIPHeaders()
        h.add("Via", via())
        h.add("Max-Forwards", "70")
        for (r in d.routeSet) h.add("Route", r)
        h.add("From", "<${d.localUri}>;tag=${d.localTag}")
        h.add("To", "<${d.remoteUri}>;tag=${d.remoteTag}")
        h.add("Call-ID", d.callId)
        h.add("CSeq", "${d.ackCSeq} ACK")
        send(SIPMessage(SIPMessage.StartLine.Request("ACK", d.remoteTarget), h))
    }

    private suspend fun handleLate2xx(r: SIPMessage, callId: String) {
        val tag = r.toTag ?: ""
        val base = dialogs[callId] ?: return
        if (base.remoteTag == tag) {
            sendAck2xx(base) // 2xx 재전송
            return
        }
        // 포킹된 두 번째 2xx: 그 다이얼로그를 ACK 하고 바로 BYE 로 닫는다.
        val ackCSeq = r.cseq?.number ?: base.ackCSeq
        val extra = base.copy(
            remoteTag = tag,
            remoteTarget = r.headers.first("Contact")?.let(SIPNameAddr::parse)?.uri ?: base.remoteTarget,
            routeSet = r.headers.values("Record-Route").reversed(),
            ackCSeq = ackCSeq,
            localCSeq = ackCSeq,
        )
        sendAck2xx(extra)
        send(inDialogRequest("BYE", extra))
    }

    /** 발신 취소: 최종 응답 전이면 CANCEL(INVITE 와 같은 branch). INVITE 는 487 로 끝난다. */
    suspend fun cancelOutgoing(callId: String) {
        val ci = outgoing[callId] ?: return
        if (ci.cancelled) return
        ci.cancelled = true
        val inv = ci.request
        val h = SIPHeaders()
        inv.headers.lines("Via").firstOrNull()?.let { h.add("Via", it) }
        h.add("Max-Forwards", "70")
        for (r in inv.headers.lines("Route")) h.add("Route", r)
        inv.headers.first("From")?.let { h.add("From", it) }
        inv.headers.first("To")?.let { h.add("To", it) }
        h.add("Call-ID", callId)
        inv.cseq?.number?.let { h.add("CSeq", "$it CANCEL") }
        // CANCEL 의 응답은 같은 branch 로 온다 — INVITE 트랜잭션 짝짓기와 겹치지 않게 응답을 기다리지 않는다.
        send(SIPMessage(SIPMessage.StartLine.Request("CANCEL", inv.requestUri ?: ""), h))
    }

    companion object {
        const val ALLOW = "INVITE, ACK, CANCEL, BYE, OPTIONS, UPDATE, INFO, NOTIFY"

        fun txKey(branch: String, method: String): String = "$branch|$method"

        /** RFC 3326 Reason: `SIP;cause=200` = 다른 곳에서 받음. */
        fun cancelReason(req: SIPMessage): VoiceCallEndReason {
            for (r in req.headers.values("Reason")) {
                val lower = r.lowercase().replace(" ", "")
                if (lower.startsWith("sip;") && lower.contains("cause=200")) return VoiceCallEndReason.AnsweredElsewhere
                if (lower.contains("callcompletedelsewhere")) return VoiceCallEndReason.AnsweredElsewhere
            }
            return VoiceCallEndReason.CallerCancelled
        }
    }
}

// 상태

internal class PendingRequest(
    val deferred: CompletableDeferred<SIPMessage>,
    val onProvisional: ((SIPMessage) -> Unit)?,
    var timeout: Job?,
)

internal class ServerInvite(val request: SIPMessage, val localTag: String) {
    var answered = false
    var lastResponse: SIPMessage? = null
    var retransmit: Job? = null
}

internal class ClientInvite(val request: SIPMessage) {
    var cancelled = false
}

internal data class Dialog(
    val callId: String,
    val localTag: String,
    val remoteTag: String,
    val localUri: String,
    val remoteUri: String,
    val remoteTarget: String,
    val routeSet: List<String>,
    var localCSeq: Long,
    var confirmed: Boolean,
    val localSdp: String,
    val ackCSeq: Long = 0,
)
