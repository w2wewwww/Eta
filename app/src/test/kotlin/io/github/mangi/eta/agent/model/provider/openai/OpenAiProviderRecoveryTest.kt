package io.github.mangi.eta.agent.model.provider.openai

import com.sun.net.httpserver.HttpServer
import io.github.mangi.eta.agent.model.AgentMessage
import io.github.mangi.eta.agent.model.AgentToolDefinition
import io.github.mangi.eta.agent.model.ProviderReplayState
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.AgentModelFailure
import io.github.mangi.eta.agent.model.provider.AgentModelRetry
import io.github.mangi.eta.agent.model.provider.AgentProviderClient
import io.github.mangi.eta.agent.model.provider.EndpointKind
import io.github.mangi.eta.agent.model.provider.ProtocolCompat
import io.github.mangi.eta.agent.model.provider.ProviderRequest
import io.github.mangi.eta.agent.model.provider.ProviderRequestRecovery
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import io.github.mangi.eta.data.model.OpenAiEndpointMode
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenAiProviderRecoveryTest {
    @Test
    fun ambiguousChat400RecoversWithoutTerminalFailureOrChangingHistory() {
        withServer(listOf(Reply(400, """{"error":{"type":"invalid_request_error"}}"""), chatSuccess())) { url, wires ->
            val request = request(url)
            val events = mutableListOf<AgentEvent>()
            val response = complete(OpenAiChatCompletionsProvider, request, events)
            assertEquals("recovered", response.response.assistantMessage.textContent)
            assertEquals(2, wires.size)
            assertEquals(wires[0].toString(), wires[1].toString())
            assertEquals(1, events.filterIsInstance<AgentEvent.ModelRetryScheduled>().size)
            assertTrue(events.none { it is AgentEvent.RunFailed })
        }
    }

    @Test
    fun streamOptionsRejectionChangesOnlyThatOptionalFieldAndKeepsCompletedTools() {
        withServer(listOf(Reply(400, """{"error":{"type":"invalid_request_error","param":"stream_options"}}"""), chatSuccess(), chatSuccess())) { url, wires ->
            val request = request(url, completedTools = true)
            complete(OpenAiChatCompletionsProvider, request)
            assertTrue(wires[0].has("stream_options"))
            assertFalse(wires[1].has("stream_options"))
            assertEquals(wires[0].getJSONArray("messages").toString(), wires[1].getJSONArray("messages").toString())
            assertEquals(wires[0].getJSONArray("tools").toString(), wires[1].getJSONArray("tools").toString())
            assertEquals(setOf("stream_options"), request.recovery.snapshot(EndpointKind.CHAT_COMPLETIONS))
            complete(OpenAiChatCompletionsProvider, request.copy(messages = request.messages + AgentMessage.userText("next")))
            assertFalse(wires[2].has("stream_options"))
        }
    }

    @Test
    fun chatSseTooManyRequestsUsesRateBackoffThenCompletes() {
        val error = """data: {"error":{"type":"too_many_requests","message":"Your requests to gpt-6.1-sol in australiaeast have exceeded token rate limit."}}

"""
        withServer(listOf(Reply(200, error, sse = true), chatSuccess())) { url, wires ->
            val delays = mutableListOf<Long>()
            val response = complete(OpenAiChatCompletionsProvider, request(url), delays = delays)
            assertEquals("recovered", response.response.assistantMessage.textContent)
            assertEquals(listOf(30_000L), delays)
            assertEquals(2, wires.size)
        }
    }

    @Test
    fun responsesIncludeFallbackSurvivesRateLimitWithoutDroppingInputOrTools() {
        withServer(listOf(
            Reply(400, """{"error":{"type":"invalid_request_error","param":"include"}}"""),
            Reply(429, """{"error":{"type":"too_many_requests"}}""", headers = mapOf("Retry-After" to "56")),
            responsesSuccess(),
        )) { url, wires ->
            val request = request(url, responses = true, completedTools = true).let {
                it.copy(config = it.config.copy(extraBodyJson = """{"include":["reasoning.encrypted_content"]}"""))
            }
            val delays = mutableListOf<Long>()
            val response = complete(OpenAiResponsesProvider, request, delays = delays)
            assertEquals("recovered", response.response.assistantMessage.textContent)
            assertTrue(wires[0].has("include"))
            assertFalse(wires[1].has("include"))
            assertFalse(wires[2].has("include"))
            for (wire in wires.drop(1)) {
                assertEquals(wires[0].getJSONArray("input").toString(), wire.getJSONArray("input").toString())
                assertEquals(wires[0].getJSONArray("tools").toString(), wire.getJSONArray("tools").toString())
                assertFalse(wire.getBoolean("store"))
                assertFalse(wire.has("previous_response_id"))
            }
            assertEquals(listOf(2_000L, 56_000L), delays)
        }
    }

    @Test
    fun rejectedEncryptedReplayIsRebuiltOnceAndStaysRebuiltAfterTransientFailure() {
        withServer(listOf(
            Reply(400, """{"error":{"type":"invalid_request_error","code":"invalid_encrypted_content"}}"""),
            Reply(503, """{"error":{"type":"service_unavailable_error"}}"""),
            responsesSuccess(),
        )) { url, wires ->
            val request = request(url, responses = true, completedTools = true)
            val call = AgentModelClient.ToolCall("call_completed", "ping", "{}")
            val assistant = AgentMessage.assistant(
                toolCalls = listOf(call),
                replayState = ProviderReplayState.OpenAiResponses(
                    outputItemsJson = listOf(
                        """{"type":"reasoning","id":"r","encrypted_content":"opaque","summary":[]}""",
                        """{"type":"function_call","call_id":"call_completed","name":"ping","arguments":"{}"}""",
                    ),
                    origin = ProtocolCompat.replayOrigin(EndpointKind.RESPONSES, request.config),
                ),
            )
            val replayRequest = request.copy(messages = listOf(request.messages[0], assistant, request.messages.last()))
            complete(OpenAiResponsesProvider, replayRequest)
            assertTrue(wires[0].getJSONArray("input").toString().contains("encrypted_content"))
            for (wire in wires.drop(1)) {
                val input = wire.getJSONArray("input")
                assertFalse(input.toString().contains("encrypted_content"))
                val items = (0 until input.length()).map { input.getJSONObject(it) }
                assertEquals("call_completed", items.single { it.optString("type") == "function_call" }.getString("call_id"))
                assertEquals("call_completed", items.single { it.optString("type") == "function_call_output" }.getString("call_id"))
                assertTrue(input.toString().contains("already completed"))
            }
            assertEquals(setOf(ProviderRequestRecovery.RESPONSES_REPLAY), replayRequest.recovery.snapshot(EndpointKind.RESPONSES))
        }
    }

    @Test
    fun explicitRetryVetoAndDisabledBudgetPreventCompatibilityReplay() {
        for (disabled in listOf(true, false)) {
            val reply = Reply(
                400, """{"error":{"type":"invalid_request_error","param":"stream_options"}}""",
                headers = if (disabled) emptyMap() else mapOf("x-should-retry" to "false"),
            )
            withServer(listOf(reply)) { url, wires ->
                val request = request(url).let { if (disabled) it.copy(config = it.config.copy(modelRequestRetries = 0)) else it }
                assertThrows(AgentModelFailure::class.java) { complete(OpenAiChatCompletionsProvider, request) }
                assertEquals(1, wires.size)
                assertTrue(request.recovery.snapshot(EndpointKind.CHAT_COMPLETIONS).isEmpty())
            }
        }
    }

    @Test
    fun nonStreamingChatPreservesObservedReasoningReplay() {
        val body = """{"choices":[{"message":{"role":"assistant","content":"recovered","reasoning_content":"observed"},"finish_reason":"stop"}]}"""
        withServer(listOf(Reply(200, body))) { url, _ ->
            val request = request(url).let { it.copy(config = it.config.copy(streamChatCompletions = false)) }
            val assistant = complete(OpenAiChatCompletionsProvider, request).response.assistantMessage
            assertEquals("observed", assistant.reasoningContent)
            assertNotNull(assistant.replayState)
            assertEquals("reasoning_content", (assistant.replayState as ProviderReplayState.OpenAiChatReasoning).field)
        }
    }

    private fun request(url: String, responses: Boolean = false, completedTools: Boolean = false): ProviderRequest {
        val config = AgentModelClient.ModelConfig(
            providerSourceType = "custom", baseUrl = url, apiKey = "fixture", model = "fixture", systemPrompt = "fixture",
            openAiEndpointMode = if (responses) OpenAiEndpointMode.RESPONSES else OpenAiEndpointMode.CHAT_COMPLETIONS,
            modelRequestRetries = 4,
        )
        val call = AgentModelClient.ToolCall("call_completed", "ping", "{}")
        val messages = if (completedTools) listOf(
            AgentMessage.userText("hi"), AgentMessage.assistant(toolCalls = listOf(call)),
            AgentMessage.toolResult(call, AgentModelClient.ToolResult("already completed")),
        ) else listOf(AgentMessage.userText("hi"))
        return ProviderRequest(config, messages, if (completedTools) listOf(AgentToolDefinition("ping")) else emptyList(), sessionId = "stable-fixture")
    }

    private fun complete(
        provider: AgentProviderClient,
        request: ProviderRequest,
        events: MutableList<AgentEvent> = mutableListOf(),
        delays: MutableList<Long> = mutableListOf(),
    ) = AgentModelRetry(request.config.modelRequestRetries, rateLimitJitterMs = { 0 }) { _, delay -> delays += delay }
        .complete(1, request, provider, AgentRunController(), { events += it }, { _, _ -> }, {})

    private data class Reply(val status: Int, val body: String, val sse: Boolean = false, val headers: Map<String, String> = emptyMap())
    private fun chatSuccess() = Reply(200,
        "data: {\"choices\":[{\"delta\":{\"content\":\"recovered\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n", true,
    )
    private fun responsesSuccess() = Reply(200,
        "data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\",\"output\":[{\"type\":\"message\",\"id\":\"m\",\"role\":\"assistant\",\"content\":[{\"type\":\"output_text\",\"text\":\"recovered\"}]}]}}\n\n", true,
    )

    private fun withServer(replies: List<Reply>, block: (String, MutableList<JSONObject>) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val executor = Executors.newSingleThreadExecutor()
        val wires = mutableListOf<JSONObject>()
        server.executor = executor
        server.createContext("/") { exchange ->
            val wire = JSONObject(exchange.requestBody.use { it.readBytes().toString(Charsets.UTF_8) })
            val index = wires.size
            wires += wire
            val reply = replies.getOrNull(index) ?: Reply(400, """{"error":{"type":"invalid_request_error","param":"model"}}""")
            exchange.responseHeaders.add("Content-Type", if (reply.sse) "text/event-stream" else "application/json")
            reply.headers.forEach { (key, value) -> exchange.responseHeaders.add(key, value) }
            val bytes = reply.body.toByteArray(Charsets.UTF_8)
            exchange.sendResponseHeaders(reply.status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try { block("http://127.0.0.1:${server.address.port}", wires) }
        finally { server.stop(0); executor.shutdownNow() }
    }
}
