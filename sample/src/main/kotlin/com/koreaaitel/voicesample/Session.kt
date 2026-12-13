package com.koreaaitel.voicesample

import com.koreaaitel.voice.VoicePushPayload
import com.koreaaitel.voice.VoiceDeviceRegistration
import com.koreaaitel.voice.VoicePushBinding
import com.koreaaitel.voice.VoiceCallEndReason
import java.time.Instant
import java.util.UUID

private val accountRealm = Regex(
    """^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.sip\.koreaaitel\.com$""",
    RegexOption.IGNORE_CASE,
)

/** Public-service policy for both file import and cold-start restoration. */
internal fun parseDevice(json: String): VoiceDeviceRegistration {
    val device = VoiceDeviceRegistration.fromJson(json)
    require(accountRealm.matches(device.credential.realm)) { "Unexpected account realm" }
    return device
}

internal fun VoiceDeviceRegistration.checkedBinding(token: String, projectId: String?): VoicePushBinding {
    val binding = pushBinding(token)
    require(binding.param == projectId) { "Firebase project mismatch" }
    return binding
}

/** Retain UUIDs until push expiry even if the first call already ended. Main thread only. */
internal class PushGate {
    private val seen = mutableMapOf<UUID, Instant>()

    fun accept(device: VoiceDeviceRegistration, data: Map<String, String>, occupied: Boolean): Boolean {
        val p = VoicePushPayload.from(data) ?: return false
        if (occupied || !device.matchesLine(p.line) || p.isExpired) return false
        val now = Instant.now()
        seen.values.removeAll { !it.isAfter(now) }
        if (p.callUuid in seen) return false
        seen[p.callUuid] = p.expiresAt
        return true
    }
}

enum class Phase(val label: String) {
    IDLE("수신 대기"), RING("전화가 왔어요"), ANSWERING("연결 중"), ACTIVE("통화 중")
}

data class Session(val id: UUID, val simulated: Boolean, val phase: Phase = Phase.RING) {
    fun answer() = if (phase == Phase.RING) copy(phase = Phase.ANSWERING) else this
    fun connect() = if (phase == Phase.ANSWERING) copy(phase = Phase.ACTIVE) else this
    fun expires(id: UUID) = simulated && this.id == id && phase == Phase.RING
}

internal fun simulatedPayload(): VoicePushPayload = checkNotNull(VoicePushPayload.from(mapOf(
    "type" to "incoming_call", "callUuid" to UUID.randomUUID().toString(),
    "line" to "+827000000000", "callerNumber" to "",
    "expiresAt" to Instant.now().plusSeconds(30).toEpochMilli().toString(),
)))

internal fun outcome(reason: VoiceCallEndReason) = when (reason) {
    VoiceCallEndReason.LocalHangup -> "직접 종료"
    VoiceCallEndReason.RemoteHangup -> "상대방 종료"
    VoiceCallEndReason.AnsweredElsewhere -> "다른 기기 수락"
    VoiceCallEndReason.CallerCancelled -> "응답 전 종료"
    VoiceCallEndReason.Declined -> "수신 거절"
    VoiceCallEndReason.Expired -> "초대 만료"
    is VoiceCallEndReason.Rejected -> "요청 거절 (${reason.code})"
    is VoiceCallEndReason.Failed -> "통화 오류"
}
