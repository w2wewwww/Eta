package io.github.mangi.eta.agent.model.provider

import io.github.mangi.eta.data.model.CustomBody
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderModelAvailabilityTesterTest {
    @Test
    fun availabilityPurposeNeverEnablesToolsOrCustomBody() {
        val provider = ProviderRequest(
            config = AgentModelFailureRecoveryTestFixture.config().copy(
                extraBodyJson = "{\"temperature\":0.1}",
                customBody = listOf(CustomBody("x", JsonPrimitive("1"))),
            ),
            messages = emptyList(),
            tools = emptyList(),
            purpose = ProviderRequestPurpose.MODEL_AVAILABILITY_TEST,
        )

        assertTrue(provider.effectiveTools.isEmpty())
        assertTrue(provider.effectiveConfig.customBody.isNotEmpty())
        assertEquals("{\"temperature\":0.1}", provider.effectiveConfig.extraBodyJson)
    }

    @Test
    fun httpFailureRetainsRawResponseSeparatelyFromSummary() {
        val raw = """{"error":{"code":"model_not_found","message":"upstream says unavailable"}}"""
        val failure = AgentModelFailure.http(404, raw)

        assertEquals("HTTP_404", failure.code)
        assertEquals(404, failure.upstreamHttpStatus)
        assertEquals(raw, failure.upstreamRawResponse)
        assertTrue(failure.message.orEmpty().contains("HTTP 404"))
        assertTrue(!failure.message.orEmpty().contains("upstream says unavailable"))
    }
}

private object AgentModelFailureRecoveryTestFixture {
    fun config() = io.github.mangi.eta.agent.model.provider.AgentModelClient.ModelConfig(
        baseUrl = "https://example.invalid/v1",
        apiKey = "test-key",
        model = "test-model",
        systemPrompt = "",
    )
}
