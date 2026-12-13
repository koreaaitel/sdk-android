package com.koreaaitel.voice

import java.time.Duration
import java.time.Instant

/**
 * 통화 중 내 음성이 실제로 나가는지 본다. 보낸 패킷 수([Call.sentAudioPackets])가 [window] 동안 늘지 않으면 멈춤이다.
 *
 * 연결·암호화(ICE·DTLS)가 정상이어도 오디오 장치가 돌지 않으면 음성 패킷을 하나도 보내지 않고 받은 소리도 재생하지 않는다
 * (상대도 나도 아무 소리를 못 듣는다). 소리 끔은 무음 프레임을 계속 보내므로 멈춤으로 보지 않는다.
 */
class AudioStallDetector @JvmOverloads constructor(val window: Duration = Duration.ofSeconds(2)) {
    private var lastCount: Int? = null
    private var lastChange: Instant? = null

    /** 표본 하나를 넣는다. 멈춤이면 true. 값을 모르면(null) 판정하지 않는다. */
    fun sample(sent: Int?, at: Instant): Boolean {
        if (sent == null) return false
        val last = lastCount
        if (last != null && sent <= last) {
            return Duration.between(lastChange ?: at, at) >= window
        }
        lastCount = sent
        lastChange = at
        return false
    }

    /** 되살린 뒤 다시 [window] 만큼 기다려 본다. */
    fun restart(at: Instant) {
        lastChange = at
    }
}
