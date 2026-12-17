package com.koreaaitel.verify

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

public enum class Reason {
    UNSUPPORTED, INVALID_PHONE, KEY, INVALID_RESPONSE, EXPIRED, BUSY, DUPLICATE,
    UNAUTHORIZED, RATE_LIMITED, STOPPED, NETWORK
}

public class VerifyException(public val reason: Reason, public val retryAfterSeconds: Long? = null) :
    Exception(reason.name)

internal fun checkResponse(condition: Boolean) {
    if (!condition) throw VerifyException(Reason.INVALID_RESPONSE)
}

internal class Transport(
    backend: String,
    private val accessToken: suspend () -> String,
    private val execute: suspend (Request) -> String = ::send,
) {
    private val customer = backend.toHttpUrl().also {
        require(it.isHttps && it.username.isEmpty() && it.password.isEmpty() &&
            it.query == null && it.fragment == null)
    }

    suspend fun call(method: String, path: String, fields: Map<String, String> = emptyMap(),
                     sessionToken: String? = null): String {
        val request = Request.Builder()
        val base = if (sessionToken == null) {
            val login = try {
                accessToken()
            } catch (_: IOException) {
                throw VerifyException(Reason.NETWORK)
            }
            if (login.isBlank() || login.startsWith("sk_") || login.startsWith("vst_") ||
                login.any { it.code !in 33..126 }) throw VerifyException(Reason.UNAUTHORIZED)
            request.header("Authorization", "Bearer $login")
            customer
        } else {
            checkResponse(sessionToken.matches(Regex("vst_[A-Za-z0-9_-]{43}")))
            request.header("Authorization", "Bearer $sessionToken")
                .header("X-Verify-Platform", "android")
                .header("X-Verify-SDK-Version", "1.0.0")
            "https://api.koreaaitel.com/sdk".toHttpUrl()
        }
        val body = if (method == "POST") {
            Json.encodeToString(fields).toRequestBody("application/json".toMediaType())
        } else null
        return execute(request.url(base.newBuilder().addPathSegments("v2/$path").build())
            .method(method, body).build())
    }
}

private val client by lazy {
    OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).callTimeout(15, TimeUnit.SECONDS).build()
}

internal fun checkStatus(code: Int, retry: String?) {
    when (code) {
        200, 201 -> return
        401, 403 -> throw VerifyException(Reason.UNAUTHORIZED)
        429 -> throw VerifyException(Reason.RATE_LIMITED, retry?.toLongOrNull()?.takeIf { it >= 0 })
        503 -> throw VerifyException(Reason.STOPPED)
        in 500..599 -> throw VerifyException(Reason.NETWORK)
        else -> throw VerifyException(Reason.INVALID_RESPONSE)
    }
}

private suspend fun send(request: Request): String = withContext(Dispatchers.IO) {
    try {
        client.newCall(request).execute().use {
            checkStatus(it.code, it.header("Retry-After"))
            it.body.string()
        }
    } catch (_: IOException) {
        throw VerifyException(Reason.NETWORK)
    }
}
