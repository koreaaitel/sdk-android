package com.koreaaitel.voice

import android.Manifest
import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** 진짜 Core-Telecom 과 통화 중 서비스 위에서 돈다. 통화 서버에는 닿지 않는다. */
@RunWith(AndroidJUnit4::class)
class VoiceCallsDeviceTest {
    @get:Rule val microphone: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.RECORD_AUDIO)
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun calls() = VoiceCalls(context) { number, hangUp ->
        context.getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("t", "t", NotificationManager.IMPORTANCE_LOW))
        Notification.Builder(context, "t").setSmallIcon(android.R.drawable.sym_call_outgoing).setContentTitle(number)
            .addAction(Notification.Action.Builder(null, "종료", hangUp).build()).build()
    }
    private fun VoiceCalls.start() = startCall("01000000000", "07000000001", UUID.randomUUID(), Instant.now().plusSeconds(30),
        VoiceCredential("cncall_x", "p", "a.invalid", "wss://10.255.255.1:5063"), UUID.randomUUID())

    @Suppress("DEPRECATION")
    private fun serviceInForeground() = context.getSystemService(ActivityManager::class.java)
        .getRunningServices(100).any { it.service.className == VoiceCallService::class.java.name && it.foreground }

    private suspend fun until(expected: Boolean) = withTimeout(8_000) {
        while (serviceInForeground() != expected) delay(50)
    }

    @Test fun keepsAServiceOnlyWhileCalling() = runBlocking {
        withContext(Dispatchers.Main) {
            val calls = calls()
            repeat(3) {
                assertTrue(calls.start())
                assertFalse(calls.start())
                until(true)
                delay(300)
                assertEquals(VoiceCallPhase.Connecting, calls.phase.value)
                calls.end()
                assertEquals(VoiceCallEndReason.LocalHangup, (calls.phase.first { it is VoiceCallPhase.Idle } as VoiceCallPhase.Idle).reason)
                until(false)
            }
        }
    }

    /** 서비스가 뜨기 전에 끊어도 시스템이 앱을 끝내지 않는다. */
    @Test fun survivesHangingUpImmediately() = runBlocking {
        withContext(Dispatchers.Main) {
            val calls = calls()
            repeat(5) {
                assertTrue(calls.start())
                if (it % 2 == 1) delay(it * 10L)
                calls.end()
                assertTrue(calls.phase.value is VoiceCallPhase.Idle)
            }
            delay(12_000)
            assertFalse(serviceInForeground())
        }
    }
}
