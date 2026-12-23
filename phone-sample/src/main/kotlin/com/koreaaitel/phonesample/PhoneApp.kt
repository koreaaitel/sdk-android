package com.koreaaitel.phonesample

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import com.koreaaitel.verify.CallerNumberRegistration
import com.koreaaitel.verify.KoreaAITelVerify
import com.koreaaitel.verify.Reason
import com.koreaaitel.verify.VerifyException
import com.koreaaitel.voice.VoiceCallEndReason
import com.koreaaitel.voice.VoiceCallPhase
import com.koreaaitel.voice.VoiceCalls
import com.koreaaitel.voice.VoiceCredential
import com.koreaaitel.voice.VoiceIceServer
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

class PhoneApp : Application() {
    val phone by lazy { Phone(this) }
}

/** 번호 등록, 통화 허가, 발신. 화면은 MainActivity 와 RegisterNumber 에 있다. */
class Phone(private val app: Application) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val saved = app.getSharedPreferences("phone", Application.MODE_PRIVATE)

    // 실제 앱은 로그인한 회원의 ID 와 토큰을 쓴다.
    val verify = KoreaAITelVerify(app, BuildConfig.BACKEND_URL, "phone-sample") { BuildConfig.LOGIN_TOKEN }
    val calls = VoiceCalls(app, ::notification)

    val bindingId = MutableStateFlow(saved.getString("deviceBindingId", null))
    val maskedCaller = MutableStateFlow(saved.getString("maskedCaller", null))
    val destination = MutableStateFlow("")
    val preparing = MutableStateFlow(false)
    val message = MutableStateFlow<String?>(null)

    private val installationId: UUID =
        saved.getString("installationId", null)?.let(UUID::fromString)
            ?: UUID.randomUUID().also { saved.edit().putString("installationId", it.toString()).apply() }

    init {
        scope.launch {
            calls.phase.collect { phase ->
                val reason = (phase as? VoiceCallPhase.Idle)?.reason
                if (reason is VoiceCallEndReason.Rejected || reason is VoiceCallEndReason.Failed)
                    message.value = "전화가 연결되지 않았습니다."
            }
        }
    }

    fun registered(registration: CallerNumberRegistration) {
        save(registration.deviceBindingId, null)
        // 고객사 서버가 결과를 직접 조회하고 회원과 연결한다.
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    val request = Request.Builder().url(BuildConfig.BACKEND_URL + "/me/caller-number/confirm")
                        .header("Authorization", "Bearer " + BuildConfig.LOGIN_TOKEN).post("".toRequestBody()).build()
                    OkHttpClient().newCall(request).execute().use { it.isSuccessful }
                }.getOrDefault(false)
            }
            if (!ok) message.value = "등록 결과를 서버에 저장하지 못했습니다."
        }
    }

    fun forgetRegistration() {
        val binding = bindingId.value ?: return
        scope.launch {
            try {
                verify.unbindDevice(binding)
                save(null, null)
            } catch (e: VerifyException) {
                message.value = e.message
            }
        }
    }

    /** 마이크 권한을 받은 뒤 부른다. */
    fun dial() {
        val binding = bindingId.value ?: return
        val number = destination.value
        if (preparing.value || number.isEmpty()) return
        preparing.value = true
        scope.launch {
            try {
                val access = verify.authorizeCall(number, binding)
                save(binding, access.maskedCaller)
                val started = calls.startCall(
                    to = access.destination, line = access.line, callId = access.callId, expiresAt = access.expiresAt,
                    credential = VoiceCredential(
                        access.username, access.password, access.realm, access.webSocketUrl,
                        access.iceServers.map { VoiceIceServer(it.urls, it.username, it.credential) }),
                    instanceId = installationId)
                if (!started) message.value = "전화를 걸지 못했습니다. 다시 시도해 주세요."
            } catch (e: VerifyException) {
                if (e.reason == Reason.REGISTRATION_INVALID) save(null, null)
                message.value = e.message
            } finally {
                preparing.value = false
            }
        }
    }

    private fun save(binding: String?, caller: String?) {
        bindingId.value = binding
        maskedCaller.value = caller
        saved.edit().putString("deviceBindingId", binding).putString("maskedCaller", caller).apply()
    }

    private fun notification(number: String, hangUp: PendingIntent): Notification {
        app.getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("calls", "통화 중", NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(app, 0, Intent(app, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(app, "calls")
            .setSmallIcon(R.drawable.ic_phone).setOngoing(true).setSilent(true).setContentIntent(open)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setStyle(NotificationCompat.CallStyle.forOngoingCall(Person.Builder().setName(formatted(number)).build(), hangUp))
            .build()
    }
}

/** 01012345678 → 010-1234-5678 */
fun formatted(number: String): String {
    val head = if (number.startsWith("02")) 2 else 3
    if (!number.startsWith("0") || number.length <= head) return number
    val rest = number.drop(head)
    if (rest.length <= 4) return number.take(head) + "-" + rest
    val middle = if (rest.length > 7) 4 else 3
    return listOf(number.take(head), rest.take(middle), rest.drop(middle)).joinToString("-")
}
