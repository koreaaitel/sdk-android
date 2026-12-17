package com.koreaaitel.verify

import android.content.Context
import android.content.Intent
import java.security.GeneralSecurityException
import java.security.KeyPair
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

/** One instance per signed-in user. Never supply an account API key. */
public class KoreaAITelVerify internal constructor(
    private val transport: Transport,
    private val key: (Boolean) -> KeyPair,
    private val supported: () -> Boolean
) {
    public constructor(context: Context, backend: String, userScope: String, accessToken: suspend () -> String) :
        this(Transport(backend, accessToken), Installation(userScope)::load, supportCheck(context.applicationContext))

    public companion object {
        private fun supportCheck(context: Context): () -> Boolean = { isSupported(context) }

        public fun isSupported(context: Context): Boolean = try {
            smsIntent(context, "", "")
            true
        } catch (_: VerifyException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    private class Pending(val start: Start, val token: String, val key: KeyPair)
    private val lock = Mutex()
    @Volatile private var pending: Pending? = null
    @Volatile public var pendingSessionId: String? = null
        private set

    private suspend fun <T> exclusive(block: suspend () -> T): T {
        if (!lock.tryLock()) throw VerifyException(Reason.BUSY)
        try {
            return block()
        } catch (_: GeneralSecurityException) {
            throw VerifyException(Reason.KEY)
        } finally {
            lock.unlock()
        }
    }

    public suspend fun prepareInstallation(): String = withContext(Dispatchers.IO) {
        key(true).public.encoded.fingerprint()
    }

    /** Returns a session ID. Ask the user to send the message using composeIntent. */
    public suspend fun verifyPhoneNumber(number: String, idempotencyKey: UUID = UUID.randomUUID()): String = exclusive {
        if (!supported()) throw VerifyException(Reason.UNSUPPORTED)
        if (!number.matches(Regex("010[0-9]{8}"))) throw VerifyException(Reason.INVALID_PHONE)
        if (pendingSessionId != null) throw VerifyException(Reason.BUSY)
        val signer = withContext(Dispatchers.IO) { key(true) }
        val spki = signer.public.encoded
        val ticket = decode<Ticket>(transport.call("POST", "verification-sessions", mapOf(
            "keyFingerprint" to spki.fingerprint(), "phoneNumber" to number,
            "platform" to "android", "idempotencyKey" to idempotencyKey.toString()
        )))
        val id = ticket.verificationSessionId
        checkResponse(sessionId.matches(id))
        pendingSessionId = id
        val token = ticket.sessionToken ?: throw VerifyException(Reason.DUPLICATE)
        val start = decode<Start>(transport.call("POST", "verification-sessions/$id/start",
            mapOf("publicKey" to spki.base64()), token))
        start.validate(id)
        pending = Pending(start, token, signer)
        id
    }

    public fun composeIntent(context: Context): Intent {
        val id = pendingSessionId ?: throw VerifyException(Reason.EXPIRED)
        val start = pending?.start ?: throw VerifyException(Reason.EXPIRED)
        start.validate(id)
        return smsIntent(context, start.sendTo, start.body)
    }

    /** Start only after the user confirms sending. Returning from the SMS app proves nothing. */
    public suspend fun completeVerification(): VerificationResult = exclusive {
        val p = pending ?: throw VerifyException(Reason.EXPIRED)
        val id = p.start.verificationSessionId
        p.start.validate(id)
        val signature = withContext(Dispatchers.IO) { p.key.sign(p.start.challenge) }
        val fields = mapOf("challenge" to p.start.challenge, "signature" to signature)
        var result: VerificationResult
        do {
            currentCoroutineContext().ensureActive()
            p.start.validate(id)
            val raw = try {
                transport.call("POST", "verification-sessions/$id/complete", fields, p.token)
            } catch (e: VerifyException) {
                if (e.reason != Reason.NETWORK) throw e
                currentCoroutineContext().ensureActive()
                return@exclusive session("GET", id)
            }
            result = accept(id, raw)
            if (result.status == "pending") delay(2000)
        } while (result.status == "pending")
        result
    }

    private fun accept(id: String, raw: String): VerificationResult {
        val result = decode<VerificationResult>(raw)
        result.validate(id)
        if (pendingSessionId == id && result.status != "pending") {
            pending = null
            pendingSessionId = null
        }
        return result
    }

    private suspend fun session(method: String, id: String): VerificationResult {
        checkResponse(sessionId.matches(id))
        return accept(id, transport.call(method, "verification-sessions/$id"))
    }

    public suspend fun getVerification(id: String): VerificationResult = exclusive { session("GET", id) }

    public suspend fun cancelVerification(id: String): VerificationResult = exclusive {
        session("DELETE", id).also { checkResponse(it.status in setOf("canceled", "expired", "failed")) }
    }

    private fun route(id: String): String {
        checkResponse(bindingId.matches(id))
        return "device-bindings/$id"
    }

    private suspend fun binding(method: String, id: String): DeviceBinding =
        decode<DeviceBinding>(transport.call(method, route(id))).also { it.validate(id) }

    public suspend fun getBinding(id: String): DeviceBinding = exclusive { binding("GET", id) }

    public suspend fun unbindDevice(id: String): Unit = exclusive {
        checkResponse(binding("DELETE", id).status in setOf("revoked", "expired"))
    }

    public suspend fun verifyBinding(id: String): Boolean = exclusive {
        val path = route(id) + "/challenges"
        val signer = withContext(Dispatchers.IO) { key(false) }
        val proof = decode<Proof>(transport.call("POST", path))
        proof.validate(id)
        val signature = withContext(Dispatchers.IO) { signer.sign(proof.challenge) }
        val result = decode<DeviceBinding>(transport.call("POST", "$path/${proof.challengeId}/verify",
            mapOf("challenge" to proof.challenge, "signature" to signature)))
        result.validate(id)
        checkResponse(result.status == "active" && result.bindingVerified == true &&
            result.challengeId == proof.challengeId)
        true
    }
}
