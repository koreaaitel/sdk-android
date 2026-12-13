package com.koreaaitel.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceDeviceRegistrationTest {
    private val endpoint = "wss://sip.example.invalid:5063"
    private val response = """
        {
          "number": "+827000000002",
          "sip": {
            "aor": "mrd_device@example.invalid",
            "username": "mrd_device",
            "password": "device-secret",
            "realm": "example.invalid",
            "wsUrl": "wss://sip.example.invalid:5063"
          },
          "push": {"provider": "fcm", "param": "partner-project"},
          "futureField": true
        }
    """.trimIndent()

    private val issued = response
        .replace(endpoint, "wss://sip.koreaaitel.com:5063")
        .replace("example.invalid", "account.sip.koreaaitel.com")

    @Test
    fun buildsCredentialAndFcmBinding() {
        val ice = listOf(VoiceIceServer(listOf("stun:stun.example.invalid")))
        val registration = VoiceDeviceRegistration.fromJson(response, ice, endpoint)
        assertEquals("+827000000002", registration.number)
        assertTrue(registration.matchesLine("+827000000002"))
        assertTrue(registration.matchesLine("07000000002"))
        assertFalse(registration.matchesLine("07000000003"))
        assertEquals(
            VoiceCredential("mrd_device", "device-secret", "example.invalid", "wss://sip.example.invalid:5063", ice),
            registration.credential,
        )
        assertEquals(emptyList<VoiceIceServer>(), VoiceDeviceRegistration.fromJson(response, expectedWebSocketUrl = endpoint).credential.iceServers)
        val token = "installation:fake-token_12345"
        val binding = registration.pushBinding(token)
        assertEquals(VoicePushBinding(VoicePushBinding.Provider.FCM, "partner-project", token), binding)
        assertFalse(binding.toString().contains(token))
        assertFalse(registration.toString().contains("device-secret"))
        assertThrows(IllegalArgumentException::class.java) { registration.pushBinding("") }
        assertThrows(IllegalArgumentException::class.java) { registration.pushBinding("$token;pn-param=wrong") }
    }

    @Test
    fun rejectsInconsistentOrMalformedCredentialsWithoutEchoingSecret() {
        for (bad in listOf(
            response.dropLast(1),
            response.replace("+827000000002", "07000000002"),
            response.replace("mrd_device@", "another@"),
            response.replace("mrd_device", "device;id"),
            response.replace("device-secret", ""),
            response.replace("wss://", "ws://"),
            response.replace("wss://", "wss://user@"),
            response.replace("wss://", "wss://#"),
            response.replace("fcm", "apns"),
            response.replace("partner-project", "tenant;pn-param=another"),
        )) {
            val failure = assertThrows(IllegalArgumentException::class.java) {
                VoiceDeviceRegistration.fromJson(bad, expectedWebSocketUrl = endpoint)
            }
            assertFalse(failure.toString().contains("device-secret"))
            assertNull(failure.cause)
        }
    }

    @Test fun defaultEndpointAndAccountRealmAreDistinct() {
        val result = VoiceDeviceRegistration.fromJson(issued).credential
        assertEquals("wss://sip.koreaaitel.com:5063", result.webSocketUrl)
        assertEquals("account.sip.koreaaitel.com", result.realm)
        assertEquals("mrd_device@account.sip.koreaaitel.com", result.addressOfRecord)
    }

    @Test fun registrationCannotSelectItsOwnHost() {
        assertThrows(IllegalArgumentException::class.java) { VoiceDeviceRegistration.fromJson(response) }
        for (other in listOf(
            "wss://sip.koreaaitel.com",
            "wss://sip.koreaaitel.com:5064",
            "wss://sip.koreaaitel.com:5063/",
            "wss://sip.koreaaitel.com.example.invalid:5063",
            "wss://account.sip.koreaaitel.com:5063",
        )) {
            val bad = issued.replace("wss://sip.koreaaitel.com:5063", other)
            assertThrows(IllegalArgumentException::class.java) { VoiceDeviceRegistration.fromJson(bad) }
        }
        // An explicit endpoint replaces the default and does not implicitly accept a second host.
        assertThrows(IllegalArgumentException::class.java) {
            VoiceDeviceRegistration.fromJson(issued, expectedWebSocketUrl = endpoint)
        }
        assertEquals(endpoint, VoiceDeviceRegistration.fromJson(response, expectedWebSocketUrl = endpoint).credential.webSocketUrl)
    }

    @Test fun addressOfRecordMustMatchTheIssuedAccountAndUsername() {
        for (other in listOf(
            "mrd_device@other.sip.koreaaitel.com",
            "another@account.sip.koreaaitel.com",
            "mrd_device@sip.koreaaitel.com",
        )) {
            val bad = issued.replace("mrd_device@account.sip.koreaaitel.com", other)
            assertThrows(IllegalArgumentException::class.java) { VoiceDeviceRegistration.fromJson(bad) }
        }
    }

    @Test fun credentialsAndIceSecretsAreRedacted() {
        val ice = VoiceIceServer(listOf("turn:relay.example.invalid"), "relay-user", "turn-pass")
        val account = VoiceDeviceRegistration.fromJson(response, listOf(ice), endpoint).credential
        for (sensitive in listOf("relay-user", "turn-pass", "device-secret", "mrd_device", "example.invalid")) {
            assertFalse(account.toString().contains(sensitive))
            assertFalse(ice.toString().contains(sensitive))
        }
        val payload = VoicePushPayload.from(pushPayload("00000000-1111-4222-8333-444444444444"))!!
        assertFalse(payload.toString().contains(payload.line))
        assertFalse(payload.toString().contains(payload.from!!))
        for (bad in listOf("ws://sip.example.invalid", "$endpoint?secret", "$endpoint#secret", "wss://name@sip.example.invalid", "wss://bad host")) {
            val failure = assertThrows(IllegalArgumentException::class.java) { account.copy(webSocketUrl = bad) }
            assertFalse(failure.toString().contains(bad))
            assertNull(failure.cause)
        }
    }
}
