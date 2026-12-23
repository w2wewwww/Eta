package io.github.mangi.eta.agent.model.provider

import okhttp3.Headers
import org.json.JSONObject
import java.math.BigDecimal
import java.math.BigInteger
import java.time.DateTimeException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

internal object AgentModelRetryHints {
    const val MAX_DELAY_MS = 300_000L

    data class Hints(
        val retryAfterMs: Long? = null,
        val shouldRetry: Boolean? = null,
    )

    fun fromHeaders(headers: Headers, nowMs: Long = System.currentTimeMillis()): Hints {
        val retryAfterMs = parseScaledDelay(headers.get("retry-after-ms"), ONE)
            ?: parseRetryAfter(headers.get("retry-after"), nowMs)
            ?: parseRateLimitReset(headers)
        return Hints(
            retryAfterMs = retryAfterMs,
            shouldRetry = parseBoolean(headers.get("x-should-retry")),
        )
    }

    fun fromError(error: JSONObject?): Hints {
        if (error == null) return Hints()

        val objects = error.optJSONObject("error")?.let { nested ->
            listOf(nested, error)
        } ?: listOf(error)
        val metadata = objects.mapNotNull { it.optJSONObject("metadata") }
        val containers = objects + metadata

        val retryAfterMs = firstJsonDelay(
            containers,
            names = listOf("retry_after_ms", "retryAfterMs"),
            multiplier = ONE,
        ) ?: firstJsonDelay(
            containers,
            names = listOf("retry_after", "retryAfter"),
            multiplier = THOUSAND,
        ) ?: containers.asSequence()
            .mapNotNull { it.opt("message") as? String }
            .mapNotNull(::parseMessageDelay)
            .firstOrNull()

        return Hints(retryAfterMs = retryAfterMs)
    }

    private fun firstJsonDelay(
        containers: List<JSONObject>,
        names: List<String>,
        multiplier: BigDecimal,
    ): Long? {
        for (container in containers) {
            for (name in names) {
                val delay = parseScaledDelay(container.opt(name), multiplier)
                if (delay != null) return delay
            }
        }
        return null
    }

    private fun parseRetryAfter(value: String?, nowMs: Long): Long? {
        parseScaledDelay(value, THOUSAND)?.let { return it }
        val dateMs = parseHttpDate(value) ?: return null
        val deltaMs = BigInteger.valueOf(dateMs).subtract(BigInteger.valueOf(nowMs))
        if (deltaMs.signum() <= 0) return 0L
        return cappedMilliseconds(BigDecimal(deltaMs))
    }

    private fun parseRateLimitReset(headers: Headers): Long? {
        var longest: Long? = null
        for (bucket in RATE_LIMIT_BUCKETS) {
            val remaining = parseDecimal(headers.get("x-ratelimit-remaining-$bucket")) ?: continue
            if (remaining.signum() > 0) continue
            val reset = parseResetDuration(headers.get("x-ratelimit-reset-$bucket")) ?: continue
            if (longest == null || reset > longest) longest = reset
        }
        return longest
    }

    private fun parseResetDuration(value: String?): Long? {
        val text = value?.trim().orEmpty()
        if (text.isEmpty()) return null

        var position = 0
        var found = false
        var total = BigDecimal.ZERO
        while (position < text.length) {
            while (position < text.length && text[position].isWhitespace()) position++
            if (position == text.length) break
            val match = DURATION_PART.find(text, position) ?: return null
            if (match.range.first != position) return null
            found = true
            val amount = parseDecimal(match.groupValues[1]) ?: return null
            val multiplier = when (match.groupValues[2].lowercase(Locale.US)) {
                "ms" -> ONE
                "s" -> THOUSAND
                "m" -> SIXTY_THOUSAND
                else -> return null
            }
            total = try {
                total.add(amount.multiply(multiplier))
            } catch (_: ArithmeticException) {
                return MAX_DELAY_MS
            }
            if (total.compareTo(MAX_DELAY_DECIMAL) > 0) total = MAX_DELAY_DECIMAL
            position = match.range.last + 1
        }
        return if (found) cappedMilliseconds(total) else null
    }

    private fun parseMessageDelay(message: String): Long? {
        MESSAGE_SECONDS.find(message)?.groupValues?.getOrNull(1)?.let { seconds ->
            parseScaledDelay(seconds, THOUSAND)?.let { return it }
        }
        MESSAGE_MILLISECONDS.find(message)?.groupValues?.getOrNull(1)?.let { milliseconds ->
            parseScaledDelay(milliseconds, ONE)?.let { return it }
        }
        return null
    }

    private fun parseHttpDate(value: String?): Long? {
        val text = value?.trim().orEmpty()
        if (text.isEmpty()) return null
        return try {
            ZonedDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME)
                .toInstant()
                .toEpochMilli()
        } catch (_: DateTimeException) {
            null
        } catch (_: ArithmeticException) {
            null
        }
    }

    private fun parseScaledDelay(value: Any?, multiplier: BigDecimal): Long? {
        val number = parseDecimal(value) ?: return null
        if (number.signum() < 0) return null
        return try {
            cappedMilliseconds(number.multiply(multiplier))
        } catch (_: ArithmeticException) {
            MAX_DELAY_MS
        }
    }

    private fun parseDecimal(value: Any?): BigDecimal? {
        if (value == null || value == JSONObject.NULL) return null
        val text = when (value) {
            is Number, is String -> value.toString().trim()
            else -> return null
        }
        if (text.isEmpty()) return null
        return try {
            BigDecimal(text)
        } catch (_: NumberFormatException) {
            null
        } catch (_: ArithmeticException) {
            null
        }
    }

    private fun cappedMilliseconds(value: BigDecimal): Long? {
        if (value.signum() < 0) return null
        if (value.compareTo(MAX_DELAY_DECIMAL) >= 0) return MAX_DELAY_MS
        return try {
            value.setScale(0, java.math.RoundingMode.CEILING).longValueExact()
        } catch (_: ArithmeticException) {
            MAX_DELAY_MS
        }
    }

    private fun parseBoolean(value: String?): Boolean? = when (value?.trim()?.lowercase(Locale.US)) {
        "true" -> true
        "false" -> false
        else -> null
    }

    private const val THOUSAND_VALUE = 1_000L
    private val ONE = BigDecimal.ONE
    private val THOUSAND = BigDecimal.valueOf(THOUSAND_VALUE)
    private val SIXTY_THOUSAND = BigDecimal.valueOf(60_000L)
    private val MAX_DELAY_DECIMAL = BigDecimal.valueOf(MAX_DELAY_MS)

    private val DURATION_PART = Regex(
        "([0-9]+(?:\\.[0-9]+)?)[ \\t]*(ms|[sm])",
        RegexOption.IGNORE_CASE,
    )
    private val MESSAGE_SECONDS = Regex(
        "\\bretry\\s+after\\s+([0-9]+(?:\\.[0-9]+)?)\\s+seconds?\\b",
        RegexOption.IGNORE_CASE,
    )
    private val MESSAGE_MILLISECONDS = Regex(
        "\\btry\\s+again\\s+in\\s+([0-9]+(?:\\.[0-9]+)?)\\s+ms\\b",
        RegexOption.IGNORE_CASE,
    )
    private val RATE_LIMIT_BUCKETS = listOf("tokens", "requests", "project-tokens")
}
