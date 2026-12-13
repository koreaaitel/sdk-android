package com.koreaaitel.voice.sip

/** SIP 메시지 한 건(RFC 3261 §7). WSS 에서는 WebSocket 메시지 하나가 SIP 메시지 하나다(RFC 7118 §5.2) — 스트림 프레이밍이 없다. */
internal data class SIPMessage(
    val startLine: StartLine,
    val headers: SIPHeaders = SIPHeaders(),
    var body: String = "",
) {
    sealed interface StartLine {
        data class Request(val method: String, val uri: String) : StartLine
        data class Response(val code: Int, val reason: String) : StartLine
    }

    data class CSeq(val number: Long, val method: String)

    val isRequest: Boolean get() = startLine is StartLine.Request
    val method: String? get() = (startLine as? StartLine.Request)?.method
    val requestUri: String? get() = (startLine as? StartLine.Request)?.uri
    val statusCode: Int? get() = (startLine as? StartLine.Response)?.code
    val reason: String get() = (startLine as? StartLine.Response)?.reason ?: ""

    val callId: String? get() = headers.first("Call-ID")

    val cseq: CSeq?
        get() {
            val raw = headers.first("CSeq") ?: return null
            val parts = raw.split(' ', '\t').filter { it.isNotEmpty() }
            if (parts.size != 2) return null
            val n = parts[0].toLongOrNull() ?: return null
            if (n < 0 || n > 0xFFFF_FFFFL) return null
            return CSeq(n, parts[1].uppercase())
        }

    /** 맨 위 Via 의 branch — 트랜잭션 짝짓기(RFC 3261 §17.1.3, §17.2.3). */
    val topViaBranch: String? get() = headers.values("Via").firstOrNull()?.let { SIPVia.parse(it)?.branch }
    val fromTag: String? get() = headers.first("From")?.let { SIPNameAddr.parse(it)?.param("tag") }
    val toTag: String? get() = headers.first("To")?.let { SIPNameAddr.parse(it)?.param("tag") }

    fun serialized(): String {
        val out = StringBuilder()
        when (val s = startLine) {
            is StartLine.Request -> out.append("${s.method} ${s.uri} SIP/2.0\r\n")
            is StartLine.Response -> out.append("SIP/2.0 ${s.code} ${s.reason}\r\n")
        }
        for (f in headers.fields) {
            if (f.name.equals("Content-Length", ignoreCase = true)) continue
            out.append("${f.name}: ${f.value}\r\n")
        }
        out.append("Content-Length: ${body.toByteArray(Charsets.UTF_8).size}\r\n\r\n")
        out.append(body)
        return out.toString()
    }

    /** 헤더 목록을 복사한 새 메시지(헤더를 고쳐 다시 보낼 때). */
    fun copyMessage(): SIPMessage = SIPMessage(startLine, headers.copy(), body)

    companion object {
        /** 텍스트 하나를 메시지로 읽는다. 접힌 헤더 줄(앞이 공백)은 이어 붙인다. */
        fun parse(text: String): SIPMessage {
            var idx = text.indexOf("\r\n\r\n")
            var sepLen = 4
            if (idx < 0) {
                idx = text.indexOf("\n\n"); sepLen = 2
            }
            // 본문 없는 메시지가 빈 줄 없이 끝난 경우도 받는다.
            if (idx < 0) return parse(text, "")
            return parse(text.substring(0, idx), text.substring(idx + sepLen))
        }

        private fun parse(head: String, rawBody: String): SIPMessage {
            val lines = head.split("\n").map { if (it.endsWith("\r")) it.dropLast(1) else it }.toMutableList()
            while (lines.isNotEmpty() && lines.first().isEmpty()) lines.removeAt(0) // RFC 3261 §7.5 앞쪽 빈 줄은 무시
            val first = lines.firstOrNull() ?: throw SIPParseException("empty")

            val start: StartLine
            if (first.startsWith("SIP/2.0 ")) {
                val parts = first.substring("SIP/2.0 ".length).split(" ", limit = 2)
                val code = parts[0].toIntOrNull()
                if (code == null || code !in 100..699) throw SIPParseException("bad start line")
                start = StartLine.Response(code, if (parts.size > 1) parts[1] else "")
            } else {
                val parts = first.split(" ").filter { it.isNotEmpty() }
                if (parts.size != 3 || parts[2] != "SIP/2.0") throw SIPParseException("bad start line")
                start = StartLine.Request(parts[0].uppercase(), parts[1])
            }

            val headers = SIPHeaders()
            var pendingName: String? = null
            var pendingValue = StringBuilder()
            for (line in lines.drop(1)) {
                if (line.startsWith(" ") || line.startsWith("\t")) {
                    if (pendingName == null) throw SIPParseException("bad header: $line")
                    pendingValue.append(" ").append(line.trimWs())
                    continue
                }
                pendingName?.let { headers.add(it, pendingValue.toString()) }
                val colon = line.indexOf(':')
                if (colon < 0) throw SIPParseException("bad header: $line")
                val name = line.substring(0, colon).trimWs()
                if (name.isEmpty()) throw SIPParseException("bad header: $line")
                pendingName = name
                pendingValue = StringBuilder(line.substring(colon + 1).trimWs())
            }
            pendingName?.let { headers.add(it, pendingValue.toString()) }

            var body = rawBody
            headers.first("Content-Length")?.let { lenText ->
                // 음수·숫자 아님은 거절한다.
                val len = lenText.trimWs().toIntOrNull()
                if (len == null || len < 0) throw SIPParseException("bad header: Content-Length")
                val bytes = rawBody.toByteArray(Charsets.UTF_8)
                if (bytes.size < len) throw SIPParseException("length mismatch")
                body = String(bytes, 0, len, Charsets.UTF_8)
            }
            return SIPMessage(start, headers, body)
        }
    }
}

internal class SIPParseException(message: String) : Exception(message)

/** 헤더 목록. 순서를 지키고 이름은 대소문자를 가리지 않는다. 축약형(RFC 3261 §7.3.3)은 읽을 때 정식 이름으로 바꾼다. */
internal class SIPHeaders {
    data class Field(val name: String, val value: String)

    private val list = mutableListOf<Field>()
    val fields: List<Field> get() = list

    fun add(name: String, value: String) {
        list.add(Field(canonical(name), value))
    }

    /** 같은 이름을 모두 지우고 하나로 둔다. */
    fun set(name: String, value: String) {
        remove(name)
        add(name, value)
    }

    fun remove(name: String) {
        val n = canonical(name)
        list.removeAll { it.name.equals(n, ignoreCase = true) }
    }

    /** 그 이름의 첫 헤더 줄 값(쉼표로 나누지 않음). */
    fun first(name: String): String? {
        val n = canonical(name)
        return list.firstOrNull { it.name.equals(n, ignoreCase = true) }?.value
    }

    /** 그 이름의 모든 값. 쉼표로 이어 쓴 값(Via·Route·Record-Route·Contact 등)은 하나씩 나눈다(RFC 3261 §7.3.1). */
    fun values(name: String): List<String> = lines(name).flatMap(::splitCommaList)

    /** 헤더 줄 그대로(나누지 않음) — Record-Route 를 그대로 복사할 때. */
    fun lines(name: String): List<String> {
        val n = canonical(name)
        return list.filter { it.name.equals(n, ignoreCase = true) }.map { it.value }
    }

    fun copy(): SIPHeaders = SIPHeaders().also { it.list.addAll(list) }

    override fun equals(other: Any?): Boolean = other is SIPHeaders && other.list == list
    override fun hashCode(): Int = list.hashCode()

    companion object {
        val compactForms = mapOf(
            "i" to "Call-ID", "m" to "Contact", "e" to "Content-Encoding", "l" to "Content-Length",
            "c" to "Content-Type", "f" to "From", "s" to "Subject", "k" to "Supported", "t" to "To", "v" to "Via",
            "o" to "Event", "r" to "Refer-To", "b" to "Referred-By", "u" to "Allow-Events", "x" to "Session-Expires",
        )

        fun canonical(name: String): String = if (name.length == 1) compactForms[name.lowercase()] ?: name else name
    }
}

/** 따옴표와 <> 안의 쉼표는 나누지 않는다. */
internal fun splitCommaList(s: String): List<String> {
    val out = mutableListOf<String>()
    val cur = StringBuilder()
    var inQuote = false
    var inAngle = false
    var escaped = false
    for (ch in s) {
        if (escaped) {
            cur.append(ch); escaped = false; continue
        }
        when {
            ch == '\\' && inQuote -> { escaped = true; cur.append(ch) }
            ch == '"' -> { inQuote = !inQuote; cur.append(ch) }
            ch == '<' && !inQuote -> { inAngle = true; cur.append(ch) }
            ch == '>' && !inQuote -> { inAngle = false; cur.append(ch) }
            ch == ',' && !inQuote && !inAngle -> {
                val t = cur.toString().trimWs()
                if (t.isNotEmpty()) out.add(t)
                cur.clear()
            }
            else -> cur.append(ch)
        }
    }
    val t = cur.toString().trimWs()
    if (t.isNotEmpty()) out.add(t)
    return out
}
