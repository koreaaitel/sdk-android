package com.koreaaitel.voicesample

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.net.Uri
import android.os.SystemClock
import androidx.compose.runtime.*
import androidx.core.app.NotificationManagerCompat
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.koreaaitel.voice.*
import kotlinx.coroutines.*
import java.time.Instant
import java.util.UUID

class PushService : FirebaseMessagingService() {
    private val app get() = application as SampleApp
    override fun onMessageReceived(message: RemoteMessage) {
        // Hold the FCM worker until the incoming notification has actually been posted.
        runBlocking(Dispatchers.Main.immediate) { app.pushFromService(message.data) }
    }
    @Deprecated("Legacy FCM token updates")
    override fun onNewToken(token: String) {
        onRegistered(token)
    }
    override fun onRegistered(token: String) {
        runBlocking(Dispatchers.Main.immediate) { app.tokenChanged(token) }
    }
}

class SampleApp : Application(), VoiceClientDelegate {
    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val storage by lazy { Storage(this) }
    private val engine by lazy { WebRTCMediaEngine(this) }
    private val phone by lazy { Phone(this) }
    private var client: VoiceClient? = null
    private var device by mutableStateOf<VoiceDeviceRegistration?>(null)
    private var token: String? = null
    private var invite: CallInvite? = null
    private var call: Call? = null
    private var revision = 0
    private val gate = PushGate()
    val installation get() = storage.installation
    val imported get() = device != null
    var enabled by mutableStateOf(false)
        private set
    var status by mutableStateOf("기기 자격 없음")
        private set
    var session by mutableStateOf<Session?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    var speaker by mutableStateOf(false)
    val history = mutableStateListOf<String>()
    private val started = SystemClock.elapsedRealtime()

    internal fun evidence(message: String) {
        val mode = if (session?.simulated == true) "모의" else "앱"
        val entry = "${Instant.now()}  +${SystemClock.elapsedRealtime() - started}ms\n$mode · $message"
        history.add(0, entry)
        if (history.size > 40) history.removeAt(history.lastIndex)
    }

    override fun onCreate() {
        super.onCreate()
        evidence("프로세스 시작")
        runCatching {
            device = storage.read("device")?.let { VoiceDeviceRegistration.fromJson(it) }
            if (imported) status = "기기 자격 저장됨"
            if (BuildConfig.FCM_CONFIGURED && imported && storage.enabled) {
                val firebase = checkNotNull(FirebaseApp.initializeApp(this))
                val restored = checkNotNull(storage.read("token"))
                checkNotNull(device).checkedBinding(restored, firebase.options.projectId)
                token = restored
                enabled = true
                status = "푸시 설정 복원됨"
                evidence(status)
            }
        }.onFailure { status = "복원 실패 · 기기 자격을 다시 가져오세요" }
    }

    fun load(uri: Uri) {
        if (busy || enabled || session != null) return
        busy = true
        scope.launch {
            try {
                val json = withContext(Dispatchers.IO) {
                    require(uri.scheme == "content")
                    checkNotNull(contentResolver.openInputStream(uri)).use(::readDevice)
                }
                val validated = VoiceDeviceRegistration.fromJson(json)
                storage.import(json)
                device = validated
                status = "기기 자격 저장됨"
            } catch (_: Exception) {
                status = "가져오기 실패 · JSON을 확인하세요"
            } finally {
                busy = false
                evidence(status)
            }
        }
    }

    fun forget() {
        if (busy || session != null) return
        revision++
        busy = true
        enabled = false
        val old = client
        client = null
        old?.delegate = null
        device = null
        token = null
        scope.launch {
            runCatching { storage.clear() }.onFailure { evidence("저장소 삭제 실패") }
            runCatching { withTimeout(5000) { old?.unregister() } }.onFailure { evidence("등록 해제 미확인") }
            busy = false
            status = "서버에서도 설치를 철회하세요"
            evidence(status)
        }
    }

    private fun permitted() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED &&
        NotificationManagerCompat.from(this).areNotificationsEnabled()

    fun register() {
        if (busy || !imported || session != null || !BuildConfig.FCM_CONFIGURED) return
        if (!permitted()) {
            status = "마이크 및 알림 권한 필요"
            return
        }
        busy = true
        status = "FCM 토큰 확인 중"
        val gen = revision
        runCatching {
            checkNotNull(FirebaseApp.initializeApp(this))
            // The preview uses registration tokens. Firebase's installation-ID mode is opt-in.
            @Suppress("DEPRECATION")
            FirebaseMessaging.getInstance().token.addOnCompleteListener { result ->
                if (gen != revision) return@addOnCompleteListener
                busy = false
                if (result.isSuccessful) bind(result.result) else registrationFailed()
            }
        }.onFailure { registrationFailed() }
    }

    private fun registrationFailed() {
        busy = false
        status = "등록 실패 · 설정 확인 후 재시도"
        evidence(status)
    }

    private fun line(d: VoiceDeviceRegistration) = client ?: VoiceClient(d.credential, installation, engine).also {
        it.delegate = this
        client = it
    }

    internal fun tokenChanged(fcm: String) {
        if (enabled && token != fcm) bind(fcm)
    }

    private fun bind(fcm: String) {
        val d = device ?: return
        scope.launch {
            runCatching {
                val binding = d.checkedBinding(fcm, FirebaseApp.getInstance().options.projectId)
                storage.bind(fcm)
                enabled = true
                token = fcm
                val current = line(d)
                current.setPushBinding(binding)
                current.register(binding)
            }.onFailure { if (device === d) registrationFailed() }
        }
    }

    internal suspend fun pushFromService(data: Map<String, String>) {
        if (session != null) return
        push(data)
        if (session != null) phone.awaitNotification()
    }

    internal fun push(data: Map<String, String>) {
        val d = device ?: return
        val fcm = token ?: return
        if (!enabled || !permitted()) return
        if (!gate.accept(d, data, session != null)) {
            evidence("다른 회선 · 만료 · 중복 또는 통화 중으로 푸시 제외")
            return
        }
        evidence("FCM 착신 수신")
        runCatching {
            val voice = line(d)
            voice.setPushBinding(d.pushBinding(fcm))
            voice.handleIncomingPush(data)?.let { didReceive(voice, it) }
        }.onFailure { evidence("푸시 처리 실패") }
    }

    override fun registrationStateDidChange(client: VoiceClient, state: VoiceRegistrationState) {
        if (this.client !== client) return
        status = when (state) {
            VoiceRegistrationState.Unregistered -> "연결 해제"
            VoiceRegistrationState.Registering -> "회선 등록 중"
            is VoiceRegistrationState.Failed -> "등록 실패 · ${state.error.javaClass.simpleName}"
            is VoiceRegistrationState.Registered ->
                if (state.pushSupported) "푸시 승인 · 수신 가능" else "푸시 미승인 · 수신 불가"
        }
        evidence(status)
    }

    override fun didReceive(client: VoiceClient, invite: CallInvite) {
        if (this.client !== client || invite.endReason != null || session?.id == invite.uuid) return
        if (session != null || !permitted()) {
            scope.launch { runCatching { invite.reject() } }
            return
        }
        this.invite = invite
        session = Session(invite.uuid, false)
        evidence("SDK 착신 초대")
        phone.start(invite.uuid)
    }

    fun simulate() {
        if (enabled || busy || session != null) return
        val payload = simulatedPayload()
        session = Session(payload.callUuid, true)
        evidence("로컬 페이로드 해석 · 30초 후 만료")
        scope.launch {
            delay(30_000)
            if (session?.expires(payload.callUuid) == true) end(payload.callUuid, "초대 만료")
        }
    }

    fun answer(id: UUID, bySystem: Boolean = false) {
        val s = session?.takeIf { it.id == id && it.phase == Phase.RING } ?: return
        session = s.answer()
        evidence("수락 요청")
        if (s.simulated) {
            session = s.answer().connect()
            evidence("화면 연결됨 · 음성 없음")
            return
        }
        val pending = invite ?: return
        val voice = client ?: return
        scope.launch {
            try {
                voice.prepareAudioSession()
                phone.answer(id, bySystem)
                if (session?.id != id) return@launch
                val established = pending.accept()
                if (session?.id != id) {
                    established.hangup()
                    return@launch
                }
                call = established
                callDidChange(voice, established)
            } catch (_: Exception) {
                end(id, "수락 실패")
            }
        }
    }

    fun audio(active: Boolean) {
        if (active) client?.audioSessionDidActivate() else client?.audioSessionDidDeactivate()
        evidence(if (active) "통화 오디오 활성화" else "통화 오디오 해제")
    }

    fun route() = phone.route(!speaker)
    fun end(id: UUID, why: String? = null, remote: Boolean = false) {
        val s = session?.takeIf { it.id == id } ?: return
        val current = call
        val pending = invite
        evidence(why ?: if (s.phase == Phase.RING) "거절" else "종료")
        session = null
        call = null
        invite = null
        if (s.simulated) return
        phone.stop(id, remote)
        if (!remote) scope.launch {
            runCatching { if (current != null) current.hangup() else pending?.reject() }
                .onFailure { evidence("종료 요청 실패") }
        }
    }

    override fun inviteDidEnd(client: VoiceClient, invite: CallInvite, reason: VoiceCallEndReason) {
        if (this.invite === invite) end(invite.uuid, outcome(reason), true)
    }

    override fun callDidChange(client: VoiceClient, call: Call) {
        val s = session ?: return
        if (client !== this.client || call.uuid != s.id || s.simulated) return
        this.call = call
        when (val state = call.state) {
            Call.State.Connected -> if (s.phase == Phase.ANSWERING) {
                session = s.connect()
                evidence("SDK 연결 확인")
            }
            is Call.State.Ended -> end(s.id, outcome(state.reason), true)
            else -> Unit
        }
    }
}
