package io.github.mangi.eta.agent.model.provider

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderParameterDiagnosticsTest {
    @Test
    fun openAiResponses400SurfacesSafeCodeAndReasoningField() {
        val failure = AgentModelFailure.http(
            400,
            """{"error":{"type":"invalid_request_error","code":"unsupported_value","param":"reasoning.effort","message":"private prompt fixture"}}""",
            includeParameterDetails = true,
        )

        assertTrue(failure.message.orEmpty().contains("invalid_request_error"))
        assertTrue(failure.message.orEmpty().contains("unsupported_value"))
        assertTrue(failure.message.orEmpty().contains("reasoning.effort"))
        assertFalse(failure.message.orEmpty().contains("private prompt fixture"))
    }

    @Test
    fun providerErrorDoesNotEchoUntrustedToolSchemaField() {
        val failure = AgentModelFailure.http(
            400,
            """{"error":{"type":"invalid_request_error","param":"tools[0].function.parameters.properties.private_fixture","message":"private prompt fixture"}}""",
            includeParameterDetails = true,
        )

        assertTrue(failure.message.orEmpty().contains("tools[0].function.parameters.properties.<自定义字段>"))
        assertFalse(failure.message.orEmpty().contains("private_fixture"))
        assertFalse(failure.message.orEmpty().contains("private prompt fixture"))
    }
}
