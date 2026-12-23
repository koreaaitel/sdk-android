package com.koreaaitel.verify

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** [message] can be shown to the person. */
public enum class Reason(internal val message: String, internal val code: String? = null) {
    UNSUPPORTED("이 기기에서는 사용할 수 없습니다."),
    INVALID_PHONE("010으로 시작하는 숫자 11자리를 입력해 주세요."),
    KEY("이 기기의 인증 키를 사용할 수 없습니다. 잠금을 해제하고 다시 시도해 주세요."),
    INVALID_RESPONSE("응답을 확인할 수 없습니다."),
    EXPIRED("인증 시간이 지났습니다. 다시 시작해 주세요."),
    BUSY("진행 중인 요청을 먼저 마쳐 주세요."),
    DUPLICATE("이미 생성된 요청입니다. 처음부터 다시 진행해 주세요."),
    UNAUTHORIZED("로그인 상태와 이용 권한을 확인해 주세요."),
    RATE_LIMITED("요청이 많습니다. 잠시 후 다시 시도해 주세요."),
    STOPPED("현재 서비스를 이용할 수 없습니다."),
    NETWORK("연결이 끊겼습니다. 잠시 후 다시 시도해 주세요."),

    NOT_ENABLED("지금은 번호를 등록할 수 없습니다.", "caller_number_not_enabled"),
    UNAVAILABLE("지금은 번호를 등록할 수 없습니다.", "caller_number_unavailable"),
    REFUSED("이 번호는 등록할 수 없습니다.", "caller_number_refused"),
    SEND_FAILED("입력한 정보로 인증번호를 보내지 못했습니다. 이름, 주민등록번호, 통신사를 확인해 주세요.", "identity_send_failed"),
    /** The message may already have been sent. Offer the code field; never resend automatically. */
    SEND_UNCONFIRMED("발송을 확인하지 못했습니다. 문자가 왔다면 인증번호를 입력해 주세요.", "identity_send_unconfirmed"),
    CODE_INVALID("인증번호를 확인해 주세요.", "identity_code_invalid"),
    /** The result is unknown. Submitting the same code again is safe. */
    UNCONFIRMED("인증 결과를 확인하지 못했습니다. 잠시 후 다시 시도해 주세요.", "identity_unconfirmed"),
    IN_PROGRESS("처리 중입니다. 잠시 후 다시 시도해 주세요.", "identity_in_progress"),
    PHONE_MISMATCH("인증한 번호가 입력한 번호와 다릅니다.", "phone_number_mismatch"),
    /** This SDK does not contain the consent text the server requires. */
    UPDATE_REQUIRED("앱을 최신 버전으로 업데이트해 주세요.", "consent_required"),
    /** The registration ended, expired or belongs to another app build. Register the number again. */
    REGISTRATION_INVALID("번호 등록이 끝났습니다. 번호를 다시 등록해 주세요.", "caller_unavailable"),
    DESTINATION_NOT_ALLOWED("이 번호로는 전화를 걸 수 없습니다.", "destination_not_allowed"),
    RECIPIENT_BLOCKED("수신을 거부한 번호입니다.", "recipient_blocked"),
    CLOCK_INVALID("기기의 날짜와 시간을 확인해 주세요.", "device_clock_invalid"),
}

public class VerifyException(public val reason: Reason, public val retryAfterSeconds: Long? = null) :
    Exception(reason.message)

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
                     sessionToken: String? = null, timeoutSeconds: Long? = null): String {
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
        if (timeoutSeconds != null) request.tag(Long::class.javaObjectType, timeoutSeconds)
        return execute(request.url(base.newBuilder().addPathSegments("v2/$path").build())
            .method(method, body).build())
    }

    /** A registered device signs its own requests, so these carry no login or session token. */
    suspend fun device(path: String, body: JsonObject): String =
        execute(Request.Builder()
            .url("https://api.koreaaitel.com/sdk/v2/caller-devices/$path")
            .post(body.toString().toRequestBody("application/json".toMediaType())).build())
}

private val client by lazy {
    OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).callTimeout(15, TimeUnit.SECONDS).build()
}

internal fun checkStatus(code: Int, retry: String?, body: String = "") {
    if (code in 200..201) return
    // Only codes the caller-number flow introduced. Every other response keeps its meaning.
    val known = runCatching { Json.parseToJsonElement(body).jsonObject["code"]?.jsonPrimitive?.content }.getOrNull()
    Reason.entries.firstOrNull { it.code != null && it.code == known }?.let { throw VerifyException(it) }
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
        val timeout = request.tag(Long::class.javaObjectType)
        val http = if (timeout == null) client else client.newBuilder()
            .callTimeout(timeout, TimeUnit.SECONDS).readTimeout(timeout, TimeUnit.SECONDS).build()
        http.newCall(request).execute().use {
            val body = it.body.string()
            checkStatus(it.code, it.header("Retry-After"), body)
            body
        }
    } catch (_: IOException) {
        throw VerifyException(Reason.NETWORK)
    }
}
