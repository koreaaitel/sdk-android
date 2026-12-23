package com.koreaaitel.verify

import java.security.KeyPairGenerator
import java.security.Signature
import java.time.Instant
import java.util.Base64
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.Request
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class ContractTest {
    private val id = "VS_" + "b".repeat(32)
    private val binding = "DB_" + "d".repeat(32)
    private val cid = "VC_" + "c".repeat(32)
    private val suffix = "a".repeat(43)
    private val phone = "01000000000"
    private val signer = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
    private val requests = mutableListOf<Request>()
    private val replies = ArrayDeque<String>()
    private val ticket = """{"verificationSessionId":"$id","sessionToken":"vst_$suffix"}"""
    private val policy = """"platform":"android","policyId":"mobile_basic","policyVersion":1"""
    private val start = """{"verificationSessionId":"$id",$policy,"challenges":[
        {"id":"1","type":"phone_number","method":"sms_inbound","provider":"koreaaitel","required":true},
        {"id":"2","type":"device_binding","method":"device_signature","provider":"koreaaitel","required":true}],
        "challenge":"kat-verify-v1.$suffix","expires":${Instant.now().epochSecond + 120},
        "sendTo":"07000000000","body":"123456"}"""
    private val proof = """{"deviceBindingId":"$binding","challengeId":"$cid",
        "challenge":"kat-binding-v1.$suffix","expiresAt":"${Instant.now().plusSeconds(60)}"}"""
    private val active = """{"deviceBindingId":"$binding","platform":"android","challengeId":"$cid",
        "bindingVerified":true,"verifiedAt":"now","expiresAt":"later","status":"active"}"""

    private fun result(status: String): String {
        val ok = status == "verified"
        val value = if (ok) "\"$binding\"" else "null"
        return """{"verificationSessionId":"$id",$policy,"status":"$status","channel":"sms_inbound",
            "phoneNumberVerified":$ok,"deviceBound":$ok,"deviceBindingId":$value}"""
    }

    private fun client(supported: Boolean = true, existing: Boolean = true): KoreaAITelVerify {
        val http = Transport("https://customer.invalid/mobile", { "login" }) {
            requests.add(it)
            replies.removeFirst().also { raw -> if (raw == "timeout") throw VerifyException(Reason.NETWORK) }
        }
        return KoreaAITelVerify(http, { create ->
            if (!create && !existing) throw VerifyException(Reason.KEY)
            signer
        }, { supported })
    }

    private suspend fun expect(reason: Reason, block: suspend () -> Unit) {
        try {
            block()
            fail("Expected $reason")
        } catch (e: VerifyException) {
            assertEquals(reason, e.reason)
        }
    }

    private fun fields(index: Int): Map<String, String> {
        val buffer = Buffer()
        requests[index].body!!.writeTo(buffer)
        return Json.decodeFromString(buffer.readUtf8())
    }

    private fun assertSignature(index: Int, domain: String) {
        val values = fields(index)
        assertEquals(domain + suffix, values["challenge"])
        val sig = Base64.getDecoder().decode(values.getValue("signature"))
        val verifier = Signature.getInstance("SHA256withECDSA")
        verifier.initVerify(signer.public)
        verifier.update((domain + suffix).toByteArray())
        assertTrue(verifier.verify(sig))
        val other = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        verifier.initVerify(other.public)
        verifier.update((domain + suffix).toByteArray())
        assertFalse(verifier.verify(sig))
    }

    @Test fun enrollment() = runTest {
        replies.addAll(listOf(ticket, start, result("pending"), result("verified")))
        val sdk = client()
        assertEquals(id, sdk.verifyPhoneNumber(phone))
        assertEquals(binding, sdk.completeVerification().deviceBindingId)
        assertNull(sdk.pendingSessionId)
        assertEquals("https://customer.invalid/mobile/v2/verification-sessions", requests[0].url.toString())
        assertEquals("Bearer login", requests[0].header("Authorization"))
        assertEquals(signer.public.encoded.fingerprint(), fields(0)["keyFingerprint"])
        assertTrue(fields(0).getValue("keyFingerprint").matches(Regex("[a-f0-9]{64}")))
        assertFalse(fields(0).containsKey("externalUserId"))
        assertEquals(mapOf("publicKey" to signer.public.encoded.base64()), fields(1))
        for (request in requests.drop(1)) {
            assertEquals("api.koreaaitel.com", request.url.host)
            assertTrue(request.url.encodedPath.startsWith("/sdk/v2/verification-sessions/$id/"))
            assertEquals("Bearer vst_$suffix", request.header("Authorization"))
            assertEquals("android", request.header("X-Verify-Platform"))
            assertEquals("1.0.0", request.header("X-Verify-SDK-Version"))
        }
        assertSignature(2, "kat-verify-v1.")
    }

    @Test fun bindingLifecycle() = runTest {
        replies.addAll(listOf(active, proof, active, active.replace("active", "revoked")))
        val sdk = client()
        assertEquals("active", sdk.getBinding(binding).status)
        assertTrue(sdk.verifyBinding(binding))
        assertSignature(2, "kat-binding-v1.")
        sdk.unbindDevice(binding)
        assertEquals(listOf("GET", "POST", "POST", "DELETE"), requests.map { it.method })
        assertTrue(requests.all { it.url.host == "customer.invalid" })
    }

    @Test fun cancelAndNoReplay() = runTest {
        replies.addAll(listOf(ticket, start, result("canceled")))
        val sdk = client()
        sdk.verifyPhoneNumber(phone)
        expect(Reason.BUSY) { sdk.verifyPhoneNumber(phone) }
        sdk.cancelVerification(id)
        assertNull(sdk.pendingSessionId)
        expect(Reason.EXPIRED) { sdk.completeVerification() }
        assertEquals("DELETE", requests.last().method)
    }

    @Test fun recoveryAfterTimeout() = runTest {
        replies.addAll(listOf(ticket, start, "timeout", result("verified")))
        val sdk = client()
        sdk.verifyPhoneNumber(phone)
        assertEquals("verified", sdk.completeVerification().status)
        assertEquals("GET", requests.last().method)
    }

    @Test fun unsupportedDeviceAndMissingKey() = runTest {
        expect(Reason.UNSUPPORTED) { client(false).verifyPhoneNumber(phone) }
        expect(Reason.KEY) { client(existing = false).verifyBinding(binding) }
        expect(Reason.INVALID_PHONE) { client().verifyPhoneNumber("123") }
        expect(Reason.INVALID_RESPONSE) { client().getBinding("../owner") }
        assertTrue(requests.isEmpty())
    }

    @Test fun rejectInvalidInstructions() = runTest {
        for (field in listOf("android", "mobile_basic", "sms_inbound", "device_signature",
                "07000000000", "123456", "kat-verify-v1", id)) {
            replies.addAll(listOf(ticket, start.replace(field, "invalid")))
            expect(Reason.INVALID_RESPONSE) { client().verifyPhoneNumber(phone) }
        }
        expect(Reason.EXPIRED) { decode<Start>(start).validate(id, Instant.now().epochSecond + 400.0) }
    }

    @Test fun failClosedOnMismatch() = runTest {
        replies.addAll(listOf(proof.replace(binding, "wrong"), proof, active.replace(cid, "wrong"),
            result("verified").replace("true", "false"), result("verified").replace(id, "wrong")))
        val sdk = client()
        expect(Reason.INVALID_RESPONSE) { sdk.verifyBinding(binding) }
        expect(Reason.INVALID_RESPONSE) { sdk.verifyBinding(binding) }
        repeat(2) { expect(Reason.INVALID_RESPONSE) { sdk.getVerification(id) } }
    }

    @Test fun limitsAndStopped() = runTest {
        expect(Reason.RATE_LIMITED) { checkStatus(429, "20") }
        expect(Reason.STOPPED) { checkStatus(503, null) }
        expect(Reason.UNAUTHORIZED) { checkStatus(403, null) }
        expect(Reason.INVALID_RESPONSE) { checkStatus(307, null) }
        expect(Reason.INVALID_RESPONSE) { decode<Ticket>("{}") }
    }

    @Test fun rejectUnsafeBackendCredentials() = runTest {
        assertThrows(IllegalArgumentException::class.java) {
            Transport("http://customer.invalid", { "login" })
        }
        for (token in listOf("", "sk_example", "vst_example", "login\nheader")) {
            val http = Transport("https://customer.invalid", { token }) { error("unexpected request") }
            expect(Reason.UNAUTHORIZED) { http.call("GET", "device-bindings/$binding") }
        }
    }

    @Test fun duplicateAndBadToken() = runTest {
        replies.addAll(listOf("""{"verificationSessionId":"$id"}""", ticket.replace(suffix, "invalid")))
        expect(Reason.DUPLICATE) { client().verifyPhoneNumber(phone) }
        expect(Reason.INVALID_RESPONSE) { client().verifyPhoneNumber(phone) }
        assertEquals(2, requests.size)
    }
}
