package io.github.mangi.eta.agent.model.provider

import okhttp3.Headers
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentModelFailureRecoveryTest {
    @Test
    fun ambiguousOpenAi400GetsOnlyOneProbeWithoutEchoingTheBody() {
        val failure = AgentModelFailure.http(
            400, """{"error":{"type":"invalid_request_error","message":"private fixture"}}""",
            includeParameterDetails = true,
        )
        assertTrue(failure.retryable)
        assertEquals(1, failure.retryLimit)
        assertFalse(failure.message.orEmpty().contains("private fixture"))
        assertFalse(AgentModelFailure.http(400, "").retryable)
        assertTrue(AgentModelFailure.http(400, """{"error":{"code":"null","param":null,"type":"invalid_request_error"}}""").retryable)
    }

    @Test
    fun explicitParameterModelAndJsonErrorsAreNotIdenticalRequestProbes() {
        for (body in listOf(
            """{"error":{"type":"invalid_request_error","param":"reasoning.effort"}}""",
            """{"error":{"type":"invalid_request_error","code":"unsupported_value"}}""",
            """{"error":{"type":"invalid_request_error","message":"Unsupported parameter: tools"}}""",
            """{"error":{"type":"invalid_request_error","code":"model_not_found"}}""",
            """{"error":{"type":"invalid_request_error","code":"invalid_json"}}""",
            """{"error":{"type":"invalid_request_error","code":"unsupported_value","message":"Unsupported value; please retry your request"}}""",
            """{"error":{"type":"invalid_request_error","param":"tools","message":"Please retry your request"}}""",
            """{"error":{"status":"INVALID_ARGUMENT","details":[{"fieldViolations":[{"field":"input"}]}]}}""",
        )) {
            assertFalse(body, AgentModelFailure.http(400, body, includeParameterDetails = true).retryable)
        }
    }

    @Test
    fun gateway400UsesTheSameTransientClassificationAsSse() {
        for (error in listOf(
            JSONObject().put("type", "too_many_requests"),
            JSONObject().put("type", "invalid_request_error").put("message", "Token rate limit exceeded"),
            JSONObject().put("metadata", JSONObject().put("error_type", "SERVICE_UNAVAILABLE")),
        )) {
            val http = AgentModelFailure.http(400, JSONObject().put("error", error).toString(), true)
            assertTrue(http.retryable)
            assertNull(http.retryLimit)
            assertTrue(AgentModelFailure.stream(error, "temporary").retryable)
        }
    }

    @Test
    fun tokenRateLimitsDoNotBecomeContextOverflowOrHardQuota() {
        for (message in listOf(
            "Too many tokens, please wait before trying again.",
            "Token usage limit reached per minute",
            "Your requests to gpt-6.1-sol in australiaeast have exceeded token rate limit.",
        )) {
            val error = JSONObject().put("type", "too_many_requests").put("message", message)
            val stream = AgentModelFailure.stream(error, message)
            assertEquals("PROVIDER_STREAM_ERROR", stream.code)
            assertTrue(stream.retryable)
            assertTrue(stream.rateLimited)
            assertTrue(AgentModelFailure.http(429, JSONObject().put("error", error).toString()).retryable)
        }
        val statusOnly = AgentModelFailure.http(429, """{"error":{"message":"Too many tokens"}}""")
        assertTrue(statusOnly.retryable)
        assertEquals("HTTP_429", statusOnly.code)
    }

    @Test
    fun explicitOverflowHardQuotaAndAuthenticationStillWin() {
        for (code in listOf("insufficient_quota", "FreeUsageLimitError", "usage_limit_reached")) {
            val error = JSONObject().put("code", code).put("type", "too_many_requests")
            assertFalse(AgentModelFailure.stream(error, "rate limit").retryable)
            assertFalse(AgentModelFailure.http(429, JSONObject().put("error", error).toString()).retryable)
        }
        val overflow = JSONObject().put("code", "context_length_exceeded").put("type", "too_many_requests")
        assertEquals("CONTEXT_OVERFLOW", AgentModelFailure.stream(overflow, "overflow").code)
        for (status in listOf(401, 403)) {
            assertFalse(AgentModelFailure.http(status, """{"error":{"type":"server_error"}}""").retryable)
        }
        assertFalse(AgentModelFailure.stream(JSONObject().put("type", "authentication_error"), "auth").retryable)
        assertEquals("CONTEXT_OVERFLOW", AgentModelFailure.http(413, "").code)
    }

    @Test
    fun retryHeadersAndMetadataAreCarriedWithoutPromotingHardErrors() {
        val headers = Headers.Builder().add("Retry-After", "56").build()
        val failure = AgentModelFailure.http(429, "", headers = headers)
        assertEquals(56_000L, failure.retryAfterMs)
        val stream = AgentModelFailure.stream(
            JSONObject().put("type", "too_many_requests").put("metadata", JSONObject().put("retry_after_ms", 61_000)),
            "rate limit",
        )
        assertEquals(61_000L, stream.retryAfterMs)
        val veto = AgentModelRetryHints.Hints(30_000, false)
        assertFalse(stream.withRetryHints(veto).retryable)
        val permanent = AgentModelFailure.http(401, "").withRetryHints(AgentModelRetryHints.Hints(30_000, true))
        assertFalse(permanent.retryable)
        assertFalse(AgentModelFailure.http(429, "", headers = Headers.Builder().add("x-should-retry", "false").build()).retryable)
    }

    @Test
    fun parameterRepairCannotOverrideHardQuotaHiddenInMetadataOrMessages() {
        for (body in listOf(
            """{"error":{"type":"invalid_request_error","param":"stream_options","metadata":{"error_type":"FreeUsageLimitError"}}}""",
            """{"error":{"type":"invalid_request_error","param":"stream_options","message":"out of budget"}}""",
            """{"error":{"type":"invalid_request_error","param":"stream_options","message":"available balance is too low"}}""",
        )) {
            val failure = AgentModelFailure.http(400, body)
            assertFalse(failure.allowsParameterRecovery)
            assertFalse(AgentModelFailure.parameterRecovery(failure).retryable)
        }
        val optional = AgentModelFailure.http(400, """{"error":{"type":"invalid_request_error","param":"stream_options"}}""")
        assertTrue(optional.allowsParameterRecovery)
        assertTrue(AgentModelFailure.parameterRecovery(optional).retryable)
    }

    @Test
    fun ambiguousSseParameterErrorsUseTheSameOneProbeLimit() {
        val failure = AgentModelFailure.stream(JSONObject().put("type", "invalid_request_error"), "invalid request")
        assertTrue(failure.retryable)
        assertEquals(1, failure.retryLimit)
        assertFalse(AgentModelFailure.stream(
            JSONObject().put("type", "invalid_request_error").put("param", "model"), "bad model",
        ).retryable)
    }
}
