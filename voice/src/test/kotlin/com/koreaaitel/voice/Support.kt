package com.koreaaitel.voice

import com.koreaaitel.voice.sip.SIPHeaders
import com.koreaaitel.voice.sip.SIPMessage
import com.koreaaitel.voice.transport.SIPTransport
import com.koreaaitel.voice.ua.UAConfig
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** 엣지(Kamailio) 쪽을 흉내 내는 전송. 보낸 메시지를 쌓고, 테스트가 받은 메시지를 넣는다. */
internal class FakeTransport : SIPTransport {
    override val viaTransport = "WSS"
    override val contactTransport = "ws"

    private val lock = Any()
    private var channel: Channel<String>? = null
    private val sentMessages = mutableListOf<SIPMessage>()
    private var cursor = 0
    private var connectCount = 0

    override fun incoming(): ReceiveChannel<String> = synchronized(lock) {
        channel ?: Channel<String>(Channel.UNLIMITED).also { channel = it }
    }

    /** 연결을 연 횟수. 닫은 뒤 다시 열면 새 채널을 준다(실제 WebSocket 을 새로 여는 것처럼). */
    val connects: Int get() = synchronized(lock) { connectCount }

    override suspend fun connect() {
        incoming()
        synchronized(lock) { connectCount += 1 }
    }

    override suspend fun send(text: String) {
        val m = SIPMessage.parse(text)
        synchronized(lock) { sentMessages.add(m) }
    }

    override fun close() {
        val c = synchronized(lock) { channel.also { channel = null } }
        c?.close()
    }

    /** 엣지가 보낸 것처럼 넣는다. */
    fun deliver(m: SIPMessage) {
        synchronized(lock) { channel }?.trySend(m.serialized())
    }

    val sent: List<SIPMessage> get() = synchronized(lock) { sentMessages.toList() }

    /** 아직 읽지 않은 보낸 메시지 중 조건에 맞는 첫 것을 기다린다. */
    suspend fun next(timeout: Duration = 2.seconds, match: (SIPMessage) -> Boolean): SIPMessage {
        val deadline = System.nanoTime() + timeout.inWholeNanoseconds
        while (System.nanoTime() < deadline) {
            val found = synchronized(lock) {
                var out: SIPMessage? = null
                while (cursor < sentMessages.size) {
                    val m = sentMessages[cursor]
                    cursor += 1
                    if (match(m)) {
                        out = m; break
                    }
                }
                out
            }
            if (found != null) return found
            delay(5)
        }
        val seen = sent.map { it.method ?: "${it.statusCode} ${it.cseq?.method ?: ""}" }
        throw AssertionError("기다린 메시지가 오지 않음. 보낸 것: $seen")
    }
}

internal class FakeMediaSession : VoiceMediaSession {
    @Volatile var offers = 0
    @Volatile var answeredOffer: String? = null
    @Volatile var remoteAnswer: String? = null
    @Volatile var lastMuted = false
    @Volatile var digits = ""
    @Volatile var closed = false

    /** answer 를 만드는 데 걸리는 시간(ICE 수집 흉내). */
    @Volatile var answerDelay: Duration = Duration.ZERO

    /** offer 를 만드는 데 걸리는 시간(ICE 수집 흉내). */
    @Volatile var offerDelay: Duration = Duration.ZERO

    override suspend fun createOffer(): String {
        offers += 1
        if (offerDelay > Duration.ZERO) delay(offerDelay)
        return "v=0\r\no=- 1 1 IN IP4 0.0.0.0\r\ns=offer\r\n"
    }

    override suspend fun createAnswer(offer: String): String {
        answeredOffer = offer
        if (answerDelay > Duration.ZERO) delay(answerDelay)
        return "v=0\r\no=- 2 2 IN IP4 0.0.0.0\r\ns=answer\r\n"
    }

    val provisional = CopyOnWriteArrayList<String>()

    /** pranswer·answer 를 건 순서. */
    val sdpOrder = CopyOnWriteArrayList<String>()

    override suspend fun setRemoteProvisionalAnswer(sdp: String) {
        provisional.add(sdp); sdpOrder.add("pr")
    }

    /** 받기 전 소리 패킷 흉내 — null 이면 모름(SDP 만으로 소리 있음). */
    @Volatile var audioPackets: Int? = null
    override suspend fun receivedAudioPackets(): Int? = audioPackets

    override suspend fun setRemoteAnswer(sdp: String) {
        remoteAnswer = sdp; sdpOrder.add("answer")
    }

    override fun setMuted(muted: Boolean) {
        lastMuted = muted
    }

    override fun sendDigits(digits: String) {
        this.digits += digits
    }

    override fun close() {
        closed = true
    }
}

internal class FakeMediaEngine : VoiceMediaEngine {
    val sessions = CopyOnWriteArrayList<FakeMediaSession>()
    @Volatile var answerDelay: Duration = Duration.ZERO
    @Volatile var offerDelay: Duration = Duration.ZERO

    override fun makeSession(iceServers: List<VoiceIceServer>): VoiceMediaSession {
        val s = FakeMediaSession()
        s.answerDelay = answerDelay
        s.offerDelay = offerDelay
        sessions.add(s)
        return s
    }
}

internal class RecordingDelegate : VoiceClientDelegate {
    val registrations = CopyOnWriteArrayList<VoiceRegistrationState>()
    val received = CopyOnWriteArrayList<CallInvite>()
    val ended = CopyOnWriteArrayList<Pair<CallInvite, VoiceCallEndReason>>()
    val callStates = CopyOnWriteArrayList<Call.State>()

    override fun registrationStateDidChange(client: VoiceClient, state: VoiceRegistrationState) {
        registrations.add(state)
    }

    override fun didReceive(client: VoiceClient, invite: CallInvite) {
        received.add(invite)
    }

    override fun inviteDidEnd(client: VoiceClient, invite: CallInvite, reason: VoiceCallEndReason) {
        ended.add(invite to reason)
    }

    override fun callDidChange(client: VoiceClient, call: Call) {
        callStates.add(call.state)
    }
}

internal val testCredential = VoiceCredential(
    username = "mrd_abc123",
    password = "secret",
    realm = "account.sip.example.invalid",
    webSocketUrl = "wss://sip.example.invalid:5063",
)

/** 대리자 호출을 SDK 스레드에서 바로 한다(시험이 순서를 그대로 본다). */
internal val directExecutor = Executor { it.run() }

internal data class TestClient(
    val client: VoiceClient,
    val transport: FakeTransport,
    val media: FakeMediaEngine,
    val delegate: RecordingDelegate,
)

internal fun makeClient(t1: Duration = 50.milliseconds): TestClient {
    val transport = FakeTransport()
    val media = FakeMediaEngine()
    val cfg = UAConfig(
        credential = testCredential,
        instanceId = UUID.fromString("6F1E1F1C-1A2B-4C3D-8E9F-0A1B2C3D4E5F"),
        t1 = t1,
        t2 = t1 * 8,
    )
    val client = VoiceClient(testCredential, cfg.instanceId, media, cfg, { transport }, directExecutor)
    val delegate = RecordingDelegate()
    client.delegate = delegate
    return TestClient(client, transport, media, delegate)
}

/** 요청에 대한 엣지 응답. */
internal fun reply(
    req: SIPMessage,
    code: Int,
    reason: String,
    toTag: String? = "edge1",
    extra: List<Pair<String, String>> = emptyList(),
    body: String = "",
): SIPMessage {
    val h = SIPHeaders()
    for (v in req.headers.lines("Via")) h.add("Via", v)
    h.add("From", req.headers.first("From")!!)
    var to = req.headers.first("To")!!
    if (toTag != null && !to.contains("tag=")) to += ";tag=$toTag"
    h.add("To", to)
    h.add("Call-ID", req.callId!!)
    h.add("CSeq", req.headers.first("CSeq")!!)
    for ((k, v) in extra) h.add(k, v)
    return SIPMessage(SIPMessage.StartLine.Response(code, reason), h, body)
}

/** 엣지가 앱 설치 AoR 로 보내는 착신 INVITE(Record-Route 두 개: WSS 쪽·안쪽). */
internal fun edgeInvite(callId: String, from: String = "01000000002", branch: String = "z9hG4bKedgeinv1"): SIPMessage {
    val h = SIPHeaders()
    h.add("Via", "SIP/2.0/WSS 192.0.2.3:45063;branch=$branch")
    h.add("Via", "SIP/2.0/UDP 192.0.2.5:5080;branch=z9hG4bKast1")
    h.add("Record-Route", "<sip:192.0.2.3:45063;transport=ws;r2=on;lr>")
    h.add("Record-Route", "<sip:192.0.2.3;r2=on;lr>")
    h.add("From", "<sip:$from@account.sip.example.invalid>;tag=ast-from")
    h.add("To", "<sip:mrd_abc123@account.sip.example.invalid>")
    h.add("Call-ID", callId)
    h.add("CSeq", "102 INVITE")
    h.add("Contact", "<sip:asterisk@192.0.2.5:5080>")
    h.add("Content-Type", "application/sdp")
    return SIPMessage(SIPMessage.StartLine.Request("INVITE", "sip:mrd_abc123@abc.invalid;transport=ws"), h, "v=0\r\ns=edge-offer\r\n")
}

/** INVITE 와 같은 다이얼로그 안에서 엣지가 보내는 요청(ACK·BYE·CANCEL). */
internal fun edgeRequest(
    method: String,
    invite: SIPMessage,
    localTag: String?,
    branch: String,
    cseq: String? = null,
    extra: List<Pair<String, String>> = emptyList(),
): SIPMessage {
    val h = SIPHeaders()
    h.add("Via", "SIP/2.0/WSS 192.0.2.3:45063;branch=$branch")
    h.add("From", invite.headers.first("From")!!)
    var to = invite.headers.first("To")!!
    if (localTag != null) to += ";tag=$localTag"
    h.add("To", to)
    h.add("Call-ID", invite.callId!!)
    h.add("CSeq", cseq ?: "${invite.cseq!!.number} $method")
    for ((k, v) in extra) h.add(k, v)
    return SIPMessage(SIPMessage.StartLine.Request(method, "sip:mrd_abc123@abc.invalid;transport=ws"), h)
}

/** 엣지의 CANCEL(INVITE 와 같은 branch). */
internal fun edgeCancel(invite: SIPMessage, extra: List<Pair<String, String>> = emptyList()): SIPMessage {
    val h = SIPHeaders()
    h.add("Via", invite.headers.lines("Via").first())
    h.add("From", invite.headers.first("From")!!)
    h.add("To", invite.headers.first("To")!!)
    h.add("Call-ID", invite.callId!!)
    h.add("CSeq", "102 CANCEL")
    for ((k, v) in extra) h.add(k, v)
    return SIPMessage(SIPMessage.StartLine.Request("CANCEL", invite.requestUri!!), h)
}

internal fun pushPayload(callId: String, expiresInSeconds: Double = 10.0): Map<String, String> = mapOf(
    "type" to "incoming_call",
    "callUuid" to callId,
    "line" to "+827000000001",
    "from" to "+821000000002",
    "expiresAt" to ((System.currentTimeMillis() + expiresInSeconds * 1000).toLong()).toString(),
)

internal suspend fun eventually(timeout: Duration = 2.seconds, cond: () -> Boolean): Boolean {
    val deadline = System.nanoTime() + timeout.inWholeNanoseconds
    while (System.nanoTime() < deadline) {
        if (cond()) return true
        delay(5)
    }
    return cond()
}
