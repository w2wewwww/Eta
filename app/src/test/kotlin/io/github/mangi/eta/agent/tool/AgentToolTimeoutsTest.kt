package io.github.mangi.eta.agent.tool

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.data.model.AgentToolTimeoutSettings
import org.junit.Assert.assertEquals
import org.junit.Test

class AgentToolTimeoutsTest {
    @Test fun missingCorruptAndWrongTypedSettingsUseDefaults() {
        assertEquals(AgentToolTimeoutSettings(), AgentToolTimeouts.decode(null))
        assertEquals(AgentToolTimeoutSettings(), AgentToolTimeouts.decode("{broken"))
        assertEquals(AgentToolTimeoutSettings(), AgentToolTimeouts.decode("{\"defaultTimeoutSeconds\":\"bad\",\"overrides\":{\"terminal\":\"bad\"}}"))
    }

    @Test fun settingsRoundTripKeepsDefaultsAndOverrides() {
        val settings = AgentToolTimeoutSettings(42, mapOf("terminal" to 0, "mcp_custom" to 600))
        assertEquals(settings, AgentToolTimeouts.decode(AgentToolTimeouts.encode(settings)))
    }

    @Test fun persistedNumbersAreBoundedBeforeConversion() {
        val settings = AgentToolTimeouts.decode("{\"defaultTimeoutSeconds\":4294967295,\"overrides\":{\"terminal\":4294967295}}")
        assertEquals(86400, settings.defaultTimeoutSeconds)
        assertEquals(86400, settings.effectiveSeconds("terminal"))
    }

    @Test fun mcpCatalogRoutingRespectsTargetToolOverride() {
        val settings = AgentToolTimeoutSettings().withOverride("mcp_target", 600)
        val call = AgentModelClient.ToolCall("id", "mcp_call_tool", "{\"tool\":\"mcp_target\"}")
        assertEquals(600, AgentToolTimeouts.timeoutSeconds(call, settings))
        assertEquals(30, AgentToolTimeouts.timeoutSeconds(call, settings.withOverride("mcp_call_tool", 30)))
    }

    @Test fun mcpTargetCanExplicitlyDisableTheBudget() {
        val call = AgentModelClient.ToolCall("id", "mcp_call_tool", "{\"tool\":\"mcp_target\"}")
        assertEquals(0, AgentToolTimeouts.timeoutSeconds(call, AgentToolTimeoutSettings().withOverride("mcp_target", 0)))
    }
}
