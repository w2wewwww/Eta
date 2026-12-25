package io.github.mangi.eta.agent.model.provider

import io.github.mangi.eta.agent.model.AgentMessage
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.data.model.Model
import io.github.mangi.eta.data.model.ProviderSetting
import io.github.mangi.eta.data.repository.RuntimeConfigRepository

internal object ProviderModelAvailabilityTester {
    data class Result(
        val success: Boolean,
        val summary: String,
        val rawResponse: String = "",
        val httpStatus: Int? = null,
    )

    fun test(provider: ProviderSetting, model: Model): Result {
        val config = RuntimeConfigRepository.buildRuntimeConfig(provider, model).copy(
            terminalTools = false,
            browserTools = false,
            deviceDirectTools = false,
            deviceSensitiveReadTools = false,
            deviceSensitiveActionTools = false,
            subagentTools = false,
            hostedWebSearchEnabled = false,
            autoCompactionEnabled = false,
        )
        val request = ProviderRequest(
            config = config,
            messages = listOf(AgentMessage.userText("Reply with OK only.")),
            tools = emptyList(),
            purpose = ProviderRequestPurpose.MODEL_AVAILABILITY_TEST,
        )
        return try {
            ProviderClientFactory.getClient(config).complete(
                request = request,
                runController = AgentRunController(),
            )
            Result(success = true, summary = "模型已完成最小推理请求。")
        } catch (failure: AgentModelFailure) {
            Result(
                success = false,
                summary = failure.message.orEmpty(),
                rawResponse = failure.upstreamRawResponse.orEmpty(),
                httpStatus = failure.upstreamHttpStatus,
            )
        } catch (failure: Throwable) {
            Result(success = false, summary = failure.message ?: failure.javaClass.simpleName)
        }
    }
}
