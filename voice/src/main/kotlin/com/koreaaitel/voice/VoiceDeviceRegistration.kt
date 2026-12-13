package com.koreaaitel.voice

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** 고객사 서버가 이 설치에 발급한 Android 착신 자격. 원본 응답은 앱의 암호화 저장소에 보관한다. */
class VoiceDeviceRegistration private constructor(
    val number: String,
    val credential: VoiceCredential,
    private val projectId: String,
) {
    /** FCM의 line은 국내 번호 또는 E.164로 올 수 있다. 다른 회선으로 재등록하지 않는다. */
    fun matchesLine(line: String): Boolean =
        line == number || (line.startsWith("070") && "+82" + line.drop(1) == number)

    /** 같은 Firebase 프로젝트에서 이 설치에 발급한 등록 토큰을 사용한다. */
    fun pushBinding(fcmToken: String): VoicePushBinding {
        require(FCM_TOKEN.matches(fcmToken)) { "Invalid FCM token" }
        return VoicePushBinding(VoicePushBinding.Provider.FCM, projectId, fcmToken)
    }

    @Serializable
    private class Device(val number: String, val sip: Sip, val push: Push)

    @Serializable
    private class Sip(val aor: String, val username: String, val password: String, val realm: String, val wsUrl: String)

    @Serializable
    private class Push(val provider: String, val param: String)

    companion object {
        const val DEFAULT_WEB_SOCKET_URL = "wss://sip.koreaaitel.com:5063"
        private val json = Json { ignoreUnknownKeys = true }
        private val E164 = Regex("""\+[1-9][0-9]{1,14}""")
        private val USERNAME = Regex("[A-Za-z0-9._-]+")
        private val REALM = Regex("[A-Za-z0-9.-]+")
        private val PROJECT_ID = Regex("[A-Za-z0-9-]+")
        // 토큰을 그대로 SIP Contact의 pn-prid 값에 넣는다.
        private val FCM_TOKEN = Regex("[A-Za-z0-9._~:+/=-]{20,4096}")

        /**
         * 기기 등록 PUT 응답을 읽는다. STUN/TURN 목록은 앱에서 별도로 받는다.
         * @param expectedWebSocketUrl 앱에서 미리 신뢰한 주소. 가져오는 JSON에서 이 값을 읽지 않는다.
         * @throws IllegalArgumentException 형식이 맞지 않거나 Android에서 쓸 수 없는 응답일 때.
         */
        @JvmStatic
        @JvmOverloads
        fun fromJson(
            response: String,
            iceServers: List<VoiceIceServer> = emptyList(),
            expectedWebSocketUrl: String = DEFAULT_WEB_SOCKET_URL,
        ): VoiceDeviceRegistration {
            val device = try {
                json.decodeFromString<Device>(response)
            } catch (_: IllegalArgumentException) {
                // JSON 오류 메시지에 응답 일부와 비밀번호가 들어갈 수 있다.
                throw IllegalArgumentException("Invalid device registration")
            }
            require(E164.matches(device.number)) { "Expected E.164 number" }
            val sip = device.sip
            val credential = VoiceCredential(sip.username, sip.password, sip.realm, sip.wsUrl, iceServers)
            require(
                sip.aor == credential.addressOfRecord && USERNAME.matches(sip.username) && REALM.matches(sip.realm) &&
                    sip.password.isNotBlank() && sip.wsUrl == expectedWebSocketUrl,
            ) { "Invalid device SIP credential" }
            require(device.push.provider == "fcm" && PROJECT_ID.matches(device.push.param)) { "Expected FCM binding" }
            return VoiceDeviceRegistration(device.number, credential, device.push.param)
        }
    }
}
