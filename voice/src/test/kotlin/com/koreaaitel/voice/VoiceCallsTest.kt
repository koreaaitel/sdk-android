package com.koreaaitel.voice

import com.koreaaitel.voice.ua.UAConfig
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceCallsTest {
    private val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val media = FakeMediaEngine2()
    private val transport = FakeTransport()
    private var microphone = true
    private val id = UUID.fromString("3235b977-95c2-45c6-b8a2-871b41cf6583")
    private val credential = VoiceCredential("cncall_x", "p", "account.sip.koreaaitel.com", "wss://sip.koreaaitel.com:5063")

    private class FakeMediaEngine2(val inner: FakeMediaEngine = FakeMediaEngine()) : VoiceMediaEngine by inner {
        @Volatile var audio = false
        @Volatile var audioWhenCreated = false
        override fun makeSession(iceServers: List<VoiceIceServer>): VoiceMediaSession {
            audioWhenCreated = audio
            return inner.makeSession(iceServers)
        }
        override fun audioSessionDidActivate() { audio = true }
        override fun audioSessionDidDeactivate() { audio = false }
    }

    private class FakeSystem : SystemCalls {
        var fail = false
        var events: SystemCalls.Events? = null
        val log = mutableListOf<String>()
        val over = CompletableDeferred<Unit>()
        override suspend fun place(number: String, events: SystemCalls.Events, started: suspend (SystemCalls.Controls) -> Unit) {
            if (fail) throw UnsupportedOperationException()
            this.events = events
            log += "place $number"
            started(object : SystemCalls.Controls {
                override suspend fun setActive() { log += "active" }
                override suspend fun setSpeaker(on: Boolean) { log += "speaker $on"; events.speaker(on) }
                override suspend fun disconnect(reason: VoiceCallEndReason) { log += "disconnect $reason" }
            })
            over.complete(Unit)
        }
    }
    private val system = FakeSystem()
    private val calls = VoiceCalls(media, system, { microphone }, { credential, instance ->
        VoiceClient(credential, instance, media, UAConfig(credential, instance), { transport }, Executor { it.run() })
    }, CoroutineScope(SupervisorJob() + main))

    @After fun close() = main.close()

    private fun start(to: String = "01099990000", expires: Instant = Instant.now().plusSeconds(30)) =
        calls.startCall(to, "07000000001", id, expires, credential, UUID.randomUUID())

    private fun onMain(block: suspend () -> Unit) = runBlocking { withTimeout(5_000) { withContext(main) { block() } } }
    private suspend fun idle() = (calls.phase.first { it is VoiceCallPhase.Idle } as VoiceCallPhase.Idle).reason

    @Test fun placesTheAuthorizedCallWithTheMicrophoneOpenFromTheStart() = onMain {
        assertTrue(start())
        assertFalse("한 번에 한 통화", start())
        assertEquals(VoiceCallPhase.Connecting, calls.phase.value)
        val invite = withContext(VoiceThread.dispatcher) { transport.next { it.method == "INVITE" } }
        assertEquals(id.toString(), invite.headers.first("Call-ID"))
        assertTrue("서버가 받기 전 소리를 확인하므로 연결 중에도 마이크가 켜져 있어야 한다", media.audioWhenCreated)
        calls.setMuted(true)
        assertTrue(calls.isMuted.value && media.inner.sessions[0].lastMuted)
        calls.sendDigits("1")
        assertEquals("받기 전에는 보내지 않는다", "", media.inner.sessions[0].digits)
        calls.setSpeaker(true)
        calls.isSpeakerOn.first { it }
        calls.end()
        assertTrue("끊는 즉시 이전 통화의 마이크를 닫는다", media.inner.sessions[0].closed)
        assertEquals(VoiceCallEndReason.LocalHangup, idle())
        system.over.await()
        assertEquals(listOf("place 01099990000", "speaker true", "disconnect LocalHangup"), system.log)
        assertFalse(media.audio)
        assertFalse(calls.isMuted.value || calls.isSpeakerOn.value)
    }

    @Test fun theSystemCanHangUp() = onMain {
        assertTrue(start())
        withContext(VoiceThread.dispatcher) { transport.next { it.method == "INVITE" } }
        system.events!!.hangUp()
        assertEquals(VoiceCallEndReason.LocalHangup, idle())
        system.events!!.audio(true)
        assertFalse("끝난 통화는 마이크를 다시 켜지 못한다", media.audio)
    }

    @Test fun refusesWhenItCannotCall() = onMain {
        assertFalse(start(expires = Instant.now().minusSeconds(1)))
        assertFalse(start(to = "+8210"))
        microphone = false
        assertFalse(start())
        assertEquals(VoiceCallPhase.Idle(null), calls.phase.value)
        microphone = true
        system.fail = true
        assertTrue(start())
        assertTrue(calls.phase.first { it != VoiceCallPhase.Connecting } .let { (it as VoiceCallPhase.Idle).reason } is VoiceCallEndReason.Failed)
        assertTrue(transport.sent.isEmpty())
    }
}
