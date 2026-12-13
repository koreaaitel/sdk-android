package com.koreaaitel.voice.transport

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.util.concurrent.TimeUnit

/** SIP 메시지를 주고받는 연결 하나. WSS 하나로 모든 요청을 보낸다(엣지가 아웃바운드 프록시). */
internal interface SIPTransport {
    /** Via 의 전송 토큰(RFC 7118: WS / WSS). */
    val viaTransport: String

    /** Contact URI 의 `transport=` 값(RFC 7118: ws). */
    val contactTransport: String
    suspend fun connect()
    suspend fun send(text: String)

    /** 받은 메시지(텍스트). 연결이 끊기면 닫힌다. 닫기 전까지는 같은 채널을 돌려준다. */
    fun incoming(): ReceiveChannel<String>
    fun close()
}

/** 연결이 없거나 닫혔다. */
internal class VoiceTransportException(message: String) : Exception(message)

/**
 * RFC 7118 SIP over WebSocket(OkHttp). 하위 프로토콜은 `sip`.
 * 앞에 있는 동안 NAT·프록시가 연결을 끊지 않게 WebSocket ping 을 보낸다(응답이 없으면 OkHttp 가 연결을 실패로 닫는다).
 */
internal class WebSocketTransport(
    private val url: String,
    keepAliveSeconds: Long = 25,
    /** 시험 전용: 자체 서명 인증서를 믿는 클라이언트 등을 넣는다. 공개 API 로는 바꿀 수 없다. */
    baseClient: OkHttpClient = sharedClient,
) : SIPTransport {
    override val viaTransport = "WSS"
    override val contactTransport = "ws"

    private val client = baseClient.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .pingInterval(keepAliveSeconds, TimeUnit.SECONDS)
        .build()
    private val lock = Any()
    private var socket: WebSocket? = null
    private var channel: Channel<String>? = null
    private var opened: CompletableDeferred<Unit>? = null

    override fun incoming(): ReceiveChannel<String> = synchronized(lock) {
        channel ?: Channel<String>(Channel.UNLIMITED).also { channel = it }
    }

    override suspend fun connect() {
        val ch = incoming() as Channel<String>
        val open = CompletableDeferred<Unit>()
        synchronized(lock) { opened = open }
        val request = Request.Builder().url(url).header("Sec-WebSocket-Protocol", "sip").build()
        val ws = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                open.complete(Unit)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                ch.trySend(text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                ch.trySend(bytes.utf8())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                close()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                close()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                open.completeExceptionally(t)
                close()
            }
        })
        synchronized(lock) { socket = ws }
        try {
            open.await()
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    override suspend fun send(text: String) {
        val ws = synchronized(lock) { socket } ?: throw VoiceTransportException("not connected")
        if (!ws.send(text)) throw VoiceTransportException("closed")
    }

    override fun close() {
        val (ws, ch, open) = synchronized(lock) {
            val out = Triple(socket, channel, opened)
            socket = null; channel = null; opened = null
            out
        }
        ws?.close(1000, null)
        open?.completeExceptionally(VoiceTransportException("closed"))
        ch?.close()
    }

    companion object {
        /** 연결 풀·스레드를 함께 쓴다. */
        val sharedClient: OkHttpClient by lazy { OkHttpClient() }
    }
}
