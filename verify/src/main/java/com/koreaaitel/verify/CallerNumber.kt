package com.koreaaitel.verify

import java.security.KeyPair
import java.time.Instant
import java.util.UUID
import kotlinx.serialization.Serializable

public enum class CallerOperator(internal val code: String, public val title: String) {
    SKT("SKT", "SKT"),
    KT("KT", "KT"),
    LGU("LGU", "LG U+"),
    SKT_MVNO("SKT_MVNO", "SKT 알뜰폰"),
    KT_MVNO("KT_MVNO", "KT 알뜰폰"),
    LGU_MVNO("LGU_MVNO", "LG U+ 알뜰폰"),
}

/** Sent straight to KoreaAITel and kept only while the request runs. Do not store or log it. */
public class CallerApplicant private constructor(
    internal val name: String, internal val identityNumber: String, internal val carrier: CallerOperator
) {
    override fun toString(): String = "CallerApplicant(redacted)"

    public companion object {
        /**
         * Returns null when the input is malformed.
         * @param birthDate First six digits of the resident registration number.
         * @param genderDigit The next single digit. Never ask for the remaining six.
         */
        @JvmStatic
        public fun of(name: String, birthDate: String, genderDigit: String, carrier: CallerOperator): CallerApplicant? {
            val trimmed = name.trim()
            if (trimmed.length !in 1..50 || !birthDate.matches(Regex("[0-9]{6}")) ||
                !genderDigit.matches(Regex("[1-8]"))) return null
            return CallerApplicant(trimmed, birthDate + genderDigit, carrier)
        }
    }
}

public class CallerCodeDelivery internal constructor(
    /** Enable a "send again" button after this time. */
    public val resendAfter: Instant,
    public val expiresAt: Instant,
)

public class CallerNumberRegistration internal constructor(
    /** Identifies this caller within your organization. Confirm it from your server before trusting it. */
    public val callerProfileId: String,
    /** Save this. Every call needs it. */
    public val deviceBindingId: String,
)

/** The exact text the person agrees to. A new text needs a new version on the server first. */
public object CallerConsent {
    public const val VERSION: String = "2026-12-23"
    public const val TITLE: String = "010 발신번호 등록을 위한 정보 수집·이용 동의"
    public const val PRIVACY_POLICY: String = "https://koreaaitel.com/privacy"
    public val TEXT: String = """
        한국AI통신은 010 번호를 본인이 쓰는지 확인하고 발신번호 도용을 막기 위해 아래 정보를 처리합니다.

        항목: 이름, 생년월일, 성별, 내·외국인 구분, 통신사, 휴대전화번호, 연계정보(CI)
        처리 방법: 본인확인기관(㈜다날, 포트원)을 통해 휴대전화 본인확인을 진행합니다. 이름, 주민등록번호 앞 7자리, 인증번호는 저장하지 않습니다.
        보유기간: 휴대전화번호, 통신사, 연계정보를 변환한 값은 발신번호 등록을 해지할 때까지 보관합니다.

        동의를 거부할 수 있으나, 동의하지 않으면 010 번호로 전화를 걸 수 없습니다.
    """.trimIndent()
}

internal class CallerSession(
    val id: String, val token: String, val challenge: String, val expires: Double, val key: KeyPair
)

@Serializable internal class CallerStart(
    val verificationSessionId: String, val policyId: String, val policyVersion: Int, val platform: String,
    val challenges: List<Requirement>, val challenge: String, val consentVersion: String, val expires: Double
) {
    fun validate(id: String, now: Double = System.currentTimeMillis() / 1000.0) {
        val steps = challenges.map { Triple(it.type, it.method, it.provider) }
        checkResponse(verificationSessionId == id && platform == "android" &&
            policyId == "caller_number" && policyVersion == 1 &&
            challenges.size == 2 && challenges.all { it.required } &&
            Triple("identity", "carrier_sms", "koreaaitel") in steps &&
            Triple("device_binding", "device_signature", "koreaaitel") in steps &&
            challenge.matches(Regex("kat-verify-v1[.][A-Za-z0-9_-]{43}")) &&
            expires > now && expires <= now + 630)
        if (consentVersion != CallerConsent.VERSION) throw VerifyException(Reason.UPDATE_REQUIRED)
    }
}

@Serializable internal class CallerSent(
    val verificationSessionId: String, val status: String, val resendAfterSeconds: Long
)

@Serializable internal class CallerResult(
    val verificationSessionId: String, val policyId: String, val policyVersion: Int, val platform: String,
    val channel: String, val status: String, val phoneNumberVerified: Boolean, val deviceBound: Boolean,
    val deviceBindingId: String? = null, val callerProfileId: String? = null
) {
    /** null while the session is not verified. */
    fun registration(id: String): CallerNumberRegistration? {
        checkResponse(verificationSessionId == id && policyId == "caller_number" && policyVersion == 1 &&
            platform == "android" && channel == "carrier_sms" &&
            phoneNumberVerified == (status == "verified") && deviceBound == phoneNumberVerified)
        if (status != "verified") return null
        checkResponse(callerProfileId?.matches(Regex("CP_[a-f0-9]{32}")) == true &&
            deviceBindingId?.matches(bindingId) == true)
        return CallerNumberRegistration(callerProfileId!!, deviceBindingId!!)
    }
}

/** Access for exactly one call. Start it right away; it expires in 30 seconds and cannot be reused. */
public class CallerCallAccess internal constructor(
    /** Use as the call UUID. The server accepts no other value for this access. */
    public val callId: UUID,
    public val destination: String,
    /** The number the other person sees, masked. */
    public val maskedCaller: String,
    public val line: String,
    public val username: String,
    public val password: String,
    public val realm: String,
    public val webSocketUrl: String,
    public val iceServers: List<IceServer>,
    public val expiresAt: Instant,
) {
    public class IceServer internal constructor(
        public val urls: List<String>, public val username: String?, public val credential: String?
    )
    override fun toString(): String = "CallerCallAccess(redacted)"
}
