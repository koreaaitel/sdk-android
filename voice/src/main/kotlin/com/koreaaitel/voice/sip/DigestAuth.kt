package com.koreaaitel.voice.sip

import java.security.MessageDigest
import java.util.Locale

/** SIP digest 인증(RFC 3261 §22, RFC 2617). 한국AI통신 엣지는 MD5 · qop=auth(또는 qop 없음)를 쓴다. */
internal data class DigestChallenge(
    val realm: String,
    val nonce: String,
    val opaque: String?,
    val algorithm: String?,
    val qop: List<String>,
    val stale: Boolean,
) {
    val supported: Boolean get() = algorithm?.uppercase()?.let { it == "MD5" } ?: true

    companion object {
        /** `WWW-Authenticate` / `Proxy-Authenticate` 값. Digest 가 아니거나 realm·nonce 가 없으면 null. */
        fun parse(header: String): DigestChallenge? {
            val s = header.trimWs()
            if (!s.lowercase().startsWith("digest")) return null
            val fields = mutableMapOf<String, String>()
            for (part in splitCommaList(s.substring("digest".length))) {
                val eq = part.indexOf('=')
                if (eq < 0) continue
                fields[part.substring(0, eq).trimWs().lowercase()] = SIPParams.unquote(part.substring(eq + 1).trimWs())
            }
            val realm = fields["realm"] ?: return null
            val nonce = fields["nonce"] ?: return null
            return DigestChallenge(
                realm = realm,
                nonce = nonce,
                opaque = fields["opaque"],
                algorithm = fields["algorithm"],
                qop = (fields["qop"] ?: "").split(",").map { it.trimWs().lowercase() }.filter { it.isNotEmpty() },
                stale = fields["stale"]?.lowercase() == "true",
            )
        }
    }
}

internal class DigestCredentials(val username: String, val password: String)

internal object DigestAuth {
    /** Authorization 헤더 값. nc 는 같은 nonce 로 다시 쓸 때마다 올린다. */
    fun authorization(
        challenge: DigestChallenge,
        credentials: DigestCredentials,
        method: String,
        uri: String,
        nonceCount: Long = 1,
        cnonce: String = SIPIdentifiers.random(16),
    ): String {
        val c = challenge
        val ha1 = md5("${credentials.username}:${c.realm}:${credentials.password}")
        val ha2 = md5("$method:$uri")
        val parts = mutableListOf(
            "username=\"${credentials.username}\"",
            "realm=\"${c.realm}\"",
            "nonce=\"${c.nonce}\"",
            "uri=\"$uri\"",
        )
        if ("auth" in c.qop) {
            val nc = String.format(Locale.ROOT, "%08x", nonceCount)
            val response = md5("$ha1:${c.nonce}:$nc:$cnonce:auth:$ha2")
            parts += listOf("response=\"$response\"", "qop=auth", "nc=$nc", "cnonce=\"$cnonce\"")
        } else {
            parts.add("response=\"${md5("$ha1:${c.nonce}:$ha2")}\"")
        }
        parts.add("algorithm=MD5")
        c.opaque?.let { parts.add("opaque=\"$it\"") }
        return "Digest " + parts.joinToString(", ")
    }

    fun md5(s: String): String =
        MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8)).joinToString("") { String.format(Locale.ROOT, "%02x", it) }
}
