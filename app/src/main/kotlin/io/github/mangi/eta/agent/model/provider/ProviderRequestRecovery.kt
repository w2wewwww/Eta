package io.github.mangi.eta.agent.model.provider

/** Confirmed wire adjustments live only in this run, never in stored provider settings. */
internal class ProviderRequestRecovery {
    private val adjustments = mutableMapOf<EndpointKind, LinkedHashSet<String>>()

    @Synchronized
    fun snapshot(endpoint: EndpointKind): Set<String> = adjustments[endpoint]?.toSet().orEmpty()

    @Synchronized
    fun accept(endpoint: EndpointKind, adjustment: String): Boolean {
        val applied = adjustments.getOrPut(endpoint) { linkedSetOf() }
        if (applied.size >= MAX_ADJUSTMENTS) return false
        return applied.add(adjustment)
    }

    companion object {
        private const val MAX_ADJUSTMENTS = 4
        const val RESPONSES_REPLAY = "responses.replay"
    }
}
