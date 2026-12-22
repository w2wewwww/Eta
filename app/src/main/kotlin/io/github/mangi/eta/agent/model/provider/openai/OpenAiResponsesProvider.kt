package io.github.mangi.eta.agent.model.provider.openai

import io.github.mangi.eta.R
import io.github.mangi.eta.agent.model.AgentMessage
import io.github.mangi.eta.agent.model.AgentToolDefinition
import io.github.mangi.eta.agent.model.ProviderReplayOrigin
import io.github.mangi.eta.agent.model.provider.AgentHttpClient
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.AgentModelFailure
import io.github.mangi.eta.agent.model.provider.AgentProviderClient
import io.github.mangi.eta.agent.model.provider.AuthorizedProviderHttp
import io.github.mangi.eta.agent.model.provider.EndpointKind
import io.github.mangi.eta.agent.model.provider.ProtocolCompat
import io.github.mangi.eta.agent.model.provider.ProviderCapabilities
import io.github.mangi.eta.agent.model.provider.ProviderEvent
import io.github.mangi.eta.agent.model.provider.ProviderRequest
import io.github.mangi.eta.agent.model.provider.ProviderRequestHeaders
import io.github.mangi.eta.agent.model.provider.ProviderRequestPurpose
import io.github.mangi.eta.agent.model.provider.ProviderResponse
import io.github.mangi.eta.agent.model.provider.ProviderUrls
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.core.AppStrings
import io.github.mangi.eta.data.model.OpenAiEndpointMode
import java.io.InputStream
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

internal object OpenAiResponsesProvider : AgentProviderClient {
    // Keep the wire media type bare for gateways that reject parameterized JSON.
    private val JSON_MEDIA_TYPE = "application/json".toMediaType()
    private const val MAX_ERROR_BODY_CHARS = 16_384

    override val id: String = "openai_responses"

    override val capabilities = ProviderCapabilities(
        endpoint = EndpointKind.RESPONSES,
        toolResultImages = true,
    )

    override fun complete(
        request: ProviderRequest,
        runController: AgentRunController,
        onEvent: (ProviderEvent) -> Unit,
    ): ProviderResponse {
        val config = request.effectiveConfig
        runController.throwIfCancelled()
        onEvent(ProviderEvent.RequestStarted)
        return executeRequest(request, config, runController, onEvent, allowReplayFallback = true)
    }

    private fun executeRequest(
        request: ProviderRequest,
        config: AgentModelClient.ModelConfig,
        runController: AgentRunController,
        onEvent: (ProviderEvent) -> Unit,
        allowReplayFallback: Boolean,
    ): ProviderResponse {
        val httpRequest = buildHttpRequest(request)
        return AuthorizedProviderHttp.execute(
            client = AgentHttpClient.modelClient(request.purpose),
            providerId = config.providerId,
            authMode = config.authMode,
            request = httpRequest,
            controller = runController,
        ) consume@{ response ->
            onEvent(ProviderEvent.ResponseHeaders(response.code))
            if (!response.isSuccessful) {
                val errorBody = response.peekBody(MAX_ERROR_BODY_CHARS.toLong()).string()
                if (allowReplayFallback && shouldRetryWithoutResponsesReplay(request, response.code, errorBody)) {
                    response.close()
                    return@consume executeRequest(
                        stripResponsesReplay(request), config, runController, onEvent,
                        allowReplayFallback = false,
                    )
                }
                throw AgentModelFailure.http(
                    response.code,
                    errorBody,
                    includeParameterDetails = true,
                )
            }
            val assistant = readStreamingResponse(
                stream = response.body.byteStream(),
                runController = runController,
                onEvent = onEvent,
                origin = ProtocolCompat.replayOrigin(EndpointKind.RESPONSES, config),
            )
            onEvent(ProviderEvent.Completed(assistant.rawStopReason.ifBlank { null }))
            ProviderResponse(assistant)
        }
    }

    private fun shouldRetryWithoutResponsesReplay(
        request: ProviderRequest,
        status: Int,
        body: String,
    ): Boolean {
        if (status != 400) return false
        if (request.messages.none { it is AgentMessage.Assistant && it.replayState != null }) return false
        val normalized = body.lowercase()
        return normalized.contains("invalid_encrypted_content") ||
            normalized.contains("encrypted content") ||
            normalized.contains("invalid content type") ||
            normalized.contains("content type")
    }

    internal fun stripResponsesReplay(request: ProviderRequest): ProviderRequest =
        request.copy(messages = request.messages.map { message ->
            if (message is AgentMessage.Assistant) message.withoutReplayState() else message
        })

    internal fun buildHttpRequest(request: ProviderRequest): Request {
        val config = request.effectiveConfig
        require(config.openAiEndpointMode == OpenAiEndpointMode.RESPONSES) {
            AppStrings.get(R.string.provider_err_not_responses_api, "当前 Provider 未配置为 Responses API")
        }
        val body = buildRequestJson(
            config = config,
            messages = request.messages,
            tools = request.effectiveTools,
            purpose = request.purpose,
            sessionId = request.sessionId,
            toolResultImages = request.toolResultImages,
        )
            .toString()
            .toByteArray(Charsets.UTF_8)
            .toRequestBody(JSON_MEDIA_TYPE)
        val headers = Headers.Builder()
            .add("Content-Type", "application/json")
            .add("Accept", "text/event-stream")
            .apply {
                if (config.apiKey.isNotBlank()) add("Authorization", "Bearer ${config.apiKey}")
            }
            .also {
                ProviderRequestHeaders.mergeInto(
                    it, config.baseUrl, config.customHeaders, request.sessionId, config.authMode, config.model,
                    clientIdentityProfile = config.clientIdentityProfile,
                    clientIdentityUserAgent = config.clientIdentityUserAgent,
                    clientIdentityOriginator = config.clientIdentityOriginator,
                )
            }
            .build()
        return Request.Builder()
            .url(ProviderUrls.openAiResponsesUrl(config.baseUrl))
            .headers(headers)
            .post(body)
            .build()
    }

    internal fun buildRequestJson(
        config: AgentModelClient.ModelConfig,
        messages: List<AgentMessage>,
        tools: List<AgentToolDefinition> = emptyList(),
        purpose: ProviderRequestPurpose = ProviderRequestPurpose.CHAT,
        sessionId: String = "",
        toolResultImages: Map<String, List<AgentModelClient.ModelImage>> = emptyMap(),
    ): JSONObject = ResponsesRequestBuilder.build(
        config = config,
        messages = messages,
        tools = tools,
        purpose = purpose,
        sessionId = sessionId,
        toolResultImages = toolResultImages,
    )

    internal fun readStreamingResponse(
        stream: InputStream?,
        runController: AgentRunController,
        onEvent: (ProviderEvent) -> Unit,
        origin: ProviderReplayOrigin = ProviderReplayOrigin.of(EndpointKind.RESPONSES),
    ): AgentMessage.Assistant = OpenAiResponsesStream.read(
        stream = stream,
        runController = runController,
        origin = origin,
        onEvent = onEvent,
    )
}
