package com.koreaaitel.verify

import android.content.Context
import android.content.Intent
import java.security.GeneralSecurityException
import java.security.KeyPair
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** One instance per signed-in user. Never supply an account API key. */
public class KoreaAITelVerify internal constructor(
    private val transport: Transport,
    private val key: (Boolean) -> KeyPair,
    private val supported: () -> Boolean,
    private val appKeys: AppKeys? = null
) {
    public constructor(context: Context, backend: String, userScope: String, accessToken: suspend () -> String) :
        this(Transport(backend, accessToken), Installation(userScope)::load, supportCheck(context.applicationContext),
            HardwareAppKeys(context.applicationContext))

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
    @Volatile private var caller: CallerSession? = null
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

    // 010 caller number. Build your own screens around these functions.

    /** Starts registration. Your server adds the app and user, and must forward `policyId`. */
    public suspend fun beginCallerNumber(number: String, idempotencyKey: UUID = UUID.randomUUID()): Unit = exclusive {
        if (!number.matches(Regex("010[0-9]{8}"))) throw VerifyException(Reason.INVALID_PHONE)
        if (pendingSessionId != null) throw VerifyException(Reason.BUSY)
        val signer = withContext(Dispatchers.IO) { key(true) }
        val spki = signer.public.encoded
        val ticket = decode<Ticket>(transport.call("POST", "verification-sessions", mapOf(
            "policyId" to "caller_number", "keyFingerprint" to spki.fingerprint(), "phoneNumber" to number,
            "platform" to "android", "idempotencyKey" to idempotencyKey.toString()
        )))
        val id = ticket.verificationSessionId
        checkResponse(sessionId.matches(id))
        pendingSessionId = id
        val token = ticket.sessionToken ?: throw VerifyException(Reason.DUPLICATE)
        val start = decode<CallerStart>(transport.call("POST", "verification-sessions/$id/start",
            mapOf("publicKey" to spki.base64()), token))
        start.validate(id)
        caller = CallerSession(id, token, start.challenge, start.expires, signer)
    }

    /**
     * Requests a code. Your screen shows [CallerConsent.TEXT] first and the person agrees to it.
     * @param consentVersion The [CallerConsent.VERSION] of the text the person agreed to.
     */
    public suspend fun sendCallerCode(applicant: CallerApplicant, consentVersion: String): CallerCodeDelivery {
        if (consentVersion != CallerConsent.VERSION) throw VerifyException(Reason.UPDATE_REQUIRED)
        return deliver("send", mapOf(
            "name" to applicant.name, "identityNumber" to applicant.identityNumber,
            "operator" to applicant.carrier.code, "consentVersion" to consentVersion))
    }

    public suspend fun resendCallerCode(): CallerCodeDelivery = deliver("resend", emptyMap())

    private fun activeCaller(): CallerSession {
        val session = caller ?: throw VerifyException(Reason.EXPIRED)
        if (session.expires <= System.currentTimeMillis() / 1000.0) throw VerifyException(Reason.EXPIRED)
        return session
    }

    private suspend fun deliver(step: String, fields: Map<String, String>): CallerCodeDelivery = exclusive {
        val session = activeCaller()
        val raw = try {
            transport.call("POST", "verification-sessions/${session.id}/identity/$step", fields, session.token, 25)
        } catch (e: VerifyException) {
            throw when (e.reason) {
                // No answer is not proof that nothing was sent.
                Reason.NETWORK -> VerifyException(Reason.SEND_UNCONFIRMED)
                Reason.UNAUTHORIZED -> VerifyException(Reason.EXPIRED)
                else -> e
            }
        }
        val sent = decode<CallerSent>(raw)
        checkResponse(sent.verificationSessionId == session.id && sent.status == "code_sent" &&
            sent.resendAfterSeconds in 0..600)
        CallerCodeDelivery(Instant.now().plusSeconds(sent.resendAfterSeconds),
            Instant.ofEpochMilli((session.expires * 1000).toLong()))
    }

    /** Confirms the code and binds this installation to the number. */
    public suspend fun completeCallerNumber(code: String): CallerNumberRegistration = exclusive {
        if (!code.matches(Regex("[0-9]{6}"))) throw VerifyException(Reason.CODE_INVALID)
        val session = activeCaller()
        val signature = withContext(Dispatchers.IO) { session.key.sign(session.challenge) }
        val raw = try {
            transport.call("POST", "verification-sessions/${session.id}/complete",
                mapOf("challenge" to session.challenge, "signature" to signature, "code" to code), session.token, 45)
        } catch (e: VerifyException) {
            when (e.reason) {
                // The registration may have finished and closed the token before its answer was lost.
                Reason.NETWORK, Reason.UNAUTHORIZED -> return@exclusive settle(session)
                Reason.REFUSED, Reason.PHONE_MISMATCH -> clearCaller(session.id)
                else -> Unit
            }
            throw e
        }
        val value = decode<CallerResult>(raw).registration(session.id) ?: throw VerifyException(Reason.INVALID_RESPONSE)
        clearCaller(session.id)
        value
    }

    private suspend fun settle(session: CallerSession): CallerNumberRegistration {
        currentCoroutineContext().ensureActive()
        val raw = try {
            transport.call("GET", "verification-sessions/${session.id}")
        } catch (_: VerifyException) {
            throw VerifyException(Reason.UNCONFIRMED)
        }
        val result = decode<CallerResult>(raw)
        val value = result.registration(session.id)
        if (value == null && result.status == "pending") throw VerifyException(Reason.UNCONFIRMED)
        clearCaller(session.id)
        return value ?: throw VerifyException(Reason.EXPIRED)
    }

    private fun clearCaller(id: String) {
        if (pendingSessionId != id) return
        caller = null
        pendingSessionId = null
    }

    /** Ends an unfinished registration, for example when the person closes the screen. */
    public suspend fun cancelCallerNumber(): Unit = exclusive {
        val id = pendingSessionId ?: return@exclusive
        val result = decode<CallerResult>(transport.call("DELETE", "verification-sessions/$id"))
        checkResponse(result.registration(id) == null && result.status != "pending")
        clearCaller(id)
    }

    /** Asks for one call from the registered number. Call it when the person taps the call button. */
    public suspend fun authorizeCall(destination: String, deviceBindingId: String): CallerCallAccess =
        authorizeCall(destination, deviceBindingId, UUID.randomUUID())

    internal suspend fun authorizeCall(destination: String, binding: String, callId: UUID): CallerCallAccess = exclusive {
        checkResponse(bindingId.matches(binding))
        if (!destination.matches(Regex("[0-9]{8,11}"))) throw VerifyException(Reason.DESTINATION_NOT_ALLOWED)
        val keys = appKeys ?: throw VerifyException(Reason.UNSUPPORTED)
        val signer = withContext(Dispatchers.IO) { key(false) }
        val appKey = enrolledKey(binding, signer, keys)
        val issuedAt = System.currentTimeMillis()
        val statement = "kat-caller-call-v1.$binding.$callId.$destination.$issuedAt"
        val (signature, assertion) = withContext(Dispatchers.IO) {
            signer.sign(statement).let { it to appKey.sign("$statement.$it") }
        }
        decode<CallReply>(transport.device("$binding/calls", buildJsonObject {
            put("destination", destination)
            put("callUuid", callId.toString())
            put("issuedAt", issuedAt)
            put("signature", signature)
            put("assertion", assertion)
        })).access(callId, destination)
    }

    /** Attests this app once per registration, on the first call. */
    private suspend fun enrolledKey(binding: String, signer: KeyPair, keys: AppKeys): KeyPair {
        val saved = withContext(Dispatchers.IO) { keys.load(binding) }
        if (saved != null && keys.isEnrolled(binding)) return saved
        val issuedAt = System.currentTimeMillis()
        val proof = withContext(Dispatchers.IO) { signer.sign("kat-caller-key-v1.$binding.$issuedAt") }
        val reply = decode<KeyChallenge>(transport.device("$binding/key-challenge", buildJsonObject {
            put("issuedAt", issuedAt)
            put("signature", proof)
        }))
        if (reply.registered) {
            // An earlier answer was lost if the key is still here. Otherwise the server pinned a key we no longer have.
            if (saved == null) throw VerifyException(Reason.REGISTRATION_INVALID)
            keys.setEnrolled(binding)
            return saved
        }
        val nonce = reply.nonce.orEmpty()
        val challenge = reply.challenge.orEmpty()
        checkResponse(nonce.matches(Regex("[a-f0-9]{64}")) &&
            challenge.matches(Regex("kat-caller-key-v1[.][a-f0-9]{64}")))
        val attested = withContext(Dispatchers.IO) { keys.create(binding, challenge) }
        val keyId = attested.key.public.encoded.sha256().base64()
        val signature = withContext(Dispatchers.IO) { signer.sign("kat-caller-key-v1.$binding.$nonce.$keyId") }
        val done = decode<KeyReply>(transport.device("$binding/key", buildJsonObject {
            put("nonce", nonce)
            put("keyId", keyId)
            put("attestation", attested.certificates.fold(ByteArray(0)) { all, next -> all + next }.base64())
            put("signature", signature)
        }))
        checkResponse(done.registered)
        keys.setEnrolled(binding)
        return attested.key
    }
}
