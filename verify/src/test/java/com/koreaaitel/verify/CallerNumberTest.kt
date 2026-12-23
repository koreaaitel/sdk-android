package com.koreaaitel.verify

import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PublicKey
import java.security.Signature
import java.time.Instant
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Request
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class CallerNumberTest {
    private val id = "VS_" + "b".repeat(32)
    private val binding = "DB_" + "d".repeat(32)
    private val profile = "CP_" + "e".repeat(32)
    private val token = "vst_" + "a".repeat(43)
    private val challenge = "kat-verify-v1." + "a".repeat(43)
    private val callId = UUID.fromString("3235b977-95c2-45c6-b8a2-871b41cf6583")
    private fun pair() = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
    private val signer = pair()
    private val requests = mutableListOf<Request>()
    private val replies = ArrayDeque<Any>()
    private val applicant = CallerApplicant.of(" 홍길동 ", "900101", "1", CallerOperator.LGU)!!

    private val keys = object : AppKeys {
        var key: KeyPair? = null
        var enrolled = false
        var challenge = ""
        var created = 0
        override fun load(binding: String) = key
        override fun create(binding: String, challenge: String): AppKeys.Attested {
            this.challenge = challenge
            created++
            return AppKeys.Attested(pair().also { key = it }, listOf(byteArrayOf(1), byteArrayOf(2), byteArrayOf(3)))
        }
        override fun isEnrolled(binding: String) = enrolled
        override fun setEnrolled(binding: String) { enrolled = true }
    }

    private val sdk = KoreaAITelVerify(Transport("https://customer.invalid", { "login" }) {
        requests.add(it)
        when (val next = replies.removeFirst()) {
            is Reason -> throw VerifyException(next)
            else -> next as String
        }
    }, { signer }, { false }, keys)

    private val ticket = """{"verificationSessionId":"$id","sessionToken":"$token"}"""
    private fun start(consent: String = CallerConsent.VERSION) = """{"verificationSessionId":"$id","platform":"android",
        "policyId":"caller_number","policyVersion":1,"consentVersion":"$consent","challenge":"$challenge",
        "expires":${Instant.now().epochSecond + 600},"challenges":[
        {"id":"1","type":"identity","method":"carrier_sms","provider":"koreaaitel","required":true},
        {"id":"2","type":"device_binding","method":"device_signature","provider":"koreaaitel","required":true}]}"""
    private val sent = """{"verificationSessionId":"$id","status":"code_sent","resendAfterSeconds":30,"expires":1}"""
    private fun result(status: String): String {
        val ok = status == "verified"
        fun value(v: String) = if (ok) "\"$v\"" else "null"
        return """{"verificationSessionId":"$id","policyId":"caller_number","policyVersion":1,"platform":"android",
            "channel":"carrier_sms","status":"$status","phoneNumberVerified":$ok,"deviceBound":$ok,
            "deviceBindingId":${value(binding)},"callerProfileId":${value(profile)}}"""
    }
    private val nonce = "f".repeat(64)
    private val keyChallenge = "kat-caller-key-v1." + "9".repeat(64)
    private val fresh = """{"registered":false,"nonce":"$nonce","challenge":"$keyChallenge"}"""
    private fun access(username: String = "cncall_" + "1".repeat(32), url: String = "wss://sip.claw-ops.com:5063") =
        """{"callUuid":"$callId","caller":"010****0001","expiresAt":"2026-12-23T09:11:11.622Z",
        "sip":{"wsUrl":"$url","realm":"a.sip.claw-ops.com","username":"$username","password":"p","from":"07000000001"},
        "iceServers":[{"urls":"stun:s"},{"urls":["turn:t","turns:t"],"username":"u","credential":"c"}]}"""

    private fun body(index: Int): JsonObject = Buffer().let {
        requests[index].body!!.writeTo(it)
        Json.parseToJsonElement(it.readUtf8()).jsonObject
    }
    private fun JsonObject.text(name: String) = getValue(name).jsonPrimitive.content
    private fun signed(key: PublicKey, text: String, signature: String) = Signature.getInstance("SHA256withECDSA").run {
        initVerify(key)
        update(text.toByteArray())
        verify(Base64.getDecoder().decode(signature))
    }
    private suspend fun expect(reason: Reason, block: suspend () -> Unit) {
        val e = try { block(); null } catch (e: VerifyException) { e }
        assertEquals(reason, e?.reason)
        assertFalse(e!!.message!!.isBlank())
    }
    private suspend fun begin() {
        replies.addAll(listOf(ticket, start(), sent))
        sdk.beginCallerNumber("01000000001")
        sdk.sendCallerCode(applicant, CallerConsent.VERSION)
    }

    @Test fun registersThroughTheCustomerServerAndSendsIdentityDirectly() = runTest {
        begin()
        replies.add(result("verified"))
        val done = sdk.completeCallerNumber("123456")
        assertEquals(listOf(profile, binding), listOf(done.callerProfileId, done.deviceBindingId))
        assertNull(sdk.pendingSessionId)
        assertEquals("https://customer.invalid/v2/verification-sessions", requests[0].url.toString())
        assertEquals("caller_number", body(0).text("policyId"))
        assertEquals("Bearer login", requests[0].header("Authorization"))
        assertEquals("https://api.koreaaitel.com/sdk/v2/verification-sessions/$id/identity/send", requests[2].url.toString())
        assertEquals("Bearer $token", requests[2].header("Authorization"))
        assertEquals(mapOf("name" to "홍길동", "identityNumber" to "9001011", "operator" to "LGU",
            "consentVersion" to CallerConsent.VERSION), body(2).mapValues { it.value.jsonPrimitive.content })
        assertTrue(signed(signer.public, challenge, body(3).text("signature")))
        assertFalse(applicant.toString().contains("9001011"))
    }

    @Test fun refusesUnknownConsentAndBadInput() = runTest {
        assertNull(CallerApplicant.of("", "900101", "1", CallerOperator.SKT))
        assertNull(CallerApplicant.of("x", "90010", "1", CallerOperator.SKT))
        assertNull(CallerApplicant.of("x", "900101", "9", CallerOperator.SKT))
        expect(Reason.INVALID_PHONE) { sdk.beginCallerNumber("0101") }
        expect(Reason.UPDATE_REQUIRED) { sdk.sendCallerCode(applicant, "2000-01-01") }
        replies.addAll(listOf(ticket, start("2099-01-01")))
        expect(Reason.UPDATE_REQUIRED) { sdk.beginCallerNumber("01000000001") }
        replies.add(result("canceled"))
        sdk.cancelCallerNumber()
        assertNull(sdk.pendingSessionId)
        assertEquals("DELETE", requests.last().method)
    }

    @Test fun lostAnswersNeverResendOrLoseTheRegistration() = runTest {
        replies.addAll(listOf(ticket, start(), Reason.NETWORK))
        sdk.beginCallerNumber("01000000001")
        expect(Reason.SEND_UNCONFIRMED) { sdk.sendCallerCode(applicant, CallerConsent.VERSION) }
        assertEquals(3, requests.size)
        replies.add(Reason.CODE_INVALID)
        expect(Reason.CODE_INVALID) { sdk.completeCallerNumber("111111") }
        replies.addAll(listOf(Reason.NETWORK, result("pending")))
        expect(Reason.UNCONFIRMED) { sdk.completeCallerNumber("123456") }
        replies.addAll(listOf(Reason.NETWORK, result("verified")))
        assertEquals(binding, sdk.completeCallerNumber("123456").deviceBindingId)
        begin()
        replies.add(Reason.REFUSED)
        expect(Reason.REFUSED) { sdk.completeCallerNumber("123456") }
        assertNull(sdk.pendingSessionId)
    }

    @Test fun attestsOnceThenSignsEveryCallWithBothKeys() = runTest {
        replies.addAll(listOf(fresh, """{"registered":true}""", access()))
        val call = sdk.authorizeCall("01099990000", binding, callId)
        assertEquals(listOf("010****0001", "07000000001", callId), listOf(call.maskedCaller, call.line, call.callId))
        assertEquals(listOf("stun:s"), call.iceServers[0].urls)
        assertEquals(2, call.iceServers[1].urls.size)
        assertFalse(call.toString().contains("cncall"))
        assertEquals(keyChallenge, keys.challenge)
        val app = keys.key!!.public
        body(1).let {
            assertEquals(app.encoded.sha256().base64(), it.text("keyId"))
            assertEquals("AQID", it.text("attestation"))
            assertTrue(signed(signer.public, "kat-caller-key-v1.$binding.$nonce.${it.text("keyId")}", it.text("signature")))
        }
        body(2).let {
            assertFalse(it.getValue("issuedAt").jsonPrimitive.isString)
            val statement = "kat-caller-call-v1.$binding.$callId.01099990000.${it.text("issuedAt")}"
            assertTrue(signed(signer.public, statement, it.text("signature")))
            assertTrue(signed(app, statement + "." + it.text("signature"), it.text("assertion")))
        }
        assertTrue(requests.all { it.header("Authorization") == null })
        replies.add(access())
        sdk.authorizeCall("01099990000", binding, callId)
        assertEquals(4, requests.size)
        for (bad in listOf(access(username = "parent"), access(url = "wss://evilclaw-ops.com"), access(url = "ws://sip.claw-ops.com"))) {
            replies.add(bad)
            expect(Reason.INVALID_RESPONSE) { sdk.authorizeCall("01099990000", binding, callId) }
        }
        expect(Reason.DESTINATION_NOT_ALLOWED) { sdk.authorizeCall("+821099990000", binding, callId) }
    }

    @Test fun recoversWhenTheEnrolmentAnswerIsLost() = runTest {
        replies.addAll(listOf(fresh, Reason.NETWORK))
        expect(Reason.NETWORK) { sdk.authorizeCall("01099990000", binding, callId) }
        // The server had stored the key.
        replies.addAll(listOf("""{"registered":true}""", access()))
        sdk.authorizeCall("01099990000", binding, callId)
        assertEquals(1, keys.created)
        // Reinstalled app: the server knows a key this installation no longer has.
        keys.key = null
        replies.add("""{"registered":true}""")
        expect(Reason.REGISTRATION_INVALID) { sdk.authorizeCall("01099990000", binding, callId) }
    }

    @Test fun serverCodesKeepTheirMeaning() {
        fun reason(code: Int, body: String) = try { checkStatus(code, null, body); null } catch (e: VerifyException) { e.reason }
        assertEquals(Reason.REGISTRATION_INVALID, reason(409, """{"code":"caller_unavailable"}"""))
        assertEquals(Reason.SEND_UNCONFIRMED, reason(503, """{"code":"identity_send_unconfirmed"}"""))
        assertEquals(Reason.STOPPED, reason(503, """{"code":"other"}"""))
        assertEquals(Reason.UNAUTHORIZED, reason(401, "<html>"))
        assertNull(reason(200, ""))
    }
}
