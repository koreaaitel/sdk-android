package com.koreaaitel.voice

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant

class AudioStallDetectorTest {
    private val t0: Instant = Instant.ofEpochSecond(1_000)
    private fun at(seconds: Long): Instant = t0.plusSeconds(seconds)
    private fun detector() = AudioStallDetector(Duration.ofSeconds(2))

    @Test
    fun sendingIsNotStalled() {
        val d = detector()
        for (i in 0 until 10) assertFalse(d.sample(i * 50, at(i.toLong())))
    }

    /** 연결 뒤 처음부터 보낸 패킷이 0 에 머문다. */
    @Test
    fun neverSendingStallsAfterWindow() {
        val d = detector()
        assertFalse(d.sample(0, t0))
        assertFalse(d.sample(0, at(1)))
        assertTrue(d.sample(0, at(2)))
    }

    /** 통화 중 멈춤(늦은 끄기 신호): 늘다가 멈춘 지 window 가 지나면. */
    @Test
    fun stopsMidCall() {
        val d = detector()
        assertFalse(d.sample(50, t0))
        assertFalse(d.sample(100, at(1)))
        assertFalse(d.sample(100, at(2)))
        assertTrue(d.sample(100, at(3)))
    }

    @Test
    fun unknownCountIsIgnored() {
        val d = detector()
        assertFalse(d.sample(null, t0))
        assertFalse(d.sample(null, at(5)))
    }

    @Test
    fun restartWaitsAnotherWindow() {
        val d = detector()
        d.sample(0, t0)
        assertTrue(d.sample(0, at(2)))
        d.restart(at(2))
        assertFalse(d.sample(0, at(3)))
        assertTrue(d.sample(0, at(4)))
        // 되살아나면 다시 정상.
        assertFalse(d.sample(30, at(5)))
    }
}
