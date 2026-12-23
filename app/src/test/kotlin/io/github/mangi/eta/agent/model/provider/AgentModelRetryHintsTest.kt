package io.github.mangi.eta.agent.model.provider

import okhttp3.Headers
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AgentModelRetryHintsTest {
    @Test
    fun retryAfterMsHasPriorityOverSecondsAndRateLimitReset() {
        val hints = AgentModelRetryHints.fromHeaders(
            headers(
                "retry-after-ms" to "1250",
                "Retry-After" to "9",
                "x-ratelimit-remaining-tokens" to "0",
                "x-ratelimit-reset-tokens" to "6m0s",
            ),
        )

        assertEquals(1250L, hints.retryAfterMs)
    }

    @Test
    fun retryAfterNumericValueIsSeconds() {
        val hints = AgentModelRetryHints.fromHeaders(headers("Retry-After" to "2.5"))

        assertEquals(2500L, hints.retryAfterMs)
    }

    @Test
    fun retryAfterRfc1123DateUsesNowMs() {
        val hints = AgentModelRetryHints.fromHeaders(
            headers("Retry-After" to "Thu, 01 Jan 1970 00:00:06 GMT"),
            nowMs = 1_000L,
        )

        assertEquals(5_000L, hints.retryAfterMs)
    }

    @Test
    fun pastRetryAfterDateReturnsZero() {
        val hints = AgentModelRetryHints.fromHeaders(
            headers("Retry-After" to "Thu, 01 Jan 1970 00:00:01 GMT"),
            nowMs = 2_000L,
        )

        assertEquals(0L, hints.retryAfterMs)
    }

    @Test
    fun shouldRetryHeaderParsesTrueFalseAndIgnoresOtherValues() {
        assertEquals(
            true,
            AgentModelRetryHints.fromHeaders(headers("x-should-retry" to "TrUe")).shouldRetry,
        )
        assertEquals(
            false,
            AgentModelRetryHints.fromHeaders(headers("x-should-retry" to "FALSE")).shouldRetry,
        )
        assertNull(
            AgentModelRetryHints.fromHeaders(headers("x-should-retry" to "yes")).shouldRetry,
        )
    }

    @Test
    fun rateLimitResetRequiresNonPositiveRemaining() {
        val hints = AgentModelRetryHints.fromHeaders(
            headers(
                "x-ratelimit-remaining-tokens" to "1",
                "x-ratelimit-reset-tokens" to "2m0s",
            ),
        )

        assertNull(hints.retryAfterMs)
    }

    @Test
    fun rateLimitResetSupportsMixedMinuteSecondUnits() {
        val hints = AgentModelRetryHints.fromHeaders(
            headers(
                "x-ratelimit-remaining-requests" to "0",
                "x-ratelimit-reset-requests" to "2m30s",
            ),
        )

        assertEquals(150_000L, hints.retryAfterMs)
    }

    @Test
    fun rateLimitResetSupportsMillisecondsAndCapsTheDelay() {
        val hints = AgentModelRetryHints.fromHeaders(
            headers(
                "x-ratelimit-remaining-project-tokens" to "-1",
                "x-ratelimit-reset-project-tokens" to "999999ms",
            ),
        )

        assertEquals(AgentModelRetryHints.MAX_DELAY_MS, hints.retryAfterMs)
    }

    @Test
    fun invalidNegativeAndNonFiniteHeaderValuesAreIgnored() {
        val hints = AgentModelRetryHints.fromHeaders(
            headers(
                "retry-after-ms" to "-1",
                "Retry-After" to "NaN",
                "x-ratelimit-remaining-tokens" to "0",
                "x-ratelimit-reset-tokens" to "Infinity",
            ),
        )

        assertNull(hints.retryAfterMs)
    }

    @Test
    fun errorRetryAfterMillisecondsHasPriorityOverSeconds() {
        val hints = AgentModelRetryHints.fromError(
            JSONObject("""{"error":{"retry_after_ms":1250,"retry_after":9}}"""),
        )

        assertEquals(1250L, hints.retryAfterMs)
    }

    @Test
    fun errorMetadataSupportsCamelCaseMillisecondsAndSeconds() {
        val milliseconds = AgentModelRetryHints.fromError(
            JSONObject("""{"metadata":{"retryAfterMs":"2500"}}"""),
        )
        val seconds = AgentModelRetryHints.fromError(
            JSONObject("""{"error":{"metadata":{"retryAfter":2}}}"""),
        )

        assertEquals(2500L, milliseconds.retryAfterMs)
        assertEquals(2_000L, seconds.retryAfterMs)
    }

    @Test
    fun errorMessageParsesOnlyExplicitRetryPhrases() {
        val seconds = AgentModelRetryHints.fromError(JSONObject("""{"message":"retry after 3 seconds"}"""))
        val milliseconds = AgentModelRetryHints.fromError(JSONObject("""{"message":"try again in 450 ms"}"""))
        val generic = AgentModelRetryHints.fromError(JSONObject("""{"message":"please wait 10 seconds"}"""))

        assertEquals(3_000L, seconds.retryAfterMs)
        assertEquals(450L, milliseconds.retryAfterMs)
        assertNull(generic.retryAfterMs)
    }

    @Test
    fun errorDelaysRejectNegativeValuesAndCapHugeValues() {
        val negative = AgentModelRetryHints.fromError(JSONObject("""{"retry_after_ms":-4}"""))
        val huge = AgentModelRetryHints.fromError(JSONObject("""{"retry_after_ms":"1e1000"}"""))

        assertNull(negative.retryAfterMs)
        assertEquals(AgentModelRetryHints.MAX_DELAY_MS, huge.retryAfterMs)
    }

    @Test
    fun invalidDurationIsRejectedEvenWhenItsPrefixWouldExceedTheCap() {
        assertNull(AgentModelRetryHints.fromHeaders(headers(
            "x-ratelimit-remaining-tokens" to "0", "x-ratelimit-reset-tokens" to "99m garbage",
        )).retryAfterMs)
    }

    @Test
    fun nullErrorProducesEmptyHints() {
        assertEquals(AgentModelRetryHints.Hints(), AgentModelRetryHints.fromError(null))
    }

    private fun headers(vararg values: Pair<String, String>): Headers = Headers.Builder()
        .apply { values.forEach { (name, value) -> add(name, value) } }
        .build()
}
