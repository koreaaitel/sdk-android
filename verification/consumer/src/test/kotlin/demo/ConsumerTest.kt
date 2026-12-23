package demo

import com.koreaaitel.voice.KoreaAITelVoice
import com.koreaaitel.voice.VoiceDeviceRegistration
import org.junit.Assert.assertEquals
import org.junit.Test

class ConsumerTest {
    @Test fun mavenArtifactDecodesRegistrationAndBringsRuntimeDependencies() {
        val result = VoiceDeviceRegistration.fromJson(
            """{"number":"+827000000000",
                "sip":{"username":"sample","password":"fixture","realm":"account.sip.koreaaitel.com",
                       "aor":"sample@account.sip.koreaaitel.com","wsUrl":"wss://sip.koreaaitel.com:5063"},
                "push":{"provider":"fcm","param":"example-project"}}""",
        )
        assertEquals("0.2.0", KoreaAITelVoice.VERSION)
        assertEquals("sample@account.sip.koreaaitel.com", result.credential.addressOfRecord)
        assertEquals("wss://sip.koreaaitel.com:5063", result.credential.webSocketUrl)
        for (name in listOf("okhttp3.OkHttpClient", "kotlinx.coroutines.Job", "org.webrtc.AudioTrack")) {
            Class.forName(name, false, javaClass.classLoader)
        }
    }
}
