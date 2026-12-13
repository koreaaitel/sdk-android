package com.koreaaitel.voicesample

import com.koreaaitel.voice.VoiceDeviceRegistration
import java.time.Instant
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class PushGateTest {
    private val device = VoiceDeviceRegistration.fromJson("""
        {"number":"+827000000000","push":{"provider":"fcm","param":"example-project"},
         "sip":{"aor":"test@example.invalid","username":"test","password":"dummy",
                "realm":"example.invalid","wsUrl":"wss://example.invalid"}}
    """.trimIndent(), expectedWebSocketUrl = "wss://example.invalid")
    private val token = "synthetic:installation_token"
    private val push = mapOf(
        "type" to "incoming_call", "line" to device.number,
        "callUuid" to UUID.randomUUID().toString(), "callerNumber" to "",
        "expiresAt" to Instant.now().plusSeconds(10).toEpochMilli().toString(),
    )

    @Test fun restoredBindingRequiresMatchingProjectAndValidToken() {
        assertEquals(token, device.checkedBinding(token, "example-project").token)
        assertTrue(runCatching { device.checkedBinding(token, "different") }.isFailure)
        assertTrue(runCatching { device.checkedBinding(token, null) }.isFailure)
        assertTrue(runCatching { device.checkedBinding("short", "example-project") }.isFailure)
    }

    @Test fun coldStartAcceptsTheMatchingLineAndDeduplicatesAfterHangup() {
        val gate = PushGate()
        assertTrue(gate.accept(device, push + ("line" to "07000000000"), false))
        assertFalse(gate.accept(device, push, false))
        assertTrue(gate.accept(device, push + ("callUuid" to UUID.randomUUID().toString()), false))
    }

    @Test fun lateBusyMalformedAndForeignPushesCannotWakeTheLine() {
        val gate = PushGate()
        assertFalse(gate.accept(device, push + ("expiresAt" to "1"), false))
        assertFalse(gate.accept(device, push + ("line" to "+827000000001"), false))
        assertFalse(gate.accept(device, push - "callUuid", false))
        assertFalse(gate.accept(device, push, true))
        assertTrue(gate.accept(device, push, false))
    }
}
