package com.koreaaitel.voice.sip

import java.security.SecureRandom

/** 공백·탭만 다듬는다(줄바꿈은 그대로). */
internal fun String.trimWs(): String = trim { it == ' ' || it == '\t' }

/** `;이름=값` 목록. 순서를 지키고 이름은 대소문자를 가리지 않는다. 값이 없는 파라미터(`;lr`)는 null. */
internal class SIPParams() {
    data class Item(val name: String, var value: String?)

    val items: MutableList<Item> = mutableListOf()

    /** `a=1;b;c="x;y"` 처럼 첫 `;` 를 뺀 문자열. 따옴표 안의 `;` 는 나누지 않는다. */
    constructor(parsing: String) : this() {
        val parts = mutableListOf<String>()
        val cur = StringBuilder()
        var inQuote = false
        for (ch in parsing) {
            if (ch == '"') inQuote = !inQuote
            if (ch == ';' && !inQuote) {
                parts.add(cur.toString()); cur.clear(); continue
            }
            cur.append(ch)
        }
        parts.add(cur.toString())
        for (p in parts) {
            val t = p.trimWs()
            if (t.isEmpty()) continue
            val eq = t.indexOf('=')
            if (eq >= 0) items.add(Item(t.substring(0, eq).trimWs(), t.substring(eq + 1).trimWs()))
            else items.add(Item(t, null))
        }
    }

    fun has(name: String): Boolean = items.any { it.name.equals(name, ignoreCase = true) }

    fun value(name: String): String? = items.firstOrNull { it.name.equals(name, ignoreCase = true) }?.value?.let(::unquote)

    fun set(name: String, value: String?) {
        val existing = items.firstOrNull { it.name.equals(name, ignoreCase = true) }
        if (existing != null) existing.value = value else items.add(Item(name, value))
    }

    fun copy(): SIPParams = SIPParams().also { c -> items.forEach { c.items.add(Item(it.name, it.value)) } }

    override fun equals(other: Any?): Boolean = other is SIPParams && other.items == items
    override fun hashCode(): Int = items.hashCode()

    override fun toString(): String = items.joinToString("") { i -> i.value?.let { ";${i.name}=$it" } ?: ";${i.name}" }

    companion object {
        fun unquote(v: String): String {
            if (v.length < 2 || v.first() != '"' || v.last() != '"') return v
            return v.substring(1, v.length - 1).replace("\\\"", "\"")
        }
    }
}

/** SIP URI(RFC 3261 §19.1). 헤더 파라미터(`?`)는 다루지 않는다. */
internal data class SIPURI(
    val scheme: String = "sip",
    val user: String?,
    val host: String,
    val port: Int? = null,
    val params: SIPParams = SIPParams(),
) {
    override fun toString(): String {
        val s = StringBuilder("$scheme:")
        if (user != null) s.append("$user@")
        s.append(host)
        if (port != null) s.append(":$port")
        return s.append(params.toString()).toString()
    }

    /** AoR 비교용(user@host, host 는 소문자). */
    val addressOfRecord: String get() = "${user?.let { "$it@" } ?: ""}${host.lowercase()}"

    companion object {
        fun parse(raw: String): SIPURI? {
            val s = raw.trimWs()
            val colon = s.indexOf(':')
            if (colon < 0) return null
            val scheme = s.substring(0, colon).lowercase()
            if (scheme != "sip" && scheme != "sips") return null
            var rest = s.substring(colon + 1)
            rest.indexOf('?').let { if (it >= 0) rest = rest.substring(0, it) }
            var paramsPart = ""
            rest.indexOf(';').let {
                if (it >= 0) {
                    paramsPart = rest.substring(it + 1)
                    rest = rest.substring(0, it)
                }
            }
            var user: String? = null
            rest.lastIndexOf('@').let {
                if (it >= 0) {
                    user = rest.substring(0, it)
                    rest = rest.substring(it + 1)
                }
            }
            var host = rest
            var port: Int? = null
            if (host.startsWith("[")) {
                val close = host.indexOf(']')
                if (close >= 0) {
                    val after = host.substring(close + 1)
                    if (after.startsWith(":")) port = after.substring(1).toIntOrNull()
                    host = host.substring(0, close + 1)
                }
            } else {
                val c = host.lastIndexOf(':')
                if (c >= 0) {
                    port = host.substring(c + 1).toIntOrNull()
                    host = host.substring(0, c)
                }
            }
            if (host.isEmpty()) return null
            return SIPURI(scheme, user, host, port, SIPParams(paramsPart))
        }
    }
}

/** name-addr / addr-spec + 헤더 파라미터(From·To·Contact·Route 의 값). */
internal data class SIPNameAddr(
    val displayName: String? = null,
    val uri: String,
    val params: SIPParams = SIPParams(),
) {
    fun param(name: String): String? = params.value(name)

    override fun toString(): String {
        val s = StringBuilder()
        if (displayName != null) s.append("\"${displayName.replace("\"", "\\\"")}\" ")
        return s.append("<$uri>").append(params.toString()).toString()
    }

    companion object {
        fun parse(raw: String): SIPNameAddr? {
            val s = raw.trimWs()
            val lt = s.indexOf('<')
            val gt = if (lt >= 0) s.indexOf('>', lt) else -1
            val result = if (lt >= 0 && gt >= 0) {
                val name = s.substring(0, lt).trimWs()
                var after = s.substring(gt + 1).trimStart(' ')
                if (after.startsWith(";")) after = after.substring(1)
                SIPNameAddr(if (name.isEmpty()) null else SIPParams.unquote(name), s.substring(lt + 1, gt), SIPParams(after))
            } else {
                // <> 없는 addr-spec 에서는 `;` 뒤가 헤더 파라미터다(RFC 3261 §20.10).
                val semi = s.indexOf(';')
                if (semi >= 0) SIPNameAddr(null, s.substring(0, semi), SIPParams(s.substring(semi + 1)))
                else SIPNameAddr(null, s, SIPParams())
            }
            return if (result.uri.isEmpty()) null else result
        }
    }
}

/** Via 한 값(RFC 3261 §20.42). */
internal data class SIPVia(val transport: String, val sentBy: String, val params: SIPParams) {
    val branch: String? get() = params.value("branch")

    override fun toString(): String = "SIP/2.0/$transport $sentBy$params"

    companion object {
        fun parse(raw: String): SIPVia? {
            val s = raw.trimWs()
            val sp = s.indexOf(' ')
            if (sp < 0) return null
            val proto = s.substring(0, sp)
            val rest = s.substring(sp + 1).trimStart(' ')
            if (rest.isEmpty() || !proto.uppercase().startsWith("SIP/2.0/")) return null
            val transport = proto.substring("SIP/2.0/".length).uppercase()
            val semi = rest.indexOf(';')
            return if (semi >= 0) SIPVia(transport, rest.substring(0, semi).trimWs(), SIPParams(rest.substring(semi + 1)))
            else SIPVia(transport, rest.trimWs(), SIPParams())
        }
    }
}

internal object SIPIdentifiers {
    private val rng = SecureRandom()
    private const val CHARS = "abcdefghijklmnopqrstuvwxyz0123456789"

    /** RFC 3261 §8.1.1.7 magic cookie 로 시작하는 branch. */
    fun branch(): String = "z9hG4bK" + random(16)
    fun tag(): String = random(10)
    fun callId(): String = random(24)

    /** RFC 7118 §5 — WebSocket 클라이언트는 실제 주소를 모르므로 `<무작위>.invalid` 를 Via·Contact 에 쓴다. */
    fun invalidHost(): String = random(12).lowercase() + ".invalid"

    fun random(n: Int): String = buildString(n) { repeat(n) { append(CHARS[rng.nextInt(CHARS.length)]) } }
}
