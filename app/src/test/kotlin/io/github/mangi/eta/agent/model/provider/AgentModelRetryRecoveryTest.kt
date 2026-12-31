package io.github.mangi.eta.agent.model.provider

import io.github.mangi.eta.agent.model.AgentMessage
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentModelRetryRecoveryTest {
    @Test
    fun ambiguous400UsesConfiguredProbeRetriesWithBackoff() {
        var calls = 0
        val delays = mutableListOf<Long>()
        val events = mutableListOf<AgentEvent>()
        val retry = AgentModelRetry(
            maxRetries = 10,
            parameterProbeRetries = 3,
            parameterProbeBaseDelaySeconds = 3,
            rateLimitJitterMs = { 0 },
        ) { _, delay -> delays += delay }
        val result = complete(retry, provider {
            if (calls++ == 0) throw ambiguous400()
            response()
        }, events = events)
        assertEquals(2, calls)
        assertEquals(2, result.round)
        assertEquals(1, events.filterIsInstance<AgentEvent.ModelRetryScheduled>().size)
        assertEquals(listOf(3_000L), delays)
        calls = 0
        delays.clear()
        val failure = assertThrows(AgentModelFailure::class.java) {
            complete(retry, provider { calls++; throw ambiguous400() })
        }
        assertEquals(4, calls)
        assertEquals(listOf(3_000L, 6_000L, 12_000L), delays)
        assertFalse(failure.retryable)
        assertTrue(failure.message.orEmpty().contains("已重试 3 次"))
    }

    @Test
    fun configurableProbeBackoffIsCappedAtThirtySeconds() {
        var calls = 0
        val delays = mutableListOf<Long>()
        val retry = AgentModelRetry(
            maxRetries = 10,
            parameterProbeRetries = 5,
            parameterProbeBaseDelaySeconds = 10,
        ) { _, delay -> delays += delay }
        assertThrows(AgentModelFailure::class.java) {
            complete(retry, provider { calls++; throw ambiguous400() })
        }
        assertEquals(6, calls)
        assertEquals(listOf(10_000L, 20_000L, 30_000L, 30_000L, 30_000L), delays)
    }

    @Test
    fun probesStillRespectDisabledProbeRetriesAndTheTotalConfiguredBudget() {
        var calls = 0
        val retry = AgentModelRetry(maxRetries = 10, parameterProbeRetries = 0) { _, _ -> error("must not wait") }
        assertThrows(AgentModelFailure::class.java) { complete(retry, provider { calls++; throw ambiguous400() }) }
        assertEquals(1, calls)
        calls = 0
        val oneRetry = AgentModelRetry(maxRetries = 1, parameterProbeRetries = 3) { _, _ -> }
        assertThrows(AgentModelFailure::class.java) {
            complete(oneRetry, provider {
                if (calls++ == 0) throw AgentModelFailure.http(503, "")
                throw ambiguous400()
            })
        }
        assertEquals(2, calls)
    }

    @Test
    fun aProbeAfterTransientFailuresUsesTheConfiguredProbeCap() {
        var calls = 0
        val retry = AgentModelRetry(maxRetries = 4) { _, _ -> }
        val result = complete(retry, provider {
            when (calls++) {
                0 -> throw AgentModelFailure.http(503, "")
                1 -> throw ambiguous400()
                else -> response()
            }
        })
        assertEquals(3, calls)
        assertEquals(3, result.round)
    }

    @Test
    fun rateLimitWaitUsesTheServerHintOrALongerDefaultBackoff() {
        var calls = 0
        val delays = mutableListOf<Long>()
        val retry = AgentModelRetry(maxRetries = 3, rateLimitJitterMs = { 0 }) { _, delay -> delays += delay }
        complete(retry, provider {
            when (calls++) {
                0 -> throw AgentModelFailure.http(429, "", headers = okhttp3.Headers.Builder().add("Retry-After", "56").build())
                1 -> throw AgentModelFailure.stream(JSONObject().put("type", "too_many_requests"), "limit")
                else -> response()
            }
        })
        assertEquals(listOf(56_000L, 60_000L), delays)
        assertEquals(3, calls)
    }

    @Test
    fun confirmedAdjustmentsSurviveALaterTransientFailureAndCopiesButAreRunLocal() {
        val request = request()
        var calls = 0
        val retry = AgentModelRetry(maxRetries = 3) { _, _ -> }
        complete(retry, provider { current ->
            assertSame(request.recovery, current.recovery)
            when (calls++) {
                0 -> {
                    assertTrue(current.recovery.accept(EndpointKind.CHAT_COMPLETIONS, "stream_options"))
                    throw AgentModelFailure.parameterRecovery(AgentModelFailure.http(400, ""))
                }
                1 -> {
                    assertEquals(setOf("stream_options"), current.recovery.snapshot(EndpointKind.CHAT_COMPLETIONS))
                    throw AgentModelFailure.http(503, "")
                }
                else -> response()
            }
        }, request = request)
        assertEquals(setOf("stream_options"), request.copy(messages = emptyList()).recovery.snapshot(EndpointKind.CHAT_COMPLETIONS))
        assertTrue(request().recovery.snapshot(EndpointKind.CHAT_COMPLETIONS).isEmpty())
    }

    @Test
    fun adjustmentSnapshotsAreIsolatedAndNewTransformationsAreBounded() {
        val recovery = ProviderRequestRecovery()
        for (index in 0..3) assertTrue(recovery.accept(EndpointKind.CHAT_COMPLETIONS, "field_$index"))
        val snapshot = recovery.snapshot(EndpointKind.CHAT_COMPLETIONS)
        assertFalse(recovery.accept(EndpointKind.CHAT_COMPLETIONS, "field_4"))
        assertFalse(recovery.accept(EndpointKind.CHAT_COMPLETIONS, "field_0"))
        assertTrue(recovery.snapshot(EndpointKind.RESPONSES).isEmpty())
        assertEquals(4, snapshot.size)
    }

    @Test
    fun mixedTransientAndProbeFailuresReportOneConsistentAttemptBudget() {
        var calls = 0
        val events = mutableListOf<AgentEvent>()
        val retry = AgentModelRetry(maxRetries = 10, parameterProbeRetries = 3) { _, _ -> }
        val failure = assertThrows(AgentModelFailure::class.java) {
            complete(retry, provider {
                when (calls++) {
                    0, 1 -> throw AgentModelFailure.http(503, "temporary")
                    else -> throw ambiguous400()
                }
            }, events = events)
        }
        assertEquals(6, calls)
        val retries = events.filterIsInstance<AgentEvent.ModelRetryScheduled>()
        assertEquals(listOf(1, 2, 3, 4, 5), retries.map { it.attempt })
        assertEquals(listOf(10, 10, 5, 5, 5), retries.map { it.maxAttempts })
        assertTrue(retries.all { it.attempt <= it.maxAttempts })
        assertTrue(failure.message.orEmpty().contains("已重试 5 次"))
        assertFalse(failure.message.orEmpty().contains("上游原始错误"))
        assertTrue(failure.upstreamRawResponse.orEmpty().contains("invalid_request_error"))
    }

    @Test
    fun rawErrorsAreDiagnosticDataNotPartOfRetryEventLabelsOrLogs() {
        var calls = 0
        val raw = """{"error":{"message":"diagnostic-only-body"}}"""
        val events = mutableListOf<AgentEvent>()
        complete(AgentModelRetry(maxRetries = 2) { _, _ -> }, provider {
            if (calls++ == 0) throw AgentModelFailure.http(503, raw)
            response()
        }, events = events)
        val retry = events.filterIsInstance<AgentEvent.ModelRetryScheduled>().single()
        assertEquals(raw, retry.upstreamError)
        assertFalse(retry.displayMessage.contains("diagnostic-only-body"))
        assertFalse(retry.toLogLine().contains("diagnostic-only-body"))
        assertEquals(2, calls)
    }

    private fun ambiguous400() = AgentModelFailure.http(400, """{"error":{"type":"invalid_request_error"}}""", true)
    private fun response() = ProviderResponse(AgentMessage.assistant(content = "recovered", rawStopReason = "stop"))
    private fun request() = ProviderRequest(
        AgentModelClient.ModelConfig(baseUrl = "https://example.invalid", apiKey = "fixture", model = "fixture", systemPrompt = ""),
        emptyList(),
    )
    private fun complete(
        retry: AgentModelRetry,
        provider: AgentProviderClient,
        request: ProviderRequest = request(),
        events: MutableList<AgentEvent> = mutableListOf(),
    ) = retry.complete(1, request, provider, AgentRunController(), events::add, { _, _ -> }, {})
    private fun provider(action: (ProviderRequest) -> ProviderResponse) = object : AgentProviderClient {
        override val id = "fixture"
        override val capabilities = ProviderCapabilities(EndpointKind.CHAT_COMPLETIONS)
        override fun complete(request: ProviderRequest, runController: AgentRunController, onEvent: (ProviderEvent) -> Unit) = action(request)
    }
}
