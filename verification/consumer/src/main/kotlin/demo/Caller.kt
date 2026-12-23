package demo

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import com.koreaaitel.verify.CallerApplicant
import com.koreaaitel.verify.CallerConsent
import com.koreaaitel.verify.CallerOperator
import com.koreaaitel.verify.KoreaAITelVerify
import com.koreaaitel.voice.VoiceCalls
import com.koreaaitel.voice.VoiceCredential
import com.koreaaitel.voice.VoiceIceServer
import java.util.UUID

/** 배포 ZIP 의 두 라이브러리만으로 번호 등록부터 발신까지 이어지는지 확인한다. */
class Caller(context: Context, notification: (String, PendingIntent) -> Notification) {
    private val verify = KoreaAITelVerify(context, "https://example.invalid", "member") { "login" }
    private val calls = VoiceCalls(context, notification)

    suspend fun register(phone: String, code: suspend () -> String): String {
        verify.beginCallerNumber(phone)
        verify.sendCallerCode(CallerApplicant.of("홍길동", "900101", "1", CallerOperator.SKT)!!, CallerConsent.VERSION)
        return verify.completeCallerNumber(code()).deviceBindingId
    }

    suspend fun call(number: String, deviceBindingId: String, installation: UUID): Boolean {
        val access = verify.authorizeCall(number, deviceBindingId)
        return calls.startCall(access.destination, access.line, access.callId, access.expiresAt,
            VoiceCredential(access.username, access.password, access.realm, access.webSocketUrl,
                access.iceServers.map { VoiceIceServer(it.urls, it.username, it.credential) }),
            installation)
    }
}
