package io.github.mangi.eta.data.model

/** Single-call wall-clock budgets. Zero disables this budget, not the enclosing run deadline. */
internal data class AgentToolTimeoutSettings(
    val defaultTimeoutSeconds: Int = DEFAULT_TIMEOUT_SECONDS,
    val overrides: Map<String, Int> = emptyMap(),
) {
    fun effectiveSeconds(name: String): Int =
        (overrides[name] ?: recommendedSeconds(name) ?: defaultTimeoutSeconds)
            .coerceIn(MIN_TIMEOUT_SECONDS, MAX_TIMEOUT_SECONDS)

    fun overrideSeconds(name: String): Int? = overrides[name]

    fun withOverride(name: String, seconds: Int?): AgentToolTimeoutSettings = copy(
        overrides = overrides.toMutableMap().apply {
            if (seconds == null) remove(name) else put(name, seconds)
        },
    ).normalized()

    fun normalized(): AgentToolTimeoutSettings = copy(
        defaultTimeoutSeconds = defaultTimeoutSeconds.coerceIn(MIN_TIMEOUT_SECONDS, MAX_TIMEOUT_SECONDS),
        overrides = overrides.filterKeys { it.isNotBlank() && it.length <= 256 }
            .mapValues { (_, value) -> value.coerceIn(MIN_TIMEOUT_SECONDS, MAX_TIMEOUT_SECONDS) },
    )

    companion object {
        const val DEFAULT_TIMEOUT_SECONDS = 120
        const val MIN_TIMEOUT_SECONDS = 0
        const val MAX_TIMEOUT_SECONDS = 86_400

        /** Human input and delegated multi-turn runs must not inherit a short I/O timeout. */
        fun recommendedSeconds(name: String): Int? = when (name) {
            "ask_user", "subagent" -> 0
            "terminal" -> 180
            "terminal_job" -> 600
            "browser_use", "browser_read", "browser_interact", "browser_screenshot",
            "wait_for_text", "wait_for_package" -> 60
            "read_file", "write_file", "edit_file", "stat_file", "list_directory",
            "glob_files", "grep_files", "read_image" -> 30
            "generate_image", "skills_install_from_github" -> 600
            else -> null
        }
    }
}
