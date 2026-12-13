package com.koreaaitel.voicesample

import com.koreaaitel.voice.VoiceCallEndReason
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class SessionTest {
    @Test fun simulationUsesSdkPayloadWithoutCredentials() {
        val payload = simulatedPayload()
        assertFalse(payload.isExpired)
        assertNull(payload.from)
        assertNotEquals(payload.callUuid, simulatedPayload().callUuid)
    }

    @Test fun staleExpiryCannotEndAnsweredOrNewSession() {
        val s = Session(UUID.randomUUID(), true)
        assertTrue(s.expires(s.id))
        assertFalse(s.expires(UUID.randomUUID()))
        assertFalse(s.answer().expires(s.id))
        assertFalse(s.answer().connect().expires(s.id))
        assertFalse(s.copy(simulated = false).expires(s.id))
    }

    @Test fun connectionRequiresExplicitAnswer() {
        val s = Session(UUID.randomUUID(), true)
        assertEquals(Phase.RING, s.connect().phase)
        assertEquals(Phase.ACTIVE, s.answer().connect().answer().phase)
    }

    @Test fun importIsBounded() {
        assertEquals("{}", readDevice("{}".byteInputStream()))
        assertTrue(runCatching { readDevice(ByteArray(16385).inputStream()) }.isFailure)
        assertTrue(runCatching { readDevice(ByteArray(0).inputStream()) }.isFailure)
    }

    @Test fun eventsNeverEchoServerDetail() {
        assertFalse(outcome(VoiceCallEndReason.Rejected(403, "secret")).contains("secret"))
        assertEquals("응답 전 종료", outcome(VoiceCallEndReason.CallerCancelled))
    }
}
