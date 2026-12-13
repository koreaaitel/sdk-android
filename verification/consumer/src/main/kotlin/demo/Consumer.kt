package demo

import android.content.Context
import com.koreaaitel.voice.VoiceClient
import com.koreaaitel.voice.VoiceDeviceRegistration
import com.koreaaitel.voice.WebRTCMediaEngine
import java.util.UUID

class Consumer(private val context: Context) {
    fun create(json: String, id: UUID): VoiceClient {
        val device = VoiceDeviceRegistration.fromJson(json)
        return VoiceClient(device.credential, id, WebRTCMediaEngine(context.applicationContext))
    }
}
