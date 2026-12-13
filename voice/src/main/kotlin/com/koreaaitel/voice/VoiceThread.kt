package com.koreaaitel.voice

import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * SDK 상태는 스레드 하나에서만 다룬다(iOS 의 MainActor·actor 자리). SIP 처리·통화 상태·등록이 모두 여기서 돈다.
 * 공개 API 는 어느 스레드에서 불러도 된다 — 동기 함수는 이 스레드로 넘겨 끝날 때까지 기다리고, suspend 함수는 이 스레드로 옮겨 돈다.
 */
internal object VoiceThread {
    @Volatile
    private var thread: Thread? = null

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "KoreaAITelVoice").also {
            it.isDaemon = true
            thread = it
        }
    }

    val dispatcher = executor.asCoroutineDispatcher()

    fun isCurrent(): Boolean = Thread.currentThread() === thread

    /** 이 스레드에서 [block] 을 돌리고 결과를 돌려준다. 이미 이 스레드면 바로 돌린다. */
    fun <T> run(block: () -> T): T = if (isCurrent()) block() else runBlocking(dispatcher) { block() }
}

/** 대리자 호출은 기본으로 메인 스레드에서 한다(앱 화면·Core-Telecom 이 메인 스레드에서 돈다). */
internal object MainThreadExecutor : Executor {
    private val handler by lazy { Handler(Looper.getMainLooper()) }

    override fun execute(command: Runnable) {
        if (Looper.myLooper() == Looper.getMainLooper()) command.run() else handler.post(command)
    }
}
