package io.github.mangi.eta.agent.model.provider.openai

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenAiParameterFallbackTest {
    @Test
    fun directOptionalParametersRequireAnExistingWireField() {
        val parameters = listOf(
            "stream_options" to "{\"stream_options\":{\"include_usage\":true}}",
            "prompt_cache_key" to "{\"prompt_cache_key\":\"cache-key\"}",
            "prompt_cache_retention" to "{\"prompt_cache_retention\":\"24h\"}",
            "parallel_tool_calls" to "{\"parallel_tool_calls\":false}",
            "reasoning.summary" to "{\"reasoning\":{\"summary\":\"auto\"}}",
        )
        for ((param, wireText) in parameters) {
            assertEquals(
                param,
                OpenAiParameterFallback.rejectedAdjustment(
                    "{\"error\":{\"code\":\"invalid_request_error\",\"param\":\"$param\"}}",
                    JSONObject(wireText),
                ),
            )
        }
        assertNull(
            OpenAiParameterFallback.rejectedAdjustment(
                "{\"code\":\"invalid_request_error\",\"param\":\"stream_options\"}",
                JSONObject("{}"),
            ),
        )
    }

    @Test
    fun errorCodeAndTypeAreCaseInsensitiveForKnownParameterErrors() {
        val wire = JSONObject("{\"stream_options\":{\"include_usage\":true}}")
        assertEquals(
            "stream_options",
            OpenAiParameterFallback.rejectedAdjustment(
                "{\"code\":\"UNSUPPORTED_PARAMETER\",\"param\":\"stream_options\"}",
                wire,
            ),
        )
        assertEquals(
            "stream_options",
            OpenAiParameterFallback.rejectedAdjustment(
                "{\"type\":\"INVALID_REQUEST_ERROR\",\"param\":\"stream_options\"}",
                wire,
            ),
        )
        assertEquals(
            "stream_options",
            OpenAiParameterFallback.rejectedAdjustment(
                "{\"code\":\"invalid_type\",\"param\":\"stream_options\"}",
                wire,
            ),
        )
    }

    @Test
    fun includeParameterFormsMapToOneAdjustment() {
        val forms = listOf("include", "include[1]", "reasoning.encrypted_content")
        for (param in forms) {
            val wire = JSONObject(
                "{\"include\":[\"file_search\",\"reasoning.encrypted_content\",\"web_search\"]}",
            )
            assertEquals(
                "include.reasoning.encrypted_content",
                OpenAiParameterFallback.rejectedAdjustment(
                    "{\"error\":{\"code\":\"unsupported_parameter\",\"param\":\"$param\"}}",
                    wire,
                ),
            )
        }
        assertNull(
            OpenAiParameterFallback.rejectedAdjustment(
                "{\"code\":\"unsupported_parameter\",\"param\":\"include[0]\"}",
                JSONObject("{\"include\":[\"file_search\",\"reasoning.encrypted_content\"]}"),
            ),
        )
    }

    @Test
    fun toolsStrictFormsRequireTheReferencedStrictKey() {
        val direct = JSONObject(
            "{\"tools\":[{\"type\":\"function\",\"strict\":true,\"function\":{\"name\":\"one\"}}]}",
        )
        val nested = JSONObject(
            "{\"tools\":[{\"type\":\"function\",\"function\":{\"name\":\"one\",\"strict\":true}}]}",
        )
        assertEquals(
            "tools.strict",
            OpenAiParameterFallback.rejectedAdjustment(
                "{\"code\":\"unsupported_parameter\",\"param\":\"tools[0].strict\"}",
                direct,
            ),
        )
        assertEquals(
            "tools.strict",
            OpenAiParameterFallback.rejectedAdjustment(
                "{\"code\":\"unsupported_parameter\",\"param\":\"tools[0].function.strict\"}",
                nested,
            ),
        )
        assertNull(
            OpenAiParameterFallback.rejectedAdjustment(
                "{\"code\":\"unsupported_parameter\",\"param\":\"tools[0].function.strict\"}",
                direct,
            ),
        )
    }

    @Test
    fun unsupportedMessageCanIdentifyAKnownExistingFieldWithoutParam() {
        val streamWire = JSONObject("{\"stream_options\":{\"include_usage\":true}}")
        assertEquals(
            "stream_options",
            OpenAiParameterFallback.rejectedAdjustment(
                "{\"message\":\"Unsupported parameter: stream_options\"}",
                streamWire,
            ),
        )

        val toolsWire = JSONObject(
            "{\"tools\":[{\"type\":\"function\",\"function\":{\"name\":\"lookup\",\"strict\":true}}]}",
        )
        assertEquals(
            "tools.strict",
            OpenAiParameterFallback.rejectedAdjustment(
                "{\"message\":\"unsupported tools[0].function.strict\"}",
                toolsWire,
            ),
        )
    }

    @Test
    fun unsupportedMessageMustNameTheFieldAndMustNotGuess() {
        val wire = JSONObject("{\"stream_options\":{\"include_usage\":true}}")
        assertNull(
            OpenAiParameterFallback.rejectedAdjustment(
                "{\"message\":\"Invalid parameter: stream_options\"}",
                wire,
            ),
        )
        assertNull(
            OpenAiParameterFallback.rejectedAdjustment(
                "{\"message\":\"Unsupported parameter: mystery_option\"}",
                wire,
            ),
        )
        assertNull(
            OpenAiParameterFallback.rejectedAdjustment(
                "{\"code\":\"invalid_request_error\",\"param\":\"mystery_option\",\"message\":\"Unsupported parameter\"}",
                wire,
            ),
        )
        assertNull(
            OpenAiParameterFallback.rejectedAdjustment(
                "{\"code\":\"unsupported_parameter\",\"param\":\"stream_options_extra\"}",
                wire,
            ),
        )
    }

    @Test
    fun quotaAuthAndContextFailuresNeverBecomeParameterFallbacks() {
        val wire = JSONObject("{\"stream_options\":{\"include_usage\":true}}")
        val bodies = listOf(
            "{\"code\":\"insufficient_quota\",\"param\":\"stream_options\",\"message\":\"unsupported parameter\"}",
            "{\"code\":\"auth_error\",\"param\":\"stream_options\",\"message\":\"unsupported parameter\"}",
            "{\"code\":\"context_length_exceeded\",\"param\":\"stream_options\",\"message\":\"unsupported parameter\"}",
            "{\"code\":\"invalid_request_error\",\"param\":\"stream_options\",\"message\":\"context window is too long\"}",
            "{\"code\":\"invalid_request_error\",\"param\":\"stream_options\",\"message\":\"unsupported because of the API key\"}",
        )
        for (body in bodies) {
            assertNull(OpenAiParameterFallback.rejectedAdjustment(body, wire))
        }
    }

    @Test
    fun applyIncludeRemovesOnlyEncryptedContentAndIsIdempotent() {
        val wire = JSONObject(
            "{\"include\":[\"file_search\",\"reasoning.encrypted_content\",\"web_search\",\"reasoning.encrypted_content\"]}",
        )
        OpenAiParameterFallback.apply(wire, setOf("include.reasoning.encrypted_content"))
        assertEquals("[\"file_search\",\"web_search\"]", wire.getJSONArray("include").toString())
        OpenAiParameterFallback.apply(wire, setOf("include.reasoning.encrypted_content"))
        assertEquals("[\"file_search\",\"web_search\"]", wire.getJSONArray("include").toString())
    }

    @Test
    fun encryptedIncludeOnlyIsOmittedRatherThanSentAsAnEmptyUnsupportedField() {
        val wire = JSONObject("""{"include":["reasoning.encrypted_content"]}""")
        OpenAiParameterFallback.apply(wire, setOf("include.reasoning.encrypted_content"))
        assertFalse(wire.has("include"))
        OpenAiParameterFallback.apply(wire, setOf("include.reasoning.encrypted_content"))
        assertFalse(wire.has("include"))
    }

    @Test
    fun applyToolsStrictPreservesToolsFunctionsAndSchemas() {
        val wire = JSONObject(
            """
            {
              "tools":[
                {"type":"function","strict":true,"function":{"name":"one","strict":true,"parameters":{"type":"object"}}},
                {"type":"function","function":{"name":"two","parameters":{"type":"object"}}}
              ]
            }
            """.trimIndent(),
        )
        OpenAiParameterFallback.apply(wire, setOf("tools.strict"))
        val tools = wire.getJSONArray("tools")
        assertEquals(2, tools.length())
        assertFalse(tools.getJSONObject(0).has("strict"))
        assertFalse(tools.getJSONObject(0).getJSONObject("function").has("strict"))
        assertEquals("one", tools.getJSONObject(0).getJSONObject("function").getString("name"))
        assertTrue(tools.getJSONObject(0).getJSONObject("function").has("parameters"))
        assertEquals("two", tools.getJSONObject(1).getJSONObject("function").getString("name"))
        OpenAiParameterFallback.apply(wire, setOf("tools.strict"))
        assertEquals(2, wire.getJSONArray("tools").length())
    }

    @Test
    fun applyDoesNotDeleteProtectedRequestFieldsOrUnknownAdjustments() {
        val wire = JSONObject(
            """
            {
              "model":"gpt-test",
              "messages":[{"role":"user","content":"history"}],
              "input":"keep input",
              "tools":[{"type":"function","function":{"name":"keep","parameters":{"type":"object"}}}],
              "store":true,
              "temperature":0.2,
              "reasoning":{"effort":"high","summary":"short"},
              "stream_options":{"include_usage":true},
              "prompt_cache_key":"cache",
              "prompt_cache_retention":"24h",
              "parallel_tool_calls":true
            }
            """.trimIndent(),
        )
        OpenAiParameterFallback.apply(
            wire,
            setOf(
                "stream_options",
                "prompt_cache_key",
                "prompt_cache_retention",
                "parallel_tool_calls",
                "reasoning.summary",
                "model",
                "messages",
                "input",
                "tools",
                "store",
                "temperature",
                "reasoning.effort",
                "unknown",
            ),
        )
        assertEquals("gpt-test", wire.getString("model"))
        assertEquals("history", wire.getJSONArray("messages").getJSONObject(0).getString("content"))
        assertEquals("keep input", wire.getString("input"))
        assertTrue(wire.has("tools"))
        assertTrue(wire.has("store"))
        assertEquals(0.2, wire.getDouble("temperature"), 0.0)
        assertEquals("high", wire.getJSONObject("reasoning").getString("effort"))
        assertFalse(wire.getJSONObject("reasoning").has("summary"))
        assertFalse(wire.has("stream_options"))
        assertFalse(wire.has("prompt_cache_key"))
        assertFalse(wire.has("prompt_cache_retention"))
        assertFalse(wire.has("parallel_tool_calls"))
    }

    @Test
    fun malformedAndBareUnknown400ResponsesReturnNullWithoutMutation() {
        val wire = JSONObject("{\"stream_options\":{\"include_usage\":true}}")
        val original = wire.toString()
        assertNull(OpenAiParameterFallback.rejectedAdjustment("not json", wire))
        assertNull(OpenAiParameterFallback.rejectedAdjustment("[]", wire))
        assertNull(OpenAiParameterFallback.rejectedAdjustment("{\"status\":400}", wire))
        assertEquals(original, wire.toString())
    }

    @Test
    fun rejectedAdjustmentDoesNotMutateTheBuiltWire() {
        val wire = JSONObject(
            "{\"include\":[\"file_search\",\"reasoning.encrypted_content\"],\"tools\":[{\"strict\":true,\"function\":{\"name\":\"keep\"}}]}" ,
        )
        val original = wire.toString()
        assertEquals(
            "include.reasoning.encrypted_content",
            OpenAiParameterFallback.rejectedAdjustment(
                "{\"error\":{\"type\":\"UNSUPPORTED_VALUE\",\"param\":\"include\"}}",
                wire,
            ),
        )
        assertEquals(original, wire.toString())
    }
}
