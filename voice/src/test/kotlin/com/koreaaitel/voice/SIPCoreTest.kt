package com.koreaaitel.voice

import com.koreaaitel.voice.sip.DigestAuth
import com.koreaaitel.voice.sip.DigestChallenge
import com.koreaaitel.voice.sip.DigestCredentials
import com.koreaaitel.voice.sip.SIPHeaders
import com.koreaaitel.voice.sip.SIPMessage
import com.koreaaitel.voice.sip.SIPNameAddr
import com.koreaaitel.voice.sip.SIPParseException
import com.koreaaitel.voice.sip.SIPURI
import com.koreaaitel.voice.ua.SIPUserAgent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SIPCoreTest {
    @Test
    fun parsesCompactFoldedHeadersAndBodyByContentLength() {
        val text = "SIP/2.0 200 OK\r\n" +
            "v: SIP/2.0/WSS a.invalid;branch=z9hG4bKx;rport\r\n" +
            "f: <sip:a@r>;tag=1\r\n" +
            "t: <sip:b@r>\r\n" +
            " ;tag=2\r\n" +
            "i: abc\r\n" +
            "CSeq: 7 INVITE\r\n" +
            "Record-Route: <sip:p1;lr>, <sip:p2;lr>\r\n" +
            "l: 4\r\n\r\n" +
            "body-extra"
        val m = SIPMessage.parse(text)
        assertEquals(200, m.statusCode)
        assertEquals("z9hG4bKx", m.topViaBranch)
        assertEquals("abc", m.callId)
        assertEquals("2", m.toTag)
        assertEquals(7L, m.cseq?.number)
        assertEquals("INVITE", m.cseq?.method)
        assertEquals(listOf("<sip:p1;lr>", "<sip:p2;lr>"), m.headers.values("Record-Route"))
        assertEquals("body", m.body)
    }

    @Test
    fun rejectsNegativeOrNonNumericContentLength() {
        for (bad in listOf("-1", "abc", "9999999999999999999999")) {
            assertThrows(bad, SIPParseException::class.java) {
                SIPMessage.parse("SIP/2.0 200 OK\r\nContent-Length: $bad\r\n\r\nx")
            }
        }
    }

    @Test
    fun serializeRoundTripSetsContentLength() {
        val h = SIPHeaders()
        h.add("Via", "SIP/2.0/WSS x.invalid;branch=z9hG4bK1")
        h.add("Content-Length", "999")
        val m = SIPMessage(SIPMessage.StartLine.Request("OPTIONS", "sip:r"), h, "한글")
        val text = m.serialized()
        assertTrue(text.contains("Content-Length: 6\r\n"))
        assertFalse(text.contains("999"))
        assertEquals("한글", SIPMessage.parse(text).body)
    }

    @Test
    fun nameAddrAndUriParams() {
        val na = SIPNameAddr.parse("\"Kim\" <sip:mrd_1@h.invalid;transport=ws;pn-prid=ab>;+sip.instance=\"<urn:uuid:1>\";expires=3600")!!
        assertEquals("Kim", na.displayName)
        assertEquals("3600", na.param("expires"))
        assertEquals("<urn:uuid:1>", na.param("+sip.instance"))
        val uri = SIPURI.parse(na.uri)!!
        assertEquals("mrd_1", uri.user)
        assertEquals("h.invalid", uri.host)
        assertEquals("ab", uri.params.value("pn-prid"))
        assertEquals(5063, SIPURI.parse("sip:192.0.2.3:5063;lr")?.port)
        // <> 없는 addr-spec 은 ; 뒤가 헤더 파라미터다.
        assertEquals("9", SIPNameAddr.parse("sip:a@b;tag=9")?.param("tag"))
    }

    /** RFC 2617 §3.5 예시 값. */
    @Test
    fun digestMatchesRfc2617Example() {
        val ch = DigestChallenge.parse(
            "Digest realm=\"testrealm@host.com\", qop=\"auth,auth-int\", nonce=\"dcd98b7102dd2f0e8b11d0f600bfb0c093\", opaque=\"5ccc069c403ebaf9f0171e9517f40e41\"",
        )!!
        val v = DigestAuth.authorization(
            ch,
            DigestCredentials("Mufasa", "Circle Of Life"),
            method = "GET", uri = "/dir/index.html", nonceCount = 1, cnonce = "0a4f113b",
        )
        assertTrue(v, v.contains("response=\"6629fae49393a05397450978507c4ef1\""))
        assertTrue(v.contains("nc=00000001"))
        assertTrue(v.contains("opaque=\"5ccc069c403ebaf9f0171e9517f40e41\""))
    }

    @Test
    fun cancelReasonAnsweredElsewhere() {
        val h = SIPHeaders()
        h.add("Reason", "SIP;cause=200;text=\"Call completed elsewhere\"")
        assertEquals(
            VoiceCallEndReason.AnsweredElsewhere,
            SIPUserAgent.cancelReason(SIPMessage(SIPMessage.StartLine.Request("CANCEL", "sip:x"), h)),
        )
        assertEquals(
            VoiceCallEndReason.CallerCancelled,
            SIPUserAgent.cancelReason(SIPMessage(SIPMessage.StartLine.Request("CANCEL", "sip:x"))),
        )
    }

    @Test
    fun fcmUsesCallerNumberAndPreservesWithheldNumbers() {
        val legacy = pushPayload("5b1e0a3c-6f0e-4b8e-9a7b-3c2d1e0f9a8b")
        assertEquals(legacy["from"], VoicePushPayload.from(legacy)?.from)
        val fcm = legacy - "from" + ("callerNumber" to "+821000000001")
        assertEquals("+821000000001", VoicePushPayload.from(fcm)?.from)
        assertNull(VoicePushPayload.from(legacy + ("callerNumber" to ""))?.from)
    }

    @Test
    fun pushPayloadMatchesServerShape() {
        val p = VoicePushPayload.from(
            mapOf(
                "type" to "incoming_call", "callUuid" to "5b1e0a3c-6f0e-4b8e-9a7b-3c2d1e0f9a8b",
                "line" to "+827000000001", "from" to "", "expiresAt" to "1795060000000",
            ),
        )
        assertNotNull(p)
        assertNull(p?.from) // 표시제한은 빈 문자열로 온다
        assertEquals(1_795_060_000L, p?.expiresAt?.epochSecond)
        assertNull(VoicePushPayload.from(mapOf("type" to "missed_call", "callUuid" to "x")))
        for (invalid in listOf("NaN", "Infinity", "1e50")) {
            val data = pushPayload("5b1e0a3c-6f0e-4b8e-9a7b-3c2d1e0f9a8b") + ("expiresAt" to invalid)
            assertNull(VoicePushPayload.from(data))
        }
    }
}
