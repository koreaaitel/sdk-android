package com.koreaaitel.voice

import java.net.URI
import java.net.URISyntaxException
import java.time.Instant
import java.util.Locale
import java.util.UUID

/** 단말 SIP 자격. 고객사 앱은 자기 서버가 한국AI통신 API 로 받아 넘긴다(앱이 영구 자격을 갖지 않는다). */
data class VoiceCredential(
    /** SIP digest 사용자 이름. AoR 의 user 부분이기도 하다. */
    val username: String,
    val password: String,
    /** AoR 도메인이자 digest realm. */
    val realm: String,
    /** 앱이 신뢰하는 보안 WebSocket 주소. */
    val webSocketUrl: String,
    val iceServers: List<VoiceIceServer> = emptyList(),
) {
    init {
        val uri = try { URI(webSocketUrl) } catch (_: URISyntaxException) { null }
        require(uri != null && uri.scheme.equals("wss", ignoreCase = true) &&
            !uri.host.isNullOrBlank() && uri.rawUserInfo == null && uri.rawFragment == null &&
            uri.rawQuery == null && (uri.port == -1 || uri.port in 1..65535)) {
            "Expected a secure SIP WebSocket URL"
        }
    }

    val addressOfRecord: String get() = "$username@$realm"

    // 비밀번호가 로그에 남지 않게 한다.
    override fun toString(): String = "VoiceCredential(redacted)"
}

/** ICE 서버(STUN·TURN). 발급 응답 값을 그대로 쓴다. */
data class VoiceIceServer(
    val urls: List<String>,
    val username: String? = null,
    val credential: String? = null,
) {
    override fun toString(): String = "VoiceIceServer(redacted)"
}

/** RFC 8599 푸시 바인딩. REGISTER Contact 에 `pn-provider` · `pn-param` · `pn-prid` 로 싣는다. */
data class VoicePushBinding(
    val provider: Provider,
    /** APNs: `<Team ID>.<bundle-id>.voip`, FCM: Firebase 프로젝트 ID. 발급 응답의 값을 그대로 쓴다. */
    val param: String,
    /** 기기 토큰. Android 는 FCM 등록 토큰. */
    val token: String,
) {
    enum class Provider(val rawValue: String) { APNS("apns"), FCM("fcm") }

    override fun toString(): String = "VoicePushBinding(provider=$provider)"

    companion object {
        /** 토큰 바이트를 16진수로(APNs 토큰처럼 바이트로 받는 경우). */
        @JvmStatic
        fun hexToken(data: ByteArray): String = data.joinToString("") { String.format(Locale.ROOT, "%02x", it) }
    }
}

/** 등록 상태. */
sealed interface VoiceRegistrationState {
    data object Unregistered : VoiceRegistrationState
    data object Registering : VoiceRegistrationState

    /** [pushSupported]: 엣지가 `Feature-Caps: +sip.pns` 로 푸시 바인딩을 받았다(RFC 8599 §5.3). [expires] 는 초. */
    data class Registered(val expires: Long, val pushSupported: Boolean) : VoiceRegistrationState
    data class Failed(val error: VoiceError) : VoiceRegistrationState
}

/** 통화가 끝난 이유. */
sealed interface VoiceCallEndReason {
    /** 이쪽에서 끊음. */
    data object LocalHangup : VoiceCallEndReason

    /** 상대가 끊음. */
    data object RemoteHangup : VoiceCallEndReason

    /** 다른 기기가 먼저 받음(CANCEL Reason `SIP;cause=200`, RFC 3326). */
    data object AnsweredElsewhere : VoiceCallEndReason

    /** 받기 전에 발신자가 끊음. */
    data object CallerCancelled : VoiceCallEndReason

    /** 이 기기에서 거절. */
    data object Declined : VoiceCallEndReason

    /** 푸시는 왔는데 기한 안에 INVITE 가 오지 않음. */
    data object Expired : VoiceCallEndReason

    /** 발신이 상대에게 닿지 않음(4xx~6xx). */
    data class Rejected(val code: Int, val reason: String) : VoiceCallEndReason
    data class Failed(val error: VoiceError) : VoiceCallEndReason
}

/** SDK 오류. */
sealed class VoiceError(message: String) : Exception(message) {
    data object NotRegistered : VoiceError("not registered")

    data object AuthenticationFailed : VoiceError("authentication failed")

    data object Timeout : VoiceError("timeout")

    data class Transport(val detail: String) : VoiceError("transport: $detail")
    data class InvalidState(val detail: String) : VoiceError("invalid state: $detail")
    data class Media(val detail: String) : VoiceError("media: $detail")
    data class Rejected(val code: Int, val reason: String) : VoiceError("rejected: $code $reason")
}

/** 착신 푸시(서버 `push-payload` 와 짝). FCM data 는 문자열만이라 APNs 도 같은 사전이다. */
data class VoicePushPayload(
    /** 통화 UUID = 그 모바일 레그 INVITE 의 Call-ID. Core-Telecom 통화 ID 로도 쓴다. */
    val callUuid: UUID,
    /** 걸려 온 회선(E.164). */
    val line: String,
    /** 발신 번호(E.164). 표시제한이면 null. */
    val from: String?,
    /** 이 시각이 지나면 착신으로 다루지 않는다. */
    val expiresAt: Instant,
) {
    val isExpired: Boolean get() = !expiresAt.isAfter(Instant.now())

    override fun toString(): String = "VoicePushPayload(redacted)"

    companion object {
        const val TYPE: String = "incoming_call"

        /** FCM `RemoteMessage.data`. 착신 푸시가 아니면 null. */
        @JvmStatic
        fun from(data: Map<String, Any?>): VoicePushPayload? {
            if (data["type"] as? String != TYPE) return null
            val raw = data["callUuid"] as? String ?: return null
            val uuid = parseUuid(raw) ?: return null
            val line = data["line"] as? String ?: return null
            val expires = (data["expiresAt"] as? String)?.toDoubleOrNull() ?: (data["expiresAt"] as? Number)?.toDouble() ?: return null
            // Unix 밀리초를 대기 타이머의 나노초로 바꿀 수 있어야 한다.
            if (expires !in 0.0..(Long.MAX_VALUE / 1_000_000).toDouble()) return null
            // FCM 은 from 을 예약한다. 표시제한으로 callerNumber 가 비어 있어도 예전 번호를 쓰지 않는다.
            val caller = data.getOrDefault("callerNumber", data["from"]) as? String
            return VoicePushPayload(uuid, line, caller?.ifBlank { null }, Instant.ofEpochMilli(expires.toLong()))
        }

        internal fun parseUuid(raw: String): UUID? {
            // UUID.fromString 은 자릿수가 모자란 값도 받는다 — 표준 모양(8-4-4-4-12)만 받는다.
            if (!UUID_PATTERN.matches(raw)) return null
            return runCatching { UUID.fromString(raw) }.getOrNull()
        }

        private val UUID_PATTERN = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
    }
}
