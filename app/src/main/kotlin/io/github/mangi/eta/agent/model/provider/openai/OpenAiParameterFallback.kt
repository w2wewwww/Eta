package io.github.mangi.eta.agent.model.provider.openai

import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/**
 * Narrow, stateless transforms for retrying an OpenAI request after an explicit
 * optional-parameter rejection.
 */
internal object OpenAiParameterFallback {
    private const val INCLUDE_ADJUSTMENT = "include.reasoning.encrypted_content"
    private const val TOOLS_ADJUSTMENT = "tools.strict"

    private val DIRECT_PARAMETERS = setOf(
        "stream_options",
        "prompt_cache_key",
        "prompt_cache_retention",
        "parallel_tool_calls",
        "reasoning.summary",
    )

    private val ACCEPTED_ERROR_CODES = setOf(
        "invalid_request_error",
        "unsupported_parameter",
        "unsupported_value",
        "invalid_type",
    )

    private val INCLUDE_PARAMETER = Regex(
        "^include(?:\\[\\d+])?(?:\\.reasoning\\.encrypted_content)?$",
    )
    private val INCLUDE_INDEX_PARAMETER = Regex("^include\\[(\\d+)](?:\\.reasoning\\.encrypted_content)?$")
    private val TOOL_STRICT_PARAMETER = Regex("^tools\\[(\\d+)](?:\\.function)?\\.strict$")
    private val MESSAGE_TOOL_STRICT_PARAMETER = Regex(
        "(?<![A-Za-z0-9_])tools\\[(\\d+)](?:\\.function)?\\.strict(?![A-Za-z0-9_.])",
        RegexOption.IGNORE_CASE,
    )

    /**
     * Returns the one safe adjustment described by an explicit parameter error,
     * or null when the response is not specific enough to change the request.
     */
    fun rejectedAdjustment(body: String, wire: JSONObject): String? {
        val error = parseError(body) ?: return null
        val code = normalizedString(error.opt("code"))
        val type = normalizedString(error.opt("type"))
        val message = stringValue(error.opt("message")).orEmpty()

        if (isHardFailureCode(code) || isHardFailureCode(type) || isHardFailureMessage(message)) {
            return null
        }

        val rawParam = error.opt("param")
        val hasParam = rawParam != null && rawParam !== JSONObject.NULL &&
            (rawParam as? String)?.trim()?.isNotEmpty() == true
        if (rawParam != null && rawParam !== JSONObject.NULL && rawParam !is String) {
            return null
        }

        val adjustmentFromParam = if (hasParam) {
            candidateForParameter((rawParam as String).trim(), wire)
                ?: return null
        } else {
            null
        }

        val messageHasUnsupported = message.lowercase(Locale.ROOT).contains("unsupported")
        val adjustment = if (hasParam) {
            adjustmentFromParam
        } else {
            if (!messageHasUnsupported) return null
            candidateFromMessage(message, wire) ?: return null
        }

        val recognizedCode = code in ACCEPTED_ERROR_CODES || type in ACCEPTED_ERROR_CODES
        if (recognizedCode) {
            // A recognized code still needs an explicit param, unless the
            // message itself names the parameter and says it is unsupported.
            if (!hasParam && !messageHasUnsupported) return null
            return adjustment
        }

        // The message form is intentionally stricter than a generic invalid
        // request: it must literally say "unsupported" and name a known field.
        if (messageHasUnsupported) return adjustment
        return null
    }

    /** Applies only known adjustments. Each operation is safe to repeat. */
    fun apply(wire: JSONObject, adjustments: Set<String>) {
        for (adjustment in adjustments) {
            when {
                adjustment == INCLUDE_ADJUSTMENT -> removeEncryptedContentInclude(wire)
                adjustment == TOOLS_ADJUSTMENT -> removeToolStrict(wire)
                adjustment == "reasoning.summary" -> {
                    wire.optJSONObject("reasoning")?.remove("summary")
                }
                adjustment in DIRECT_PARAMETERS -> wire.remove(adjustment)
            }
        }
    }

    private fun parseError(body: String): JSONObject? {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val nested = root.opt("error")
        return nested as? JSONObject ?: root
    }

    private fun stringValue(value: Any?): String? = value as? String

    private fun normalizedString(value: Any?): String =
        stringValue(value)?.trim()?.lowercase(Locale.ROOT).orEmpty()

    private fun candidateForParameter(param: String, wire: JSONObject): String? {
        if (param == "stream_options.include_usage") {
            return if (hasParameterInWire("stream_options", wire)) "stream_options" else null
        }
        if (param in DIRECT_PARAMETERS) {
            return if (hasParameterInWire(param, wire)) param else null
        }

        if (param == "reasoning.encrypted_content" || INCLUDE_PARAMETER.matches(param)) {
            val indexed = INCLUDE_INDEX_PARAMETER.matchEntire(param)
            return if (includeTargetExists(wire, indexed?.groupValues?.get(1)?.toIntOrNull())) {
                INCLUDE_ADJUSTMENT
            } else {
                null
            }
        }

        val toolMatch = TOOL_STRICT_PARAMETER.matchEntire(param) ?: return null
        val index = toolMatch.groupValues[1].toIntOrNull() ?: return null
        val nestedFunction = param.contains(".function.strict")
        return if (toolStrictExists(wire, index, nestedFunction)) TOOLS_ADJUSTMENT else null
    }

    private fun candidateFromMessage(message: String, wire: JSONObject): String? {
        val normalized = message.lowercase(Locale.ROOT)
        val candidates = linkedSetOf<String>()

        for (parameter in DIRECT_PARAMETERS) {
            if (containsPath(normalized, parameter) && hasParameterInWire(parameter, wire)) {
                candidates += parameter
            }
        }

        if (containsPath(normalized, "reasoning.encrypted_content") && includeTargetExists(wire, null)) {
            candidates += INCLUDE_ADJUSTMENT
        }
        val includeIndexMatches = Regex(
            "(?<![A-Za-z0-9_])include\\[(\\d+)](?:\\.reasoning\\.encrypted_content)?(?![A-Za-z0-9_.])",
        ).findAll(normalized)
        for (match in includeIndexMatches) {
            val index = match.groupValues[1].toIntOrNull() ?: continue
            if (includeTargetExists(wire, index)) candidates += INCLUDE_ADJUSTMENT
        }
        val hasIndexedIncludeReference = Regex(
            "(?<![A-Za-z0-9_])include\\[\\d+](?:\\.reasoning\\.encrypted_content)?(?![A-Za-z0-9_.])",
        ).containsMatchIn(normalized)
        if (!hasIndexedIncludeReference && containsPath(normalized, "include") && includeTargetExists(wire, null)) {
            candidates += INCLUDE_ADJUSTMENT
        }

        for (match in MESSAGE_TOOL_STRICT_PARAMETER.findAll(normalized)) {
            val index = match.groupValues[1].toIntOrNull() ?: continue
            val path = match.value
            val nestedFunction = path.contains(".function.strict")
            if (toolStrictExists(wire, index, nestedFunction)) candidates += TOOLS_ADJUSTMENT
        }

        return candidates.singleOrNull()
    }

    private fun containsPath(text: String, path: String): Boolean {
        val pattern = Regex(
            "(?<![A-Za-z0-9_.])${Regex.escape(path)}(?![A-Za-z0-9_.])",
        )
        return pattern.containsMatchIn(text)
    }

    private fun hasParameterInWire(param: String, wire: JSONObject): Boolean {
        if (param == "reasoning.summary") {
            return wire.optJSONObject("reasoning")?.has("summary") == true
        }
        return wire.has(param)
    }

    private fun includeTargetExists(wire: JSONObject, index: Int?): Boolean {
        val include = wire.optJSONArray("include") ?: return false
        if (index != null) {
            if (index < 0 || index >= include.length()) return false
            return include.opt(index) == "reasoning.encrypted_content"
        }
        return includeContainsTarget(include)
    }

    private fun includeContainsTarget(include: JSONArray): Boolean {
        for (index in 0 until include.length()) {
            if (include.opt(index) == "reasoning.encrypted_content") return true
        }
        return false
    }

    private fun toolStrictExists(wire: JSONObject, index: Int, nestedFunction: Boolean): Boolean {
        val tools = wire.optJSONArray("tools") ?: return false
        if (index < 0 || index >= tools.length()) return false
        val tool = tools.optJSONObject(index) ?: return false
        return if (nestedFunction) {
            tool.optJSONObject("function")?.has("strict") == true
        } else {
            tool.has("strict")
        }
    }

    private fun removeEncryptedContentInclude(wire: JSONObject) {
        val include = wire.optJSONArray("include") ?: return
        for (index in include.length() - 1 downTo 0) {
            if (include.opt(index) == "reasoning.encrypted_content") {
                include.remove(index)
            }
        }
        if (include.length() == 0) wire.remove("include")
    }

    private fun removeToolStrict(wire: JSONObject) {
        val tools = wire.optJSONArray("tools") ?: return
        for (index in 0 until tools.length()) {
            val tool = tools.optJSONObject(index) ?: continue
            tool.remove("strict")
            tool.optJSONObject("function")?.remove("strict")
        }
    }

    private fun isHardFailureCode(value: String): Boolean {
        if (value.isEmpty()) return false
        return listOf(
            "quota",
            "usage_limit",
            "usagelimiterror",
            "subscription_sharing",
            "too_many_requests",
            "rate_limit",
            "ratelimit",
            "auth",
            "authentication",
            "authorization",
            "unauthorized",
            "forbidden",
            "permission",
            "context",
            "token_limit",
            "billing",
        ).any(value::contains)
    }

    private fun isHardFailureMessage(value: String): Boolean {
        val normalized = value.lowercase(Locale.ROOT)
        return listOf(
            "quota",
            "rate limit",
            "rate_limit",
            "ratelimit",
            "too many request",
            "auth",
            "authentication",
            "authorization",
            "unauthorized",
            "forbidden",
            "api key",
            "apikey",
            "credential",
            "permission denied",
            "access denied",
            "context length",
            "context window",
            "maximum context",
            "max context",
            "context_limit",
            "context limit",
            "token limit",
            "too many tokens",
            "billing",
            "credit",
        ).any(normalized::contains)
    }
}
