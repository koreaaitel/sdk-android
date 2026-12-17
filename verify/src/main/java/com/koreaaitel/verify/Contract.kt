package com.koreaaitel.verify

import java.time.Instant
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

private val json = Json { ignoreUnknownKeys = true }
internal inline fun <reified T> decode(raw: String): T = try {
    json.decodeFromString<T>(raw)
} catch (_: SerializationException) {
    throw VerifyException(Reason.INVALID_RESPONSE)
}

internal val sessionId = Regex("VS_[a-f0-9]{32}")
internal val bindingId = Regex("DB_[a-f0-9]{32}")

@Serializable internal class Ticket(val verificationSessionId: String, val sessionToken: String? = null)
@Serializable internal class Requirement(
    val id: String, val type: String, val method: String, val provider: String, val required: Boolean
)

@Serializable internal class Start(
    val verificationSessionId: String, val policyId: String, val policyVersion: Int,
    val platform: String, val challenges: List<Requirement>, val challenge: String,
    val sendTo: String, val body: String, val expires: Double
) {
    fun validate(id: String, now: Double = System.currentTimeMillis() / 1000.0) {
        checkResponse(verificationSessionId == id && platform == "android" &&
            policyId == "mobile_basic" && policyVersion == 1 &&
            challenges.size == 2 && challenges.map { it.id }.distinct().size == 2 &&
            challenges.all { it.id.isNotBlank() && it.provider == "koreaaitel" && it.required } &&
            challenges.any { it.type == "phone_number" && it.method == "sms_inbound" } &&
            challenges.any { it.type == "device_binding" && it.method == "device_signature" } &&
            challenge.matches(Regex("kat-verify-v1[.][A-Za-z0-9_-]{43}")) &&
            sendTo.matches(Regex("070[0-9]{8}|1[568][0-9]{6}")) &&
            body.matches(Regex("[0-9]{6}")) && expires <= now + 330)
        if (expires <= now) throw VerifyException(Reason.EXPIRED)
    }
}

@Serializable public class VerificationResult internal constructor(
    public val verificationSessionId: String, public val status: String,
    public val phoneNumberVerified: Boolean, public val deviceBound: Boolean,
    public val deviceBindingId: String? = null,
    private val platform: String, private val channel: String,
    private val policyId: String, private val policyVersion: Int
) {
    internal fun validate(id: String) {
        checkResponse(verificationSessionId == id && platform == "android" &&
            policyId == "mobile_basic" && policyVersion == 1 && channel == "sms_inbound" &&
            status in setOf("pending", "verified", "canceled", "expired", "failed") &&
            phoneNumberVerified == (status == "verified") && deviceBound == phoneNumberVerified &&
            (if (deviceBound) deviceBindingId?.matches(bindingId) == true else deviceBindingId == null))
    }
}

@Serializable public class DeviceBinding internal constructor(
    public val deviceBindingId: String, public val status: String,
    public val verifiedAt: String, public val expiresAt: String,
    private val platform: String, internal val bindingVerified: Boolean? = null,
    internal val challengeId: String? = null
) {
    internal fun validate(id: String) {
        checkResponse(deviceBindingId == id && platform == "android" &&
            status in setOf("active", "suspended", "expired", "revoked"))
    }
}

@Serializable internal class Proof(
    val deviceBindingId: String, val challengeId: String, val challenge: String, val expiresAt: String
) {
    fun validate(id: String, now: Instant = Instant.now()) {
        val expiry = runCatching { Instant.parse(expiresAt) }.getOrNull()
        checkResponse(deviceBindingId == id && challengeId.matches(Regex("VC_[a-f0-9]{32}")) &&
            challenge.matches(Regex("kat-binding-v1[.][A-Za-z0-9_-]{43}")) &&
            expiry != null && expiry > now && expiry <= now.plusSeconds(120))
    }
}
