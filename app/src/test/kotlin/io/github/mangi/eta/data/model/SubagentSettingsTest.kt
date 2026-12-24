package io.github.mangi.eta.data.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SubagentSettingsTest {
    @Test
    fun maxStepsSupportsNinetySixAndUnlimited() {
        assertEquals(96, SubagentSettings(maxSteps = 96).effectiveMaxSteps)

        val unlimited = SubagentSettings(maxSteps = SubagentSettings.UNLIMITED_MAX_STEPS)
        assertNull(unlimited.effectiveMaxSteps)
        assertEquals(SubagentSettings.UNLIMITED_MAX_STEPS, unlimited.effectiveMaxStepsChoice)
    }

    @Test
    fun boundedStepValuesClampToSupportedRange() {
        assertEquals(
            SubagentSettings.MIN_MAX_STEPS,
            SubagentSettings(maxSteps = 1).effectiveMaxSteps,
        )
        assertEquals(
            SubagentSettings.MAX_MAX_STEPS,
            SubagentSettings(maxSteps = Int.MAX_VALUE).effectiveMaxSteps,
        )
    }

    @Test
    fun settingsOfferNinetySixAndAnUnlimitedChoice() {
        assertTrue(96 in SubagentSettings.MAX_STEPS_CHOICES)
        assertTrue(SubagentSettings.UNLIMITED_MAX_STEPS in SubagentSettings.MAX_STEPS_CHOICES)
    }
}
