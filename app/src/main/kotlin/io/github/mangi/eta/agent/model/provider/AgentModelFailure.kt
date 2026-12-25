package io.github.mangi.eta.agent.model.provider

import io.github.mangi.eta.R
import io.github.mangi.eta.core.AppStrings
import okhttp3.Headers
import org.json.JSONObject
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ProtocolException
import javax.net.ssl.SSLException

/** Provider boundaries classify failures; only the request loop spends the retry budget. */
internal class AgentModelFailure(
    val code: String,
    val retryable: Boolean,
    message: String,
    cause: Throwable? = null,
    val retryAfterMs: Long? = null,
    /** Optional per-failure cap, within the configured total retry budget. */
    val retryLimit: Int? = null,
    /** True only for a generic invalid-request response with no parameter diagnosis. */
    val parameterProbe: Boolean = false,
    val rateLimited: Boolean = false,
    /** Optional wire repair must never override an authentication, quota, or overflow verdict. */
    val allowsParameterRecovery: Boolean = false,
    /** 受控保存的上游响应正文；不并入本地摘要或日志。 */
    val rawResponse: String? = null,
    val httpStatus: Int? = null,
) : IllegalStateException(message, cause) {
    val upstreamRawResponse: String?
        get() = rawResponse ?: (cause as? AgentModelFailure)?.upstreamRawResponse

    val upstreamHttpStatus: Int?
        get() = httpStatus ?: (cause as? AgentModelFailure)?.upstreamHttpStatus

    fun displayMessageWithUpstream(): String = buildString {
        append(message.orEmpty())
        val raw = upstreamRawResponse?.trim().orEmpty()
        if (raw.isNotEmpty()) {
            append("\\n\\n上游原始错误")
            upstreamHttpStatus?.let { append("（HTTP ").append(it).append('）') }
            append("：\\n").append(raw)
        }
    }

    fun withUpstreamResponse(raw: String, status: Int? = null): AgentModelFailure = AgentModelFailure(
        code = code,
        retryable = retryable,
        message = message.orEmpty(),
        cause = cause,
        retryAfterMs = retryAfterMs,
        retryLimit = retryLimit,
        parameterProbe = parameterProbe,
        rateLimited = rateLimited,
        allowsParameterRecovery = allowsParameterRecovery,
        rawResponse = raw.take(MAX_RAW_RESPONSE_CHARS),
        httpStatus = status ?: httpStatus,
    )

    fun withRetryHints(hints: AgentModelRetryHints.Hints): AgentModelFailure {
        if (hints.retryAfterMs == null && hints.shouldRetry == null) return this
        return AgentModelFailure(
            code = code,
            retryable = retryable && hints.shouldRetry != false,
            message = message.orEmpty(),
            cause = this,
            retryAfterMs = hints.retryAfterMs ?: retryAfterMs,
            retryLimit = retryLimit,
            parameterProbe = parameterProbe,
            rateLimited = rateLimited,
            allowsParameterRecovery = allowsParameterRecovery && hints.shouldRetry != false,
            rawResponse = rawResponse,
            httpStatus = httpStatus,
        )
    }

    companion object {
        // Edge-to-origin TLS failures are retryable; changing client TLS cannot fix them.
        private val transientStatus = setOf(
            408, 429, 500, 502, 503, 504, 520, 521, 522, 523, 524, 525, 529,
        )
        private val permanentCodes = setOf(
            "insufficient_quota", "quota_exceeded", "billing_error", "usage_limit_reached",
            "gousagelimiterror", "freeusagelimiterror",
            "subscription_sharing_usage_limit_exceeded",
            "subscription_sharing_workplace_individual_usage_limit_exceeded",
        )
        private val permanentMessageHints = listOf(
            "insufficient_quota", "out of budget", "billing", "available balance",
            "gousagelimiterror", "freeusagelimiterror", "exceeded your current quota",
            "monthly usage limit", "daily usage limit", "subscription usage limit",
        )
        private val rateLimitCodes = setOf(
            "rate_limit_exceeded", "rate_limit_error", "rate_limit", "rate_limited",
            "too_many_requests", "throttling", "throttlingexception", "429",
        )
        private val transientCodes = rateLimitCodes + setOf(
            "overloaded", "overloaded_error", "model_overloaded", "capacity_exceeded", "slow_down",
            "server_error", "internal_server_error", "internal_error", "api_error",
            "provider_unavailable", "service_unavailable", "service_unavailable_error", "upstream_unavailable",
            "upstream_error", "upstream_stream_read_error", "bad_gateway", "gateway_timeout",
            "request_timeout", "timeout",
            "resource_exhausted", "unavailable", "internal", "deadline_exceeded", "aborted",
        )
        private val rateLimitMessagePattern = Regex(
            "rate.?limit|too many requests|throttl(?:ing|ed)|token usage limit.*per (?:minute|second)",
            RegexOption.IGNORE_CASE,
        )
        private val transientMessagePattern = Regex(
            listOf(
                "overloaded", "server_busy", "servers are currently busy",
                "currently experiencing high demand", "model is at capacity", "rate.?limit",
                "too many requests", "throttling",
                "service.?(?:is.?)?(?:temporarily.?)?unavailable",
                "provider.?(?:is.?)?temporarily.?unavailable",
                "upstream.?(?:sse.?)?(?:stream|request).?failed", "unable to forward upstream",
                "stream disconnected before completion", "stream was interrupted",
                "connection.?(?:closed|reset|lost|refused)", "socket hang up",
                "please retry your request", "try your request again", "you can retry your request",
            ).joinToString("|"),
            RegexOption.IGNORE_CASE,
        )
        private val nonOverflowPattern = Regex(
            "rate.?limit|too many requests|throttling|service.?unavailable|overloaded",
            RegexOption.IGNORE_CASE,
        )
        private val overflowCodes = setOf(
            "context_length_exceeded", "context_window_exceeded", "model_context_window_exceeded",
            "prompt_too_long", "input_too_long", "request_too_large",
        )
        private val overflowMessagePattern = Regex(
            listOf(
                "maximum context length", "prompt (?:is )?too long", "prompt exceeds max length",
                "input is too long", "exceeds the context window", "context window exceeded",
                "context window exceeds", "model_context_window_exceeded", "exceeded model token limit",
                "token limit exceeded", "too many tokens", "request payload size exceeds",
                "decoded body exceeds \\d+ bytes", "range of input length should be",
                "(?:input|total|prompt) token(?: count)?.*exceed", "exceeds the maximum.*input tokens",
            ).joinToString("|"),
            RegexOption.IGNORE_CASE,
        )
        private val invalidApiKeyReasons = setOf("API_KEY_INVALID", "API_KEY_EXPIRED")
        private val authenticationCodes = setOf(
            "authentication_error", "invalid_api_key", "unauthenticated", "unauthorized",
            "permission_denied", "forbidden", "access_denied",
        )
        private val genericParameterCodes = setOf("invalid_request_error", "invalid_request", "bad_request")
        private val explicitParameterCodes = setOf(
            "unsupported_parameter", "unsupported_value", "invalid_value", "invalid_type", "invalid_json", "model_not_found",
        )
        private const val MAX_RAW_RESPONSE_CHARS = 16_384

        private val explicitParameterMessagePattern = Regex(
            "unsupported|unrecognized|unknown parameter|invalid (?:parameter|value|type|json)|" +
                "not supported|does not support|model.*not found|must be|expected|not allowed",
            RegexOption.IGNORE_CASE,
        )

        fun http(
            status: Int,
            body: String,
            includeParameterDetails: Boolean = false,
            headers: Headers? = null,
        ): AgentModelFailure {
            val error = parseError(body)
            val headerHints = headers?.let { AgentModelRetryHints.fromHeaders(it) }
            authenticationFailure(error)?.let { return it.withUpstream(body, status) }
            if (isContextOverflow(error, status)) return contextOverflow().withUpstream(body, status)
            val permanent = isPermanent(error, body)
            val rateLimited = status == 429 || hasRateLimitSignal(error)
            val transient = status in transientStatus || (status == 400 && isTransient(error))
            val parameterProbe = status == 400 && !transient && !permanent && isUnspecifiedParameterError(error)
            val retryable = status != 401 && status != 403 && !permanent &&
                (transient || parameterProbe) && headerHints?.shouldRetry != false
            val errorHints = AgentModelRetryHints.fromError(error)
            val message = if (permanent) {
                AppStrings.get(
                    R.string.model_err_http_quota,
                    "模型接口额度或计费受限（HTTP %1\$d），请检查服务商账户。",
                    status,
                )
            } else if (status == 400 && includeParameterDetails) {
                ProviderParameterDiagnostics.describe(error)?.let { details ->
                    AppStrings.get(
                        R.string.model_err_http_400_details,
                        "模型请求参数无效（HTTP 400；%1\$s），请检查模型配置。",
                        details,
                    )
                } ?: AppStrings.get(R.string.model_err_http_400, "模型请求参数无效（HTTP 400），请检查模型配置。")
            } else when (status) {
                400 -> AppStrings.get(R.string.model_err_http_400, "模型请求参数无效（HTTP 400），请检查模型配置。")
                401 -> AppStrings.get(R.string.model_err_http_401, "模型接口认证失败（HTTP 401），请检查 API Key。")
                403 -> AppStrings.get(R.string.model_err_http_403, "模型接口拒绝访问（HTTP 403），请检查账户与模型权限。")
                404 -> AppStrings.get(R.string.model_err_http_404, "模型接口或模型不存在（HTTP 404），请检查接口地址与模型名称。")
                429 -> AppStrings.get(R.string.model_err_http_429, "模型接口暂时限流（HTTP 429）。")
                else -> AppStrings.get(R.string.model_err_http_other, "模型接口返回 HTTP %1\$d", status)
            }
            return AgentModelFailure(
                code = "HTTP_$status",
                retryable = retryable,
                message = message,
                retryAfterMs = headerHints?.retryAfterMs ?: errorHints.retryAfterMs,
                parameterProbe = parameterProbe,
                rateLimited = rateLimited,
                allowsParameterRecovery = status == 400 && !permanent && !rateLimited && headerHints?.shouldRetry != false,
                rawResponse = body.take(MAX_RAW_RESPONSE_CHARS),
                httpStatus = status,
            )
        }

        fun stream(error: JSONObject, message: String): AgentModelFailure {
            val raw = error.toString().take(MAX_RAW_RESPONSE_CHARS)
            authenticationFailure(error)?.let { return it.withUpstreamResponse(raw) }
            if (isContextOverflow(error)) return contextOverflow().withUpstreamResponse(raw)
            val permanent = isPermanent(error, error.optString("message"))
            val transient = isTransient(error)
            val parameterProbe = !transient && !permanent && isUnspecifiedParameterError(error)
            return AgentModelFailure(
                code = "PROVIDER_STREAM_ERROR",
                retryable = !permanent && (transient || parameterProbe),
                message = message,
                retryAfterMs = AgentModelRetryHints.fromError(error).retryAfterMs,
                parameterProbe = parameterProbe,
                rateLimited = hasRateLimitSignal(error),
                rawResponse = error.toString().take(MAX_RAW_RESPONSE_CHARS),
            )
        }

        /** An explained wire change uses the same outer budget, not a recursive provider retry. */
        fun parameterRecovery(cause: AgentModelFailure): AgentModelFailure = AgentModelFailure(
            code = "MODEL_PARAMETER_RECOVERY",
            retryable = cause.allowsParameterRecovery,
            message = cause.message.orEmpty(),
            cause = cause,
            retryAfterMs = cause.retryAfterMs,
            rawResponse = cause.upstreamRawResponse,
            httpStatus = cause.upstreamHttpStatus,
        )

        fun incompleteStream(message: String) = AgentModelFailure("STREAM_INCOMPLETE", true, message)

        private fun AgentModelFailure.withUpstream(body: String, status: Int): AgentModelFailure = AgentModelFailure(
            code = code,
            retryable = retryable,
            message = message.orEmpty(),
            cause = cause,
            retryAfterMs = retryAfterMs,
            retryLimit = retryLimit,
            parameterProbe = parameterProbe,
            rateLimited = rateLimited,
            allowsParameterRecovery = allowsParameterRecovery,
            rawResponse = body.take(MAX_RAW_RESPONSE_CHARS),
            httpStatus = status,
        )

        fun transport(failure: Exception): AgentModelFailure? = when (failure) {
            is AgentModelFailure -> failure
            is InterruptedIOException -> AgentModelFailure(
                "MODEL_TIMEOUT", true,
                AppStrings.get(
                    R.string.model_err_timeout,
                    "模型请求等待超时（连接或写入超时，或读取响应等待超过 %1\$d 分钟）。",
                    AgentHttpClient.MODEL_READ_TIMEOUT_MS / 60_000,
                ),
                failure,
            )
            is SSLException, is ProtocolException -> null
            is IOException -> AgentModelFailure(
                "MODEL_CONNECTION_FAILED", true,
                AppStrings.get(
                    R.string.model_err_connection_failed,
                    "模型连接中断或暂时无法建立，请检查网络与服务商状态。",
                ),
                failure,
            )
            else -> null
        }

        private fun parseError(body: String): JSONObject? = try {
            val root = JSONObject(body)
            root.optJSONObject("error") ?: root
        } catch (_: org.json.JSONException) {
            null
        }

        private fun errorCodes(error: JSONObject?): List<String> {
            if (error == null) return emptyList()
            return listOf(
                error.optString("code"), error.optString("type"), error.optString("status"),
                error.optJSONObject("metadata")?.optString("error_type").orEmpty(),
            ).map { it.trim().lowercase(java.util.Locale.ROOT) }.filter { it.isNotEmpty() && it != "null" }
        }

        private fun hasRateLimitSignal(error: JSONObject?): Boolean =
            errorCodes(error).any { it in rateLimitCodes } ||
                rateLimitMessagePattern.containsMatchIn(error?.optString("message").orEmpty())

        private fun isTransient(error: JSONObject?): Boolean {
            val codes = errorCodes(error)
            if (codes.any { it in transientCodes || it.toIntOrNull() in transientStatus } || hasRateLimitSignal(error)) return true
            if (codes.any { it in explicitParameterCodes }) return false
            if (error?.optString("param")?.let { it.isNotBlank() && it != "null" } == true) return false
            return transientMessagePattern.containsMatchIn(error?.optString("message").orEmpty())
        }

        private fun isUnspecifiedParameterError(error: JSONObject?): Boolean {
            if (error == null || error.optString("param").let { it.isNotBlank() && it != "null" }) return false
            val codes = errorCodes(error)
            if (codes.none { it in genericParameterCodes } || codes.any { it !in genericParameterCodes }) return false
            if (error.optJSONArray("details")?.length()?.let { it > 0 } == true) return false
            return !explicitParameterMessagePattern.containsMatchIn(error.optString("message"))
        }

        private fun isContextOverflow(error: JSONObject?, status: Int? = null): Boolean {
            if (status == 413) return true
            if (error == null) return false
            if (errorCodes(error).any { it in overflowCodes }) return true
            // Explicit throttling types and 429 outrank ambiguous "too many tokens" text.
            if (status == 429 || hasRateLimitSignal(error)) return false
            val message = error.optString("message")
            if (message.isBlank() || nonOverflowPattern.containsMatchIn(message)) return false
            return overflowMessagePattern.containsMatchIn(message)
        }

        private fun contextOverflow() = AgentModelFailure(
            "CONTEXT_OVERFLOW", false,
            AppStrings.get(R.string.model_err_context_overflow, "模型上下文超过容量限制。"),
        )

        private fun authenticationFailure(error: JSONObject?): AgentModelFailure? {
            if (error == null) return null
            val details = error.optJSONArray("details")
            val invalidKey = (0 until (details?.length() ?: 0)).any { index ->
                details?.optJSONObject(index)?.optString("reason") in invalidApiKeyReasons
            }
            return if (invalidKey || errorCodes(error).any { it in authenticationCodes }) {
                AgentModelFailure(
                    "PROVIDER_AUTH_FAILED", false,
                    AppStrings.get(R.string.model_err_auth_failed, "模型接口认证失败，请检查 API Key。"),
                )
            } else null
        }

        private fun isPermanent(error: JSONObject?, body: String): Boolean {
            if (errorCodes(error).any { it in permanentCodes }) return true
            if (permanentMessageHints.any { body.contains(it, ignoreCase = true) }) return true
            // A token usage limit per minute is not an account's hard quota.
            return !hasRateLimitSignal(error) &&
                (body.contains("quota exceeded", ignoreCase = true) || body.contains("usage limit", ignoreCase = true))
        }
    }
}
