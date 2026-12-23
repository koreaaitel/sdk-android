package com.koreaaitel.voice

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.telecom.DisconnectCause
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.telecom.CallAttributesCompat
import androidx.core.telecom.CallControlScope
import androidx.core.telecom.CallEndpointCompat
import androidx.core.telecom.CallsManager
import kotlinx.coroutines.launch

/** Core-Telecom 자체 관리 통화 하나와 통화 중 서비스. */
internal class TelecomCalls(
    private val context: Context,
    private val notification: (String, PendingIntent) -> Notification,
) : SystemCalls {
    private val manager by lazy {
        CallsManager(context).also { it.registerAppWithTelecom(CallsManager.CAPABILITY_BASELINE) }
    }

    override suspend fun place(
        number: String, events: SystemCalls.Events, started: suspend (SystemCalls.Controls) -> Unit,
    ) {
        val service = Intent(context, VoiceCallService::class.java)
        val hangUp = PendingIntent.getService(context, 0, Intent(service).setAction(VoiceCallService.HANG_UP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val running = VoiceCallService.Running(notification(number, hangUp), events::hangUp)
        VoiceCallService.running = running
        try {
            ContextCompat.startForegroundService(context, service)
            manager.addCall(
                CallAttributesCompat(
                    displayName = number,
                    address = Uri.fromParts("tel", number, null),
                    direction = CallAttributesCompat.DIRECTION_OUTGOING,
                    callType = CallAttributesCompat.CALL_TYPE_AUDIO_CALL,
                    callCapabilities = 0,
                ),
                onAnswer = {},
                onDisconnect = { events.hangUp() },
                onSetActive = { events.audio(true) },
                onSetInactive = { events.audio(false) },
            ) {
                val controls = Controls(this)
                // 끝나지 않는 구독이 남아 있으면 addCall 이 돌아오지 않는다. 통화와 함께 끝낸다.
                val watching = listOf(
                    launch { availableEndpoints.collect { controls.endpoints = it } },
                    launch { currentCallEndpoint.collect { events.speaker(it.type == CallEndpointCompat.TYPE_SPEAKER) } },
                )
                launch {
                    try {
                        started(controls)
                    } finally {
                        watching.forEach { it.cancel() }
                        VoiceCallService.finish(running)
                    }
                }
            }
        } finally {
            VoiceCallService.finish(running)
        }
    }

    private class Controls(private val scope: CallControlScope) : SystemCalls.Controls {
        var endpoints = emptyList<CallEndpointCompat>()

        override suspend fun setActive() { scope.setActive() }

        override suspend fun setSpeaker(on: Boolean) {
            fun find(type: Int) = endpoints.firstOrNull { it.type == type }
            // 스피커를 끄면 연결된 이어폰을 먼저 쓴다.
            val target = if (on) find(CallEndpointCompat.TYPE_SPEAKER) else
                find(CallEndpointCompat.TYPE_BLUETOOTH) ?: find(CallEndpointCompat.TYPE_WIRED_HEADSET)
                    ?: find(CallEndpointCompat.TYPE_EARPIECE)
            target?.let { scope.requestEndpointChange(it) }
        }

        override suspend fun disconnect(reason: VoiceCallEndReason) {
            val cause = when (reason) {
                VoiceCallEndReason.LocalHangup -> DisconnectCause.LOCAL
                VoiceCallEndReason.RemoteHangup -> DisconnectCause.REMOTE
                // 자체 관리 통화는 LOCAL, REMOTE, MISSED, REJECTED 만 받는다.
                else -> DisconnectCause.REMOTE
            }
            scope.disconnect(DisconnectCause(cause))
        }
    }
}

/** 통화하는 동안 앱이 화면에서 사라져도 마이크를 유지한다. 앱이 직접 부르지 않는다. */
class VoiceCallService : Service() {
    internal class Running(val notification: Notification, val hangUp: () -> Unit)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val current = running
        val shown = (current ?: finished)?.notification
        if (intent?.action == HANG_UP) {
            current?.hangUp()
            if (!foreground) stopSelf()
            return START_NOT_STICKY
        }
        if (shown != null) {
            val microphone = if (Build.VERSION.SDK_INT >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
            val types = ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL or microphone
            runCatching { ServiceCompat.startForeground(this, NOTIFICATION_ID, shown, types) }
                .onSuccess { foreground = true }
                .onFailure { current?.hangUp() }
        }
        // 서비스가 뜨기 전에 통화가 끝났다. startForeground 를 부른 뒤에 멈춰야 시스템이 앱을 끝내지 않는다.
        if (running == null) close()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    private var foreground = false

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    private fun close() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        foreground = false
        stopSelf()
    }

    internal companion object {
        const val HANG_UP = "com.koreaaitel.voice.HANG_UP"
        const val NOTIFICATION_ID = 0x4b41

        // 모두 메인 스레드에서만 쓴다.
        var running: Running? = null
        private var finished: Running? = null
        private var instance: VoiceCallService? = null

        fun finish(call: Running) {
            if (running !== call) return
            running = null
            finished = call
            instance?.takeIf { it.foreground }?.close()
        }
    }
}
