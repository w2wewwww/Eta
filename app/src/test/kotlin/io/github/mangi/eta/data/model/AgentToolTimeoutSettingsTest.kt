package io.github.mangi.eta.data.model

import org.junit.Assert.assertEquals
import org.junit.Test

class AgentToolTimeoutSettingsTest {
    @Test fun ordinaryToolsUseDefaultAndUnknownToolsAreCovered() {
        val settings = AgentToolTimeoutSettings(defaultTimeoutSeconds = 91)
        assertEquals(91, settings.effectiveSeconds("device_info"))
        assertEquals(91, settings.effectiveSeconds("future_new_tool"))
        assertEquals(91, settings.effectiveSeconds("mcp_server_custom_hash"))
    }

    @Test fun longRunningAndUserInputToolsHaveSafeDefaults() {
        val settings = AgentToolTimeoutSettings()
        assertEquals(0, settings.effectiveSeconds("ask_user"))
        assertEquals(0, settings.effectiveSeconds("subagent"))
        assertEquals(180, settings.effectiveSeconds("terminal"))
        assertEquals(600, settings.effectiveSeconds("terminal_job"))
    }

    @Test fun individualOverridesIncludingUnlimitedTakePriority() {
        val settings = AgentToolTimeoutSettings().withOverride("terminal", 5).withOverride("read_file", 0)
        assertEquals(5, settings.effectiveSeconds("terminal"))
        assertEquals(0, settings.effectiveSeconds("read_file"))
    }

    @Test fun restoreDefaultRemovesOnlyThatOverride() {
        val settings = AgentToolTimeoutSettings().withOverride("terminal", 5)
            .withOverride("read_file", 7).withOverride("terminal", null)
        assertEquals(180, settings.effectiveSeconds("terminal"))
        assertEquals(7, settings.effectiveSeconds("read_file"))
        assertEquals(null, settings.overrideSeconds("terminal"))
    }

    @Test fun normalizationClampsNumbersAndDropsInvalidNames() {
        val settings = AgentToolTimeoutSettings(-1, mapOf("" to 1, "x".repeat(257) to 2, "read_file" to Int.MAX_VALUE,
            "other" to -3)).normalized()
        assertEquals(0, settings.defaultTimeoutSeconds)
        assertEquals(mapOf("read_file" to 86400, "other" to 0), settings.overrides)
    }
}
