package io.github.mangi.eta.agent.model.provider.openai

import io.github.mangi.eta.R
import io.github.mangi.eta.agent.model.AgentMessage
import io.github.mangi.eta.agent.model.AgentToolDefinition
import io.github.mangi.eta.agent.model.ProviderReplayOrigin
import io.github.mangi.eta.agent.model.ProviderReplayState
import io.github.mangi.eta.agent.model.provider.AgentHttpClient
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.AgentModelFailure
import io.github.mangi.eta.agent.model.provider.AgentModelRetryHints
import io.github.mangi.eta.agent.model.provider.AgentProviderClient
import io.github.mangi.eta.agent.model.provider.AuthorizedProviderHttp
import io.github.mangi.eta.agent.model.provider.EndpointKind
import io.github.mangi.eta.agent.model.provider.ProtocolCompat
import io.github.mangi.eta.agent.model.provider.ProviderCapabilities
import io.github.mangi.eta.agent.model.provider.ProviderEvent
import io.github.mangi.eta.agent.model.provider.ProviderRequest
import io.github.mangi.eta.agent.model.provider.ProviderRequestHeaders
import io.github.mangi.eta.agent.model.provider.ProviderRequestPurpose
import io.github.mangi.eta.agent.model.provider.ProviderRequestRecovery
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
    // Some compatible gateways reject parameterized JSON media types.
    private val JSON_MEDIA_TYPE = "application/json".toMediaType()
    private const val MAX_ERROR_BODY_CHARS = 16_384

    override val id: String = "openai_responses"
    override val capabilities = ProviderCapabilities(endpoint = EndpointKind.RESPONSES, toolResultImages = true)

    override fun complete(
        request: ProviderRequest,
        runController: AgentRunController,
        onEvent: (ProviderEvent) -> Unit,
    ): ProviderResponse {
        val config = request.effectiveConfig
        runController.throwIfCancelled()
        onEvent(ProviderEvent.RequestStarted)
        val wire = requestJson(request)
        val httpRequest = buildHttpRequest(request, wire)
        return AuthorizedProviderHttp.execute(
            client = AgentHttpClient.modelClient(request.purpose),
            providerId = config.providerId,
            authMode = config.authMode,
            request = httpRequest,
            controller = runController,
        ) { response ->
            onEvent(ProviderEvent.ResponseHeaders(response.code))
            if (!response.isSuccessful) {
                val errorBody = response.peekBody(MAX_ERROR_BODY_CHARS.toLong()).string()
                val failure = AgentModelFailure.http(
                    response.code, errorBody, includeParameterDetails = true, headers = response.headers,
                )
                if (response.code == 400 && failure.code == "HTTP_400" && !failure.rateLimited &&
                    config.modelRequestRetries > 0 &&
                    AgentModelRetryHints.fromHeaders(response.headers).shouldRetry != false
                ) {
                    val adjustment = OpenAiParameterFallback.rejectedAdjustment(errorBody, wire)
                        ?: if (shouldRetryWithoutResponsesReplay(wire, errorBody)) ProviderRequestRecovery.RESPONSES_REPLAY else null
                    if (adjustment != null && request.recovery.accept(EndpointKind.RESPONSES, adjustment)) {
                        // The loop retries the changed request, spending the configured budget once.
                        throw AgentModelFailure.parameterRecovery(failure)
                    }
                }
                throw failure
            }
            val assistant = try {
                readStreamingResponse(
                    stream = response.body.byteStream(), runController = runController, onEvent = onEvent,
                    origin = ProtocolCompat.replayOrigin(EndpointKind.RESPONSES, config),
                )
            } catch (failure: AgentModelFailure) {
                throw failure.withRetryHints(AgentModelRetryHints.fromHeaders(response.headers))
            }
            onEvent(ProviderEvent.Completed(assistant.rawStopReason.ifBlank { null }))
            ProviderResponse(assistant)
        }
    }

    private fun shouldRetryWithoutResponsesReplay(wire: JSONObject, body: String): Boolean {
        val input = wire.optJSONArray("input") ?: return false
        val hasEncryptedReplay = (0 until input.length()).any { index ->
            val item = input.optJSONObject(index)
            item != null && item.optString("type") == "reasoning" && item.has("encrypted_content")
        }
        if (!hasEncryptedReplay) return false
        val error = runCatching { JSONObject(body).let { it.optJSONObject("error") ?: it } }.getOrNull() ?: return false
        val codes = listOf(error.optString("code"), error.optString("type"))
        if (codes.any { it.equals("invalid_encrypted_content", ignoreCase = true) }) return true
        val message = error.optString("message")
        return Regex(
            "(?:invalid|unsupported|cannot decrypt|unable to decrypt).{0,80}encrypted[ _]content|" +
                "encrypted[ _]content.{0,80}(?:invalid|unsupported|not supported|cannot decrypt|unable to decrypt)",
            RegexOption.IGNORE_CASE,
        ).containsMatchIn(message)
    }

    internal fun stripResponsesReplay(request: ProviderRequest): ProviderRequest =
        request.copy(messages = request.messages.map { message ->
            if (message is AgentMessage.Assistant && message.replayState is ProviderReplayState.OpenAiResponses) {
                message.withoutReplayState()
            } else message
        })

    private fun requestJson(request: ProviderRequest): JSONObject {
        val adjustments = request.recovery.snapshot(EndpointKind.RESPONSES)
        val projected = if (ProviderRequestRecovery.RESPONSES_REPLAY in adjustments) stripResponsesReplay(request) else request
        return buildRequestJson(
            config = projected.effectiveConfig,
            messages = projected.messages,
            tools = projected.effectiveTools,
            purpose = projected.purpose,
            sessionId = projected.sessionId,
            toolResultImages = projected.toolResultImages,
        ).also { OpenAiParameterFallback.apply(it, adjustments) }
    }

    internal fun buildHttpRequest(request: ProviderRequest): Request = buildHttpRequest(request, requestJson(request))

    private fun buildHttpRequest(request: ProviderRequest, wire: JSONObject): Request {
        val config = request.effectiveConfig
        require(config.openAiEndpointMode == OpenAiEndpointMode.RESPONSES) {
            AppStrings.get(R.string.provider_err_not_responses_api, "当前 Provider 未配置为 Responses API")
        }
        val body = wire.toString().toByteArray(Charsets.UTF_8).toRequestBody(JSON_MEDIA_TYPE)
        val headers = Headers.Builder()
            .add("Content-Type", "application/json")
            .add("Accept", "text/event-stream")
            .apply { if (config.apiKey.isNotBlank()) add("Authorization", "Bearer ${config.apiKey}") }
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
            .url(ProviderUrls.openAiResponsesUrl(config.baseUrl)).headers(headers).post(body).build()
    }

    internal fun buildRequestJson(
        config: AgentModelClient.ModelConfig,
        messages: List<AgentMessage>,
        tools: List<AgentToolDefinition> = emptyList(),
        purpose: ProviderRequestPurpose = ProviderRequestPurpose.CHAT,
        sessionId: String = "",
        toolResultImages: Map<String, List<AgentModelClient.ModelImage>> = emptyMap(),
    ): JSONObject = ResponsesRequestBuilder.build(
        config = config, messages = messages, tools = tools, purpose = purpose,
        sessionId = sessionId, toolResultImages = toolResultImages,
    )

    internal fun readStreamingResponse(
        stream: InputStream?,
        runController: AgentRunController,
        onEvent: (ProviderEvent) -> Unit,
        origin: ProviderReplayOrigin = ProviderReplayOrigin.of(EndpointKind.RESPONSES),
    ): AgentMessage.Assistant = OpenAiResponsesStream.read(stream, runController, origin, onEvent)
}
