package com.koreaaitel.voicesample

import java.time.Instant
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class PushGateTest {
    private val json = """
        {"number":"+827000000000","push":{"provider":"fcm","param":"example-project"},
         "sip":{"aor":"test@account.sip.koreaaitel.com","username":"test","password":"dummy",
                "realm":"account.sip.koreaaitel.com","wsUrl":"wss://sip.koreaaitel.com:5063"}}
    """.trimIndent()
    private val device = parseDevice(json)
    private val token = "synthetic:installation_token"
    private val push = mapOf(
        "type" to "incoming_call", "line" to device.number,
        "callUuid" to UUID.randomUUID().toString(), "callerNumber" to "",
        "expiresAt" to Instant.now().plusSeconds(10).toEpochMilli().toString(),
    )

    @Test fun publicAccountHasOneValidDnsLabel() {
        for (label in listOf("a", "Ac-123", "a".repeat(63))) {
            val realm = "$label.SIP.KOREAAITEL.COM"
            assertEquals(realm, parseDevice(json.replace("account.sip.koreaaitel.com", realm)).credential.realm)
        }
    }

    @Test fun publicImportAndRestoreRejectForeignRealmsAndEndpoints() {
        for (realm in listOf(
            "example.invalid", "sip.koreaaitel.com", ".sip.koreaaitel.com",
            "extra.account.sip.koreaaitel.com", "account.sip.koreaaitel.com.example.invalid",
            "bad-.sip.koreaaitel.com", "-bad.sip.koreaaitel.com", "a".repeat(64) + ".sip.koreaaitel.com",
        )) {
            assertThrows(IllegalArgumentException::class.java) {
                parseDevice(json.replace("account.sip.koreaaitel.com", realm))
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseDevice(json.replace("wss://sip.koreaaitel.com:5063", "wss://other.example.invalid:5063"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseDevice(json.replace("test@account.", "test@different."))
        }
    }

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
