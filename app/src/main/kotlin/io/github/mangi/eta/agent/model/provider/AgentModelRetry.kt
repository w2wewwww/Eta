package io.github.mangi.eta.agent.model.provider

import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.config.Prefs
import java.util.concurrent.ThreadLocalRandom

/** Only model requests are retried; completed local tools and history are never replayed. */
internal class AgentModelRetry(
    private val maxRetries: Int = MAX_RETRIES,
    private val parameterProbeRetries: Int = Prefs.DEFAULT_MODEL_PARAMETER_PROBE_RETRIES,
    private val parameterProbeBaseDelaySeconds: Int = Prefs.DEFAULT_MODEL_PARAMETER_PROBE_BASE_DELAY_SECONDS,
    private val rateLimitJitterMs: () -> Long = { ThreadLocalRandom.current().nextLong(1_001L) },
    private val waitBeforeRetry: (AgentRunController, Long) -> Unit = { controller, delay ->
        controller.awaitRetryDelay(delay)
    },
) {
    data class Result(val round: Int, val response: ProviderResponse)

    fun complete(
        initialRound: Int,
        request: ProviderRequest,
        provider: AgentProviderClient,
        controller: AgentRunController,
        onEvent: (AgentEvent) -> Unit,
        onProviderEvent: (Int, ProviderEvent) -> Unit,
        discardAttemptReasoning: () -> Unit,
    ): Result {
        var round = initialRound
        var retries = 0
        val limitedRetries = mutableMapOf<String, Int>()
        while (true) {
            controller.throwIfCancelled()
            onEvent(AgentEvent.RoundStarted(round, request.messages.size))
            var hostedToolStarted = false
            var callbackFailed = false
            try {
                val response = provider.complete(request, controller) { event ->
                    if (event is ProviderEvent.HostedToolStarted) hostedToolStarted = true
                    try {
                        onProviderEvent(round, event)
                    } catch (failure: Exception) {
                        callbackFailed = true
                        throw failure
                    }
                }
                return Result(round, response)
            } catch (failure: Exception) {
                controller.throwIfCancelled()
                if (callbackFailed || Thread.currentThread().isInterrupted) throw failure
                val classified = AgentModelFailure.transport(failure) ?: throw failure
                if (hostedToolStarted) throw AgentModelFailure(
                    classified.code, false, classified.message.orEmpty(), classified,
                    rawResponse = classified.upstreamRawResponse,
                    httpStatus = classified.upstreamHttpStatus,
                )
                if (!classified.retryable) throw classified
                val retryLimit = maxRetries.coerceAtLeast(0)
                val limitKey = if (classified.parameterProbe) PARAMETER_PROBE_LIMIT_KEY else classified.code
                val limitedCount = limitedRetries[limitKey] ?: 0
                val failureLimit = when {
                    classified.parameterProbe -> parameterProbeRetries.coerceAtLeast(0)
                    else -> classified.retryLimit
                }
                // Both policies spend the same global budget. The official UI shows global
                // attempts, so the cap must include retries already spent on other failures.
                val effectiveRetryLimit = failureLimit?.let {
                    minOf(retryLimit, retries + (it - limitedCount).coerceAtLeast(0))
                } ?: retryLimit
                val failureLimitReached = failureLimit?.let { limitedCount >= it } == true
                if (retries >= retryLimit || failureLimitReached) {
                    val attempts = retries
                    if (attempts == 0) throw classified
                    throw AgentModelFailure(
                        classified.code, false,
                        "${classified.message} 已重试 $attempts 次仍未恢复，已保留此前完成的工具结果。",
                        classified,
                        rawResponse = classified.upstreamRawResponse,
                        httpStatus = classified.upstreamHttpStatus,
                    )
                }
                retries += 1
                if (failureLimit != null) limitedRetries[limitKey] = limitedCount + 1
                val delayMs = retryDelay(classified, retries, limitedCount + 1)
                onEvent(
                    AgentEvent.ModelRetryScheduled(
                        round = round,
                        attempt = retries,
                        maxAttempts = effectiveRetryLimit,
                        delayMs = delayMs.toInt(),
                        reasonCode = classified.code,
                        upstreamError = classified.upstreamRawResponse.orEmpty(),
                    )
                )
                waitBeforeRetry(controller, delayMs)
                controller.throwIfCancelled()
                // Failed attempts remain visible, but only successful reasoning enters model history.
                discardAttemptReasoning()
                round += 1
            }
        }
    }

    private fun retryDelay(failure: AgentModelFailure, retry: Int, parameterProbeAttempt: Int): Long {
        val delayAttempt = if (failure.parameterProbe) parameterProbeAttempt else retry
        val baseDelayMs = if (failure.parameterProbe) {
            parameterProbeBaseDelaySeconds
                .coerceIn(
                    Prefs.MIN_MODEL_PARAMETER_PROBE_BASE_DELAY_SECONDS,
                    Prefs.MAX_MODEL_PARAMETER_PROBE_BASE_DELAY_SECONDS,
                ) * 1_000L
        } else {
            BASE_DELAY_MS
        }
        val exponential = minOf(baseDelayMs * (1L shl (delayAttempt - 1).coerceIn(0, 4)), MAX_DELAY_MS)
        val hinted = failure.retryAfterMs?.coerceIn(0L, AgentModelRetryHints.MAX_DELAY_MS)
        val rateBackoff = minOf(RATE_LIMIT_BASE_DELAY_MS shl (retry - 1).coerceIn(0, 2), RATE_LIMIT_MAX_DELAY_MS)
        val minimum = maxOf(exponential, hinted ?: if (failure.rateLimited) rateBackoff else 0L)
        val jitter = if (failure.rateLimited) rateLimitJitterMs().coerceIn(0L, 1_000L) else 0L
        return (minimum + jitter).coerceAtMost(AgentModelRetryHints.MAX_DELAY_MS)
    }

    companion object {
        internal const val MAX_RETRIES = Prefs.DEFAULT_MODEL_REQUEST_RETRIES
        private const val BASE_DELAY_MS = 2_000L
        private const val MAX_DELAY_MS = 30_000L
        private const val RATE_LIMIT_BASE_DELAY_MS = 30_000L
        private const val RATE_LIMIT_MAX_DELAY_MS = 120_000L
        private const val PARAMETER_PROBE_LIMIT_KEY = "PARAMETER_PROBE"
    }
}
