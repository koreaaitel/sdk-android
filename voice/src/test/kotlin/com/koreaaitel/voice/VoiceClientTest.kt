package com.koreaaitel.voice

import com.koreaaitel.voice.sip.SIPNameAddr
import com.koreaaitel.voice.sip.SIPURI
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class VoiceClientTest {
    private val push = VoicePushBinding(VoicePushBinding.Provider.APNS, "TEAM123456.com.example.app.voip", "ab".repeat(32))
    private val registered3600 = VoiceRegistrationState.Registered(3600, true)

    private fun test(body: suspend CoroutineScope.() -> Unit) = runBlocking { body() }

    private fun okRegister(r: com.koreaaitel.voice.sip.SIPMessage) = reply(
        r, 200, "OK",
        extra = listOf(
            "Contact" to r.headers.first("Contact")!!.replace("expires=604800", "expires=3600"),
            "Feature-Caps" to "*;+sip.pns=\"apns\";+sip.pns=\"fcm\"",
        ),
    )

    /** 등록을 끝낸 클라이언트(엣지는 3600 으로 줄이고 +sip.pns 로 답한다). */
    private suspend fun CoroutineScope.registered(): TestClient {
        val tc = makeClient()
        val state = async { tc.client.register(push) }
        val reg = tc.transport.next { it.method == "REGISTER" }
        tc.transport.deliver(okRegister(reg))
        state.await()
        return tc
    }

    // 등록

    @Test
    fun registerCarriesRfc8599ContactAndRetriesDigest() = test {
        val (client, t) = makeClient()
        val state = async { client.register(push) }

        val first = t.next { it.method == "REGISTER" }
        assertEquals("sip:account.sip.example.invalid", first.requestUri)
        assertEquals("<sip:mrd_abc123@account.sip.example.invalid>", first.headers.first("To"))
        val contact = SIPNameAddr.parse(first.headers.first("Contact")!!)!!
        val uri = SIPURI.parse(contact.uri)!!
        assertTrue("RFC 7118: WS 단말 Contact 는 .invalid", uri.host.endsWith(".invalid"))
        assertEquals("ws", uri.params.value("transport"))
        assertEquals("apns", uri.params.value("pn-provider"))
        assertEquals(push.param, uri.params.value("pn-param"))
        assertEquals(push.token, uri.params.value("pn-prid"))
        assertEquals("<urn:uuid:6f1e1f1c-1a2b-4c3d-8e9f-0a1b2c3d4e5f>", contact.param("+sip.instance"))
        assertEquals("1", contact.param("reg-id"))
        assertEquals("604800", contact.param("expires"))
        assertTrue(first.headers.first("Via")!!.startsWith("SIP/2.0/WSS "))

        t.deliver(
            reply(
                first, 401, "Unauthorized", toTag = null,
                extra = listOf("WWW-Authenticate" to "Digest realm=\"account.sip.example.invalid\", nonce=\"n1\", qop=\"auth\""),
            ),
        )
        val second = t.next { it.method == "REGISTER" }
        assertEquals("등록은 같은 Call-ID 를 이어 쓴다", first.callId, second.callId)
        assertEquals(first.cseq!!.number + 1, second.cseq!!.number)
        assertNotEquals(first.topViaBranch, second.topViaBranch)
        val auth = second.headers.first("Authorization")!!
        assertTrue(auth.contains("username=\"mrd_abc123\""))
        assertTrue(auth.contains("uri=\"sip:account.sip.example.invalid\""))

        t.deliver(
            reply(
                second, 200, "OK",
                extra = listOf(
                    "Contact" to second.headers.first("Contact")!!.replace("expires=604800", "expires=3600"),
                    "Feature-Caps" to "*;+sip.pns=\"apns\"",
                ),
            ),
        )
        val s = state.await()
        assertEquals(registered3600, s)
        assertEquals(s, client.registrationState)
    }

    @Test
    fun wrongPasswordFailsInsteadOfLooping() = test {
        val (client, t) = makeClient()
        val state = async { runCatching { client.register(null) } }
        repeat(2) {
            val r = t.next { it.method == "REGISTER" }
            t.deliver(reply(r, 401, "Unauthorized", toTag = null, extra = listOf("WWW-Authenticate" to "Digest realm=\"account.sip.example.invalid\", nonce=\"same\"")))
        }
        val result = state.await()
        assertEquals("401 이 반복되면 실패해야 한다", VoiceError.AuthenticationFailed, result.exceptionOrNull())
    }

    @Test
    fun foreignRealmChallengeIsNotAnswered() = test {
        val (client, t) = makeClient()
        val state = async { runCatching { client.register(null) } }
        val r = t.next { it.method == "REGISTER" }
        t.deliver(reply(r, 401, "Unauthorized", toTag = null, extra = listOf("WWW-Authenticate" to "Digest realm=\"evil.example\", nonce=\"n1\"")))
        val result = state.await()
        assertEquals("자격의 realm 이 아니면 답하지 않고 실패해야 한다", VoiceError.AuthenticationFailed, result.exceptionOrNull())
        assertTrue("Authorization 을 보내면 안 된다", t.sent.none { it.headers.first("Authorization") != null })
    }

    @Test
    fun unregisterOmitsPnPrid() = test {
        val (client, t) = registered()
        val done = async { client.unregister() }
        val r = t.next { it.method == "REGISTER" }
        val na = SIPNameAddr.parse(r.headers.first("Contact")!!)!!
        val uri = SIPURI.parse(na.uri)!!
        assertNull("해제 REGISTER 에는 pn-prid 를 넣지 않는다", uri.params.value("pn-prid"))
        assertEquals("apns", uri.params.value("pn-provider"))
        assertEquals("0", na.param("expires"))
        t.deliver(reply(r, 200, "OK"))
        done.await()
        assertEquals(VoiceRegistrationState.Unregistered, client.registrationState)
    }

    // 착신

    @Test
    fun fcmColdStartSendsBindingAndRingsUntilUserAcceptsOrCallerCancels() = test {
        val (client, t) = makeClient()
        val callId = "83be6572-4980-461c-9bdc-6a2cf870d17f"
        val binding = VoicePushBinding(VoicePushBinding.Provider.FCM, "partner-project", "installation:fake-token_12345")
        client.setPushBinding(binding)
        val data = pushPayload(callId) - "from" + ("callerNumber" to "+821000000001")
        val invite = client.handleIncomingPush(data)!!
        assertEquals("+821000000001", invite.from)
        val registration = t.next { it.method == "REGISTER" }
        val contact = SIPNameAddr.parse(registration.headers.first("Contact")!!)!!
        val params = SIPURI.parse(contact.uri)!!.params
        assertEquals("fcm", params.value("pn-provider"))
        assertEquals(binding.param, params.value("pn-param"))
        assertEquals(binding.token, params.value("pn-prid"))
        t.deliver(okRegister(registration))
        val incoming = edgeInvite(callId)
        t.deliver(incoming)
        t.next { it.statusCode == 180 }
        t.deliver(edgeCancel(incoming))
        t.next { it.statusCode == 487 }
        assertTrue(eventually { invite.endReason == VoiceCallEndReason.CallerCancelled })
        assertFalse(t.sent.any { it.statusCode == 200 && it.cseq?.method == "INVITE" })
    }

    @Test
    fun pushThenInviteThenAcceptAckBye() = test {
        val (client, t, media, d) = registered()
        val callId = "5b1e0a3c-6f0e-4b8e-9a7b-3c2d1e0f9a8b"

        val invite = client.handleIncomingPush(pushPayload(callId))!!
        assertEquals(UUID.fromString(callId), invite.uuid)
        assertEquals("+827000000001", invite.line)
        // 푸시를 받으면 바로 다시 등록한다 — 엣지는 이 재등록을 보고 보류한 INVITE 를 보낸다.
        val rereg = t.next { it.method == "REGISTER" }
        t.deliver(reply(rereg, 200, "OK"))

        // 사용자가 INVITE 보다 먼저 받기를 누른다.
        val accepted = async { invite.accept() }
        val inv = edgeInvite(callId)
        t.deliver(inv)

        val ringing = t.next { it.statusCode == 180 }
        assertEquals("Via 를 모두 돌려준다", 2, ringing.headers.values("Via").size)
        assertEquals(inv.headers.lines("Record-Route"), ringing.headers.lines("Record-Route"))
        val localTag = ringing.toTag!!

        val ok = t.next { it.statusCode == 200 && it.cseq?.method == "INVITE" }
        assertEquals(localTag, ok.toTag)
        assertEquals("application/sdp", ok.headers.first("Content-Type"))
        assertEquals("v=0\r\no=- 2 2 IN IP4 0.0.0.0\r\ns=answer\r\n", ok.body)
        assertEquals(inv.body, media.sessions.first().answeredOffer)
        val call = accepted.await()
        assertEquals(Call.State.Connecting, call.state)
        invite.reject() // 늦게 도착한 거절은 ACK 대기 상태를 지우지 않는다.

        // ACK 전까지 200 을 다시 보낸다(RFC 3261 §13.3.1.4).
        t.next { it.statusCode == 200 && it.cseq?.method == "INVITE" }
        t.deliver(edgeRequest("ACK", inv, localTag, "z9hG4bKack1", "102 ACK"))
        assertTrue(eventually { call.state == Call.State.Connected })

        t.deliver(edgeRequest("BYE", inv, localTag, "z9hG4bKbye1", "103 BYE"))
        val byeOk = t.next { it.statusCode == 200 && it.cseq?.method == "BYE" }
        assertEquals("z9hG4bKbye1", byeOk.topViaBranch)
        assertTrue(eventually { call.state == Call.State.Ended(VoiceCallEndReason.RemoteHangup) })
        assertTrue(media.sessions.first().closed)
        assertTrue(d.callStates.contains(Call.State.Connected))
    }

    /**
     * 백그라운드에서 OS 가 끊은 소켓은 SDK 에 알림이 없다. 그 연결로 재등록하면 응답이 없어 엣지가 10초 뒤 레그를 끝낸다.
     * 착신 푸시는 연결을 새로 열고 등록한다.
     */
    @Test
    fun incomingPushReregistersOnFreshConnection() = test {
        val (client, t, _, d) = registered()
        assertEquals(1, t.connects)
        // 앱이 앞으로 나올 때 하던 등록이 멈춘 소켓에 매달려 있다(응답 없음).
        val stale = async { runCatching { client.register(push) } }
        t.next { it.method == "REGISTER" }

        assertNotNull(client.handleIncomingPush(pushPayload("0b1c2d3e-4f50-4617-8829-3a4b5c6d7e8f")))
        val rereg = t.next { it.method == "REGISTER" }
        assertEquals("착신 푸시는 연결을 새로 연다", 2, t.connects)
        assertNotNull(
            "새 연결에서도 RFC 8599 바인딩을 싣는다",
            SIPURI.parse(SIPNameAddr.parse(rereg.headers.first("Contact")!!)!!.uri)!!.params.value("pn-prid"),
        )
        t.deliver(okRegister(rereg))
        assertTrue(eventually { client.registrationState == registered3600 })

        // 버린 연결의 등록은 바로 끝나고 새 연결로 한 번 더 보낸다 — 그 결과도 새 연결의 것이라 실패로 덮지 않는다.
        val retried = t.next { it.method == "REGISTER" }
        t.deliver(okRegister(retried))
        assertTrue(stale.await().isSuccess)
        assertEquals(registered3600, client.registrationState)
        assertFalse(d.registrations.any { it is VoiceRegistrationState.Failed })

        // 새 연결로 온 INVITE 를 받을 수 있다.
        t.deliver(edgeInvite("0b1c2d3e-4f50-4617-8829-3a4b5c6d7e8f"))
        t.next { it.statusCode == 180 }
    }

    /** 앞으로 나오며 하는 등록과 착신 푸시 재등록이 겹쳐도 연결은 하나만 연다(둘이면 INVITE 가 버려진 쪽으로 온다). */
    @Test
    fun concurrentRegisterDuringPushSharesOneNewConnection() = test {
        val (client, t) = registered()
        assertNotNull(client.handleIncomingPush(pushPayload("2d3e4f50-6172-4839-8a41-5c6d7e8f9012")))
        val foreground = async { client.register(push) }
        // 두 등록이 모두 같은 새 연결로 나간다.
        repeat(2) {
            val r = t.next { it.method == "REGISTER" }
            t.deliver(okRegister(r))
        }
        assertEquals("겹친 등록도 실패가 아니라 새 연결의 결과를 돌려준다", registered3600, foreground.await())
        assertEquals("처음 연결 + 푸시 뒤 새 연결 하나", 2, t.connects)
    }

    /** 받기 뒤 ICE 수집 중에 초대가 없어지면(CANCEL·거절) 미디어를 닫는다 — 마이크를 잡은 채 남지 않는다. */
    @Test
    fun acceptFailureAfterAnswerClosesMedia() = test {
        val (client, t, media) = registered()
        media.answerDelay = 200.milliseconds
        val callId = "3e4f5061-7283-494a-8b52-6d7e8f901234"
        val invite = client.handleIncomingPush(pushPayload(callId))!!
        val rereg = t.next { it.method == "REGISTER" }
        t.deliver(reply(rereg, 200, "OK"))
        val inv = edgeInvite(callId)
        t.deliver(inv)
        t.next { it.statusCode == 180 }

        val accepted = async { runCatching { invite.accept() } }
        assertTrue(eventually { media.sessions.size == 1 })
        t.deliver(edgeCancel(inv))
        t.next { it.statusCode == 487 }

        assertTrue("초대가 없어졌으니 받기는 실패해야 한다", accepted.await().isFailure)
        assertTrue("미디어를 닫는다", media.sessions.first().closed)
        // 남은 통화가 없으니 다음 착신 푸시는 새 연결로 등록한다.
        assertNotNull(client.handleIncomingPush(pushPayload("4f506172-8394-4a5b-8c63-7e8f90123456")))
        t.next { it.method == "REGISTER" }
        assertEquals(3, t.connects)
    }

    /** 백그라운드로 갈 때 쉬는 연결은 닫고, 다음 등록은 새로 연다. 착신이 있으면 닫지 않는다. */
    @Test
    fun disconnectIfIdle() = test {
        val (client, t) = registered()
        assertNotNull(client.handleIncomingPush(pushPayload("50617283-94a5-4b4c-8d6e-7f9012345678")))
        val rereg = t.next { it.method == "REGISTER" }
        t.deliver(reply(rereg, 200, "OK"))
        assertEquals(2, t.connects)
        client.disconnectIfIdle()
        val again = async { client.register(push) }
        val r = t.next { it.method == "REGISTER" }
        assertEquals("울리는 착신이 있으면 연결을 닫지 않는다", 2, t.connects)
        t.deliver(reply(r, 200, "OK"))
        again.await()

        val (idle, t2) = registered()
        idle.disconnectIfIdle()
        val reg = async { idle.register(push) }
        val r2 = t2.next { it.method == "REGISTER" }
        assertEquals("쉬는 연결은 닫고 다음 등록은 새로 연다", 2, t2.connects)
        t2.deliver(reply(r2, 200, "OK"))
        reg.await()
    }

    /** 통화 중에는 연결을 끊지 않는다(그 통화의 다이얼로그가 이 연결에 있다). */
    @Test
    fun incomingPushDuringCallKeepsConnection() = test {
        val (client, t) = registered()
        val call = client.connect("01000000001", "07000000001")
        val inv = t.next { it.method == "INVITE" }
        t.deliver(reply(inv, 200, "OK", toTag = "legA", extra = listOf("Contact" to "<sip:a@192.0.2.5>"), body = "v=0\r\n"))
        t.next { it.method == "ACK" }
        assertTrue(eventually { call.state == Call.State.Connected })

        assertNotNull(client.handleIncomingPush(pushPayload("1c2d3e4f-5061-4728-8930-4b5c6d7e8f90")))
        val rereg = t.next { it.method == "REGISTER" }
        assertEquals("통화 중엔 같은 연결로 재등록", 1, t.connects)
        t.deliver(reply(rereg, 200, "OK"))
        assertEquals(Call.State.Connected, call.state)
    }

    @Test
    fun cancelFromEdgeEndsInviteAsAnsweredElsewhere() = test {
        val (client, t, _, d) = registered()
        val callId = "11111111-2222-4333-8444-555555555555"
        val invite = client.handleIncomingPush(pushPayload(callId))!!
        // 엣지는 재등록을 본 뒤에 INVITE 를 보낸다.
        val rereg = t.next { it.method == "REGISTER" }
        t.deliver(reply(rereg, 200, "OK"))
        val inv = edgeInvite(callId)
        t.deliver(inv)
        t.next { it.statusCode == 180 }

        t.deliver(edgeCancel(inv, listOf("Reason" to "SIP;cause=200;text=\"Call completed elsewhere\"")))

        val cancelOk = t.next { it.statusCode == 200 && it.cseq?.method == "CANCEL" }
        assertEquals(inv.topViaBranch, cancelOk.topViaBranch)
        val terminated = t.next { it.statusCode == 487 }
        assertEquals("INVITE", terminated.cseq?.method)
        assertTrue(eventually { d.ended.any { it.first === invite && it.second == VoiceCallEndReason.AnsweredElsewhere } })
    }

    @Test
    fun rejectBeforeInviteArrivesDeclinesWhenItComes() = test {
        val (client, t, _, d) = registered()
        val callId = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee"
        val invite = client.handleIncomingPush(pushPayload(callId))!!
        invite.reject()
        assertTrue("화면은 바로 닫는다", d.ended.any { it.first === invite && it.second == VoiceCallEndReason.Declined })
        val rereg = t.next { it.method == "REGISTER" }
        t.deliver(reply(rereg, 200, "OK"))
        t.deliver(edgeInvite(callId))
        val declined = t.next { it.statusCode == 603 }
        assertEquals(callId, declined.callId)
    }

    @Test
    fun coldStartEndsRingingWhenTransportCloses() = test {
        val (client, t, _, d) = makeClient()
        client.setPushBinding(push)
        val callId = "00000000-aaaa-4ccc-8ddd-eeeeeeeeeeee"
        val invite = client.handleIncomingPush(pushPayload(callId))!!
        val reg = t.next { it.method == "REGISTER" }
        t.deliver(okRegister(reg))
        t.deliver(edgeInvite(callId))
        t.next { it.statusCode == 180 }
        t.close()
        assertTrue(eventually { d.ended.any { it.first === invite && it.second is VoiceCallEndReason.Failed } })
    }

    @Test
    fun declinedPushEndsOnlyOnceWhenInviteNeverArrives() = test {
        val (client, t, _, d) = makeClient()
        val invite = client.handleIncomingPush(pushPayload("bbbbbbbb-bbbb-4ccc-8ddd-eeeeeeeeeeee"))!!
        invite.reject()
        invite.reject()
        val reg = t.next { it.method == "REGISTER" }
        t.deliver(okRegister(reg))
        client.finishInvite(invite, VoiceCallEndReason.Expired)
        assertEquals(listOf(VoiceCallEndReason.Declined), d.ended.map { it.second })
    }

    @Test
    fun expiredPushEndsImmediately() = test {
        val (client, _, _, d) = makeClient()
        val invite = client.handleIncomingPush(pushPayload("12345678-1234-4234-8234-123456789012", expiresInSeconds = -1.0))!!
        assertTrue(invite.isExpired)
        assertEquals(VoiceCallEndReason.Expired, d.ended.firstOrNull()?.second)
    }

    @Test
    fun pushWithoutInviteExpiresAfterDeadline() = test {
        val (client, t, _, d) = registered()
        client.inviteGrace = Duration.ZERO
        val invite = client.handleIncomingPush(pushPayload("99999999-1234-4234-8234-123456789012", expiresInSeconds = 0.2))!!
        val rereg = t.next { it.method == "REGISTER" }
        t.deliver(reply(rereg, 200, "OK"))
        assertTrue(eventually { d.ended.any { it.first === invite && it.second == VoiceCallEndReason.Expired } })
    }

    @Test
    fun pushWithoutPayloadTypeIsIgnored() = test {
        val (client) = makeClient()
        assertNull(client.handleIncomingPush(mapOf("type" to "missed_call")))
    }

    @Test
    fun incomingInviteWithoutPushNotifiesDidReceive() = test {
        val (client, t, _, d) = registered()
        val callId = "77777777-1234-4234-8234-123456789012"
        t.deliver(edgeInvite(callId))
        t.next { it.statusCode == 180 }
        assertTrue(eventually { d.received.size == 1 })
        val invite = d.received.first()
        assertEquals(UUID.fromString(callId), invite.uuid)
        assertEquals("01000000002", invite.from)
        assertEquals("mrd_abc123", invite.line)
        assertSame(invite, client.handleIncomingPush(pushPayload(callId)))
    }

    // 발신

    @Test
    fun outgoingDigestRingingConnectAndHangup() = test {
        val (client, t, media) = registered()
        val call = client.connect("01000000002", "07000000001")

        val inv1 = t.next { it.method == "INVITE" }
        assertEquals("sip:01000000002@account.sip.example.invalid", inv1.requestUri)
        assertTrue("From user = 발신번호", inv1.headers.first("From")!!.startsWith("<sip:07000000001@account.sip.example.invalid>"))
        assertEquals("v=0\r\no=- 1 1 IN IP4 0.0.0.0\r\ns=offer\r\n", inv1.body)

        t.deliver(
            reply(
                inv1, 407, "Proxy Authentication Required",
                extra = listOf("Proxy-Authenticate" to "Digest realm=\"account.sip.example.invalid\", nonce=\"n2\""),
            ),
        )
        val ack407 = t.next { it.method == "ACK" }
        assertEquals("non-2xx ACK 는 INVITE 와 같은 branch", inv1.topViaBranch, ack407.topViaBranch)
        assertEquals(inv1.cseq?.number, ack407.cseq?.number)

        val inv2 = t.next { it.method == "INVITE" }
        assertEquals(inv1.cseq!!.number + 1, inv2.cseq!!.number)
        assertEquals(inv1.callId, inv2.callId)
        assertTrue("digest 사용자는 SIP username", inv2.headers.first("Proxy-Authorization")!!.contains("username=\"mrd_abc123\""))

        t.deliver(reply(inv2, 180, "Ringing", toTag = "ast9"))
        assertTrue(eventually { call.state == Call.State.Ringing })

        t.deliver(
            reply(
                inv2, 200, "OK", toTag = "ast9",
                extra = listOf(
                    "Record-Route" to "<sip:192.0.2.3;r2=on;lr>",
                    "Record-Route" to "<sip:192.0.2.3:45063;transport=ws;r2=on;lr>",
                    "Contact" to "<sip:asterisk@192.0.2.5:5080>",
                    "Content-Type" to "application/sdp",
                ),
                body = "v=0\r\ns=answer-from-edge\r\n",
            ),
        )
        val ack = t.next { it.method == "ACK" }
        assertEquals("2xx ACK 는 상대 Contact 로", "sip:asterisk@192.0.2.5:5080", ack.requestUri)
        assertEquals(
            "UAC 경로 = Record-Route 역순",
            listOf("<sip:192.0.2.3:45063;transport=ws;r2=on;lr>", "<sip:192.0.2.3;r2=on;lr>"),
            ack.headers.values("Route"),
        )
        assertEquals(inv2.cseq?.number, ack.cseq?.number)
        assertNotEquals(inv2.topViaBranch, ack.topViaBranch)
        assertTrue(eventually { call.state == Call.State.Connected })
        assertEquals("v=0\r\ns=answer-from-edge\r\n", media.sessions.first().remoteAnswer)

        val hung = async { call.hangup() }
        val bye = t.next { it.method == "BYE" }
        assertEquals("sip:asterisk@192.0.2.5:5080", bye.requestUri)
        assertEquals(2, bye.headers.values("Route").size)
        assertEquals("ast9", bye.toTag)
        assertTrue(bye.cseq!!.number > inv2.cseq!!.number)
        t.deliver(reply(bye, 200, "OK", toTag = null))
        hung.await()
        assertEquals(Call.State.Ended(VoiceCallEndReason.LocalHangup), call.state)
    }

    /** 받기 전 소리(RFC 3960): 183 + SDP → pranswer 적용·hasEarlyMedia, 2xx SDP 로 확정. */
    @Test
    fun outgoingEarlyMediaAppliesProvisionalAnswer() = test {
        val (client, t, media, d) = registered()
        val call = client.connect("01000000001", "07000000001")
        val inv = t.next { it.method == "INVITE" }
        t.deliver(reply(inv, 180, "Ringing", toTag = "x1"))
        assertTrue(eventually { call.state == Call.State.Ringing })
        assertFalse("180 만이면 소리가 없다 — 앱이 연결음을 낸다", call.hasEarlyMedia)
        val sdp183 = listOf("Content-Type" to "application/sdp")
        t.deliver(reply(inv, 183, "Session Progress", toTag = "x1", extra = sdp183, body = "v=0\r\ns=early\r\n"))
        assertTrue(eventually { call.hasEarlyMedia })
        assertEquals(listOf("v=0\r\ns=early\r\n"), media.sessions.first().provisional.toList())
        assertTrue(d.callStates.contains(Call.State.Ringing))
        // 재전송된 같은 183 은 다시 걸지 않는다.
        t.deliver(reply(inv, 183, "Session Progress", toTag = "x1", extra = sdp183, body = "v=0\r\ns=early\r\n"))
        t.deliver(
            reply(
                inv, 200, "OK", toTag = "x1",
                extra = listOf("Contact" to "<sip:a@192.0.2.5>", "Content-Type" to "application/sdp"), body = "v=0\r\ns=final\r\n",
            ),
        )
        t.next { it.method == "ACK" }
        assertTrue(eventually { call.state == Call.State.Connected })
        assertEquals(1, media.sessions.first().provisional.size)
        assertEquals("v=0\r\ns=final\r\n", media.sessions.first().remoteAnswer)
    }

    /** 183 과 200 이 붙어 와도 pranswer 가 answer 보다 먼저다(뒤에 걸리면 WebRTC 가 깨진다). */
    @Test
    fun early183Then200SameTickKeepsOrder() = test {
        val (client, t, media) = registered()
        val call = client.connect("01000000001", "07000000001")
        val inv = t.next { it.method == "INVITE" }
        t.deliver(reply(inv, 183, "Session Progress", toTag = "x1", extra = listOf("Content-Type" to "application/sdp"), body = "v=0\r\ns=early\r\n"))
        t.deliver(
            reply(
                inv, 200, "OK", toTag = "x1",
                extra = listOf("Contact" to "<sip:a@192.0.2.5>", "Content-Type" to "application/sdp"), body = "v=0\r\ns=final\r\n",
            ),
        )
        assertTrue(eventually { call.state == Call.State.Connected })
        delay(50)
        assertEquals(listOf("pr", "answer"), media.sessions.first().sdpOrder.toList())
        assertEquals("v=0\r\ns=final\r\n", media.sessions.first().remoteAnswer)
    }

    /** SDP 만 주고 소리(RTP)가 없는 받기 전이면 hasEarlyMedia 를 켜지 않는다 — 앱이 연결음을 유지한다. 소리가 오면 켠다. */
    @Test
    fun earlyMediaWaitsForAudioPackets() = test {
        val (client, t, media) = registered()
        val call = client.connect("01000000001", "07000000001")
        val inv = t.next { it.method == "INVITE" }
        media.sessions.first().audioPackets = 0
        t.deliver(reply(inv, 183, "Session Progress", toTag = "x1", extra = listOf("Content-Type" to "application/sdp"), body = "v=0\r\ns=early\r\n"))
        eventually { media.sessions.first().provisional.size == 1 }
        delay(450)
        assertEquals(Call.State.Ringing, call.state)
        assertFalse("소리 없는 받기 전이면 앱 연결음을 끄지 않는다", call.hasEarlyMedia)
        media.sessions.first().audioPackets = 12
        assertTrue(eventually(2.seconds) { call.hasEarlyMedia })
    }

    /** 2xx 에 SDP 가 없으면 183 의 SDP 가 최종 answer 다. */
    @Test
    fun outgoing2xxWithoutSdpUsesEarlyAnswer() = test {
        val (client, t, media) = registered()
        val call = client.connect("01000000001", "07000000001")
        val inv = t.next { it.method == "INVITE" }
        t.deliver(reply(inv, 183, "Session Progress", toTag = "x1", extra = listOf("Content-Type" to "application/sdp"), body = "v=0\r\ns=early\r\n"))
        eventually { call.hasEarlyMedia }
        t.deliver(reply(inv, 200, "OK", toTag = "x1", extra = listOf("Contact" to "<sip:a@192.0.2.5>")))
        t.next { it.method == "ACK" }
        assertTrue(eventually { call.state == Call.State.Connected })
        assertEquals("v=0\r\ns=early\r\n", media.sessions.first().remoteAnswer)
    }

    @Test
    fun forkedSecond2xxIsAckedAndClosed() = test {
        val (client, t) = registered()
        val call = client.connect("01000000001", "07000000001")
        val inv = t.next { it.method == "INVITE" }
        t.deliver(reply(inv, 200, "OK", toTag = "legA", extra = listOf("Contact" to "<sip:a@192.0.2.5>"), body = "v=0\r\n"))
        t.next { it.method == "ACK" && it.toTag == "legA" }
        eventually { call.state == Call.State.Connected }

        t.deliver(reply(inv, 200, "OK", toTag = "legB", extra = listOf("Contact" to "<sip:b@192.0.2.6>"), body = "v=0\r\n"))
        val ackB = t.next { it.method == "ACK" }
        assertEquals("legB", ackB.toTag)
        assertEquals("sip:b@192.0.2.6", ackB.requestUri)
        val byeB = t.next { it.method == "BYE" }
        assertEquals("두 번째 다이얼로그는 ACK 뒤 BYE 로 닫는다(RFC 3261 §13.2.2.4)", "legB", byeB.toTag)
        assertEquals("먼저 받은 다이얼로그는 그대로", Call.State.Connected, call.state)

        // 첫 다이얼로그의 2xx 재전송에는 ACK 만 다시.
        t.deliver(reply(inv, 200, "OK", toTag = "legA", extra = listOf("Contact" to "<sip:a@192.0.2.5>"), body = "v=0\r\n"))
        val reAck = t.next { it.method == "ACK" }
        assertEquals("legA", reAck.toTag)
    }

    @Test
    fun cancelOutgoingBeforeAnswer() = test {
        val (client, t) = registered()
        val call = client.connect("01000000001", "07000000001")
        val inv = t.next { it.method == "INVITE" }
        t.deliver(reply(inv, 180, "Ringing", toTag = "x1"))
        eventually { call.state == Call.State.Ringing }

        val hung = async { call.hangup() }
        val cancel = t.next { it.method == "CANCEL" }
        assertEquals("CANCEL 은 INVITE 와 같은 branch", inv.topViaBranch, cancel.topViaBranch)
        assertEquals(inv.cseq?.number, cancel.cseq?.number)
        assertEquals("CANCEL", cancel.cseq?.method)
        t.deliver(reply(cancel, 200, "OK", toTag = null))
        t.deliver(reply(inv, 487, "Request Terminated", toTag = "x1"))
        val ack = t.next { it.method == "ACK" }
        assertEquals(inv.topViaBranch, ack.topViaBranch)
        hung.await()
        assertTrue(eventually { call.state == Call.State.Ended(VoiceCallEndReason.LocalHangup) })
    }

    @Test
    fun outgoingBusyEndsRejected() = test {
        val (client, t) = registered()
        val call = client.connect("01000000001", "07000000001")
        val inv = t.next { it.method == "INVITE" }
        t.deliver(reply(inv, 486, "Busy Here", toTag = "x1"))
        t.next { it.method == "ACK" }
        assertTrue(eventually { call.state == Call.State.Ended(VoiceCallEndReason.Rejected(486, "Busy Here")) })
    }

    @Test
    fun outgoingUsesGivenUuidAsCallId() = test {
        val (client, t) = registered()
        val uuid = UUID.fromString("0A1B2C3D-4E5F-4061-8293-A4B5C6D7E8F9")
        val call = client.connect("01000000001", "+827000000001", uuid)
        assertEquals("Core-Telecom 통화 ID 를 그대로 쓴다", uuid, call.uuid)
        val inv = t.next { it.method == "INVITE" }
        assertEquals(uuid.toString().lowercase(), inv.callId)
        call.hangup()
    }

    /** 걸자마자 끊으면(INVITE 를 보내기 전) INVITE 가 나가지 않는다 — 상대 전화가 울리면 안 된다. */
    @Test
    fun hangupBeforeInviteSendsNoInvite() = test {
        val (client, t, media) = registered()
        // 실제 WebRTC 처럼 offer 를 만드는 데 시간이 걸린다(ICE 수집). 그 사이에 끊는다.
        media.offerDelay = 100.milliseconds
        val call = client.connect("01000000001", "07000000001")
        call.hangup()
        assertEquals(Call.State.Ended(VoiceCallEndReason.LocalHangup), call.state)
        delay(200)
        assertFalse("끊은 발신의 INVITE 가 나갔다", t.sent.any { it.method == "INVITE" })
    }

    /** 연결을 여는 중에 끊어도(등록 전 첫 발신) INVITE 가 나가지 않는다. */
    @Test
    fun hangupWhileConnectingSendsNoInvite() = test {
        val (client, t, media) = makeClient()
        // 실제 WebRTC 처럼 offer 를 만드는 데 시간이 걸린다(ICE 수집). 그 사이에 끊는다.
        media.offerDelay = 100.milliseconds
        val call = client.connect("01000000001", "07000000001")
        call.hangup()
        assertEquals(Call.State.Ended(VoiceCallEndReason.LocalHangup), call.state)
        delay(200)
        assertFalse("끊은 발신의 INVITE 가 나갔다", t.sent.any { it.method == "INVITE" })
    }

    // 통화 제어

    @Test
    fun muteAndDigitsGoToMedia() = test {
        val (client, t, media, d) = registered()
        val call = client.connect("01000000001", "07000000001")
        val inv = t.next { it.method == "INVITE" }
        t.deliver(reply(inv, 200, "OK", toTag = "x1", extra = listOf("Contact" to "<sip:a@192.0.2.5>"), body = "v=0\r\n"))
        assertTrue(eventually { call.state == Call.State.Connected })
        call.setMuted(true)
        assertTrue(call.isMuted)
        assertTrue(media.sessions.first().lastMuted)
        assertTrue(eventually { d.callStates.size >= 3 })
        call.sendDigits("1#")
        assertEquals("1#", media.sessions.first().digits)
        if (call.state !is Call.State.Connected) fail("상태가 바뀌면 안 된다")
    }
}
