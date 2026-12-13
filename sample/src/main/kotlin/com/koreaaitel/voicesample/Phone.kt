package com.koreaaitel.voicesample

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.telecom.DisconnectCause
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.app.ServiceCompat
import androidx.core.telecom.*
import java.util.UUID
import kotlinx.coroutines.*

private const val CHANNEL = "calls"
private const val NOTICE = 42
private val Intent.session get() = runCatching { UUID.fromString(getStringExtra("session")) }.getOrNull()

private fun Context.notification(id: UUID, ringing: Boolean): Notification {
    val manager = getSystemService(NotificationManager::class.java)
    manager.createNotificationChannel(NotificationChannel(CHANNEL, "수신 전화", NotificationManager.IMPORTANCE_HIGH))
    val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), flags)
    val answer = PendingIntent.getActivity(this, id.hashCode(),
        Intent(this, AnswerActivity::class.java).putExtra("session", id.toString()), flags)
    val end = PendingIntent.getBroadcast(this, id.hashCode(),
        Intent(this, EndReceiver::class.java).putExtra("session", id.toString()), flags)
    val person = Person.Builder().setName("Voice 샘플").setImportant(true).build()
    return NotificationCompat.Builder(this, CHANNEL)
        .setSmallIcon(R.drawable.ic_voice)
        .setOngoing(true).setContentIntent(open)
        .apply { if (ringing) setFullScreenIntent(open, true) }
        .setCategory(NotificationCompat.CATEGORY_CALL)
        .setStyle(if (ringing) NotificationCompat.CallStyle.forIncomingCall(person, end, answer)
            else NotificationCompat.CallStyle.forOngoingCall(person, end)).build()
}

class AnswerActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        intent.session?.let { (application as SampleApp).answer(it) }
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
        finish()
    }
}

class EndReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        intent.session?.let { (context.applicationContext as SampleApp).end(it) }
    }
}

class VoiceService : Service() {
    override fun onBind(intent: Intent?) = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = application as SampleApp
        val id = intent?.session
        if (id == null || app.session?.id != id) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val phone = ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
        val mic = if (Build.VERSION.SDK_INT >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
        val ongoing = notification(id, false)
        runCatching { ServiceCompat.startForeground(this, NOTICE, ongoing, phone or mic) }.onFailure {
            runCatching { ServiceCompat.startForeground(this, NOTICE, ongoing, phone) }.onFailure {
                app.end(id, "통화 서비스 시작 실패")
                stopSelf(startId)
            }
        }
        return START_NOT_STICKY
    }
}

internal class Phone(private val app: SampleApp) {
    private val manager by lazy {
        CallsManager(app).also { it.registerAppWithTelecom(CallsManager.CAPABILITY_BASELINE) }
    }
    private val alerts = app.getSystemService(NotificationManager::class.java)
    private var ready = CompletableDeferred<CallControlScope>()
    private var endpoints = emptyList<CallEndpointCompat>()
    private var control: CallControlScope? = null

    suspend fun awaitNotification() {
        // The push worker only waits for Telecom and notification setup, never for the user.
        val pending = ready
        withTimeoutOrNull(3500) {
            try {
                pending.await()
            } catch (_: CancellationException) {
                // A CANCEL or failed registration can end the call during setup.
            }
        }
    }

    fun start(id: UUID) {
        ready = CompletableDeferred()
        app.scope.launch {
            try {
                val attributes = CallAttributesCompat(
                    displayName = "Voice 샘플",
                    address = Uri.fromParts("tel", "anonymous", null),
                    direction = CallAttributesCompat.DIRECTION_INCOMING,
                    callType = CallAttributesCompat.CALL_TYPE_AUDIO_CALL,
                    callCapabilities = 0,
                )
                manager.addCall(attributes,
                    onAnswer = { app.scope.launch { app.answer(id, true) } },
                    onDisconnect = { app.scope.launch { app.end(id) } },
                    onSetActive = { app.scope.launch { if (app.session?.id == id) app.audio(true) } },
                    onSetInactive = { app.scope.launch { if (app.session?.id == id) app.audio(false) } },
                ) {
                    if (app.session?.id != id) {
                        launch { disconnect(DisconnectCause(DisconnectCause.CANCELED)) }
                    } else {
                        control = this
                        alerts.notify(NOTICE, app.notification(id, true))
                        app.evidence("시스템 착신 표시")
                        ready.complete(this)
                        launch { availableEndpoints.collect { if (app.session?.id == id) endpoints = it } }
                        launch { currentCallEndpoint.collect {
                            if (app.session?.id == id) app.speaker = it.type == CallEndpointCompat.TYPE_SPEAKER
                        } }
                    }
                }
            } catch (failure: Exception) {
                app.end(id, "시스템 통화 오류 · ${failure.javaClass.simpleName}")
            } finally {
                if (app.session?.id == id) app.end(id, "시스템 통화 종료")
            }
        }
    }

    suspend fun answer(id: UUID, bySystem: Boolean) {
        val scope = withTimeout(5000) { ready.await() }
        check(app.session?.id == id)
        app.startForegroundService(Intent(app, VoiceService::class.java).putExtra("session", id.toString()))
        if (!bySystem) check(scope.answer(CallAttributesCompat.CALL_TYPE_AUDIO_CALL) is CallControlResult.Success)
        if (app.session?.id == id) app.audio(true)
    }

    fun route(speaker: Boolean) {
        val target = endpoints.firstOrNull {
            it.type == if (speaker) CallEndpointCompat.TYPE_SPEAKER else CallEndpointCompat.TYPE_EARPIECE
        } ?: return app.evidence("사용할 수 없는 오디오 경로")
        app.scope.launch {
            val ok = runCatching { control?.requestEndpointChange(target) }.getOrNull() is CallControlResult.Success
            app.evidence(if (ok) "오디오 경로 변경" else "경로 변경 실패")
        }
    }

    fun stop(id: UUID, remote: Boolean) {
        alerts.cancel(NOTICE)
        app.stopService(Intent(app, VoiceService::class.java))
        app.audio(false)
        val previous = control
        control = null
        endpoints = emptyList()
        app.speaker = false
        ready.cancel()
        val reason = if (remote) DisconnectCause.REMOTE else DisconnectCause.LOCAL
        app.scope.launch { runCatching { previous?.disconnect(DisconnectCause(reason)) } }
    }
}
