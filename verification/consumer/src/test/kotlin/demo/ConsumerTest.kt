package demo

import com.koreaaitel.voice.KoreaAITelVoice
import com.koreaaitel.voice.VoiceDeviceRegistration
import org.junit.Assert.assertEquals
import org.junit.Test

class ConsumerTest {
    @Test fun mavenArtifactDecodesRegistrationAndBringsRuntimeDependencies() {
        val result = VoiceDeviceRegistration.fromJson(
            """{"number":"+827000000000",
                "sip":{"username":"sample","password":"fixture","realm":"example.invalid",
                       "aor":"sample@example.invalid","wsUrl":"wss://sip.example.invalid:5063"},
                "push":{"provider":"fcm","param":"example-project"}}""",
            expectedWebSocketUrl = "wss://sip.example.invalid:5063",
        )
        assertEquals("0.1.0", KoreaAITelVoice.VERSION)
        assertEquals("sample@example.invalid", result.credential.addressOfRecord)
        for (name in listOf("okhttp3.OkHttpClient", "kotlinx.coroutines.Job", "org.webrtc.AudioTrack")) {
            Class.forName(name, false, javaClass.classLoader)
        }
    }
}
