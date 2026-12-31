package io.github.mangi.eta.agent.tool

import android.content.SharedPreferences
import io.github.mangi.eta.agent.mcp.McpCatalogTools
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.scheduler.ScheduledTaskToolCatalog
import io.github.mangi.eta.agent.subagent.AgentSubagentToolCatalog
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.data.model.AgentToolTimeoutSettings
import org.json.JSONObject

/** App-local configuration: no Xposed connection is needed to save or apply tool budgets. */
internal object AgentToolTimeouts {
    fun settings(preferences: SharedPreferences? = Prefs.localAgentPreferences()): AgentToolTimeoutSettings =
        decode(runCatching { preferences?.getString(Prefs.Keys.AGENT_TOOL_TIMEOUTS_JSON, null) }.getOrNull())

    fun save(settings: AgentToolTimeoutSettings): Boolean =
        Prefs.localAgentPreferences()?.let { preferences ->
            runCatching {
                preferences.edit().putString(Prefs.Keys.AGENT_TOOL_TIMEOUTS_JSON, encode(settings)).commit()
            }.getOrDefault(false)
        } ?: false

    fun configurableToolNames(): Set<String> = buildSet {
        addAll(AgentToolRequirements.toolNames)
        addAll(AgentSubagentToolCatalog.names)
        addAll(ScheduledTaskToolCatalog.manageNames)
        addAll(ScheduledTaskToolCatalog.selfRunNames)
        add("conversation_history")
        add(McpCatalogTools.SEARCH_TOOL)
        add(McpCatalogTools.CALL_TOOL)
    }

    /** Catalog-mode MCP calls use the target tool's override too, not just the routing meta-tool. */
    fun timeoutSeconds(call: AgentModelClient.ToolCall, settings: AgentToolTimeoutSettings = settings()): Int {
        val target = if (call.name == McpCatalogTools.CALL_TOOL) {
            runCatching { JSONObject(call.argumentsJson).optString("tool") }.getOrNull()
                ?.takeIf { it.startsWith("mcp_") && it.length <= 256 }
        } else null
        val outer = settings.effectiveSeconds(call.name)
        if (target == null) return outer
        val targetBudget = settings.effectiveSeconds(target)
        // An explicitly configured routing cap remains an upper bound for the target.
        return if (settings.overrideSeconds(call.name) != null && outer > 0 && targetBudget > 0) {
            minOf(outer, targetBudget)
        } else if (settings.overrideSeconds(call.name) != null && outer > 0) outer else targetBudget
    }

    fun decode(raw: String?): AgentToolTimeoutSettings = runCatching {
        if (raw.isNullOrBlank()) return@runCatching AgentToolTimeoutSettings()
        val root = JSONObject(raw)
        val default = (root.opt("defaultTimeoutSeconds") as? Number)?.toLong()?.coerceIn(0L, 86_400L)?.toInt()
            ?: AgentToolTimeoutSettings.DEFAULT_TIMEOUT_SECONDS
        val source = root.optJSONObject("overrides") ?: JSONObject()
        val overrides = buildMap {
            source.keys().forEach { name ->
                (source.opt(name) as? Number)?.toLong()?.coerceIn(0L, 86_400L)?.toInt()?.let { put(name, it) }
            }
        }
        AgentToolTimeoutSettings(default, overrides).normalized()
    }.getOrElse { AgentToolTimeoutSettings() }

    fun encode(settings: AgentToolTimeoutSettings): String = settings.normalized().let { normalized ->
        JSONObject().put("defaultTimeoutSeconds", normalized.defaultTimeoutSeconds)
            .put("overrides", JSONObject(normalized.overrides.toSortedMap())).toString()
    }
}
