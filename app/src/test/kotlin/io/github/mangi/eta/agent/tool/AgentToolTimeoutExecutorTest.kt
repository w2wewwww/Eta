package io.github.mangi.eta.agent.tool

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.runtime.AgentRunCancelledException
import io.github.mangi.eta.agent.runtime.AgentRunController
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AgentToolTimeoutExecutorTest {
    private fun call(name: String = "test", args: String = "{}") = AgentModelClient.ToolCall("id-$name", name, args)

    @Test fun successfulCallPreservesResultAndDoesNotReplay() {
        val count = AtomicInteger()
        val expected = AgentModelClient.ToolResult("ok")
        val executor = AgentToolTimeoutExecutor({ count.incrementAndGet(); expected }, timeoutSeconds = { 2 })
        assertSame(expected, executor.execute(call()))
        assertEquals(1, count.get())
    }

    @Test fun timeoutCancelsOnlyThisCallAndKeepsTheParentRunAlive() {
        val controller = AgentRunController()
        val cancelled = CountDownLatch(1)
        val executor = AgentToolTimeoutExecutor({
            val binding = AgentToolExecutionContext.onCancel { cancelled.countDown() }
            try { Thread.sleep(10_000); AgentModelClient.ToolResult("late") }
            finally { binding.close() }
        }, controller, { 1 })
        val result = JSONObject(executor.execute(call()).content)
        assertEquals("TOOL_TIMEOUT", result.getString("code"))
        assertFalse(result.getBoolean("ok"))
        assertFalse(controller.isCancelled)
        assertTrue(cancelled.await(1, TimeUnit.SECONDS))
    }

    @Test fun explicitShorterNativeTimeoutIsPreservedAndLargerOneIsCapped() {
        val seen = mutableListOf<Long>()
        val executor = AgentToolTimeoutExecutor({ seen += JSONObject(it.argumentsJson).getLong("timeout_ms"); AgentModelClient.ToolResult("ok") }, timeoutSeconds = { 2 })
        executor.execute(call("terminal", "{\"timeout_ms\":500}"))
        executor.execute(call("terminal", "{\"timeout_ms\":9000}"))
        assertEquals(listOf(500L, 2000L), seen)
    }

    @Test fun disabledDeadlineRunsDirectlyWithoutInventingANativeTimeout() {
        val caller = Thread.currentThread()
        val executor = AgentToolTimeoutExecutor({
            assertSame(caller, Thread.currentThread())
            assertFalse(JSONObject(it.argumentsJson).has("timeout_ms"))
            AgentModelClient.ToolResult("ok")
        }, timeoutSeconds = { 0 })
        assertEquals("ok", executor.execute(call("terminal")).content)
    }

    @Test fun workerFailuresAreNotMaskedAsTimeouts() {
        val failure = IllegalArgumentException("expected")
        val executor = AgentToolTimeoutExecutor({ throw failure }, timeoutSeconds = { 2 })
        try { executor.execute(call()); fail("Expected delegate failure") }
        catch (actual: IllegalArgumentException) { assertSame(failure, actual) }
    }

    @Test fun nestedBoundaryDoesNotDoubleDispatchOrChangeArguments() {
        val count = AtomicInteger()
        val raw = AgentModelClient.ToolExecutor { count.incrementAndGet(); AgentModelClient.ToolResult(it.argumentsJson) }
        val inner = AgentToolTimeoutExecutor(raw, timeoutSeconds = { 1 })
        val outer = AgentToolTimeoutExecutor(inner, timeoutSeconds = { 2 })
        assertEquals("{}", outer.execute(call()).content)
        assertEquals(1, count.get())
    }

    @Test fun preCancelledRunCannotStartATool() {
        val controller = AgentRunController().apply { cancel() }
        val count = AtomicInteger()
        val executor = AgentToolTimeoutExecutor({ count.incrementAndGet(); AgentModelClient.ToolResult("ok") }, controller, { 1 })
        try { executor.execute(call()); fail("Expected cancellation") }
        catch (_: AgentRunCancelledException) { assertEquals(0, count.get()) }
    }

    @Test fun backgroundJobLifetimeIsPreservedWhenExplicitlySet() {
        val executor = AgentToolTimeoutExecutor({
            assertEquals(0L, JSONObject(it.argumentsJson).getLong("timeout_ms"))
            AgentModelClient.ToolResult("ok")
        }, timeoutSeconds = { 2 })
        executor.execute(call("terminal_job", "{\"action\":\"start\",\"timeout_ms\":0}"))
    }

    @Test fun newBackgroundJobsUseTheConfiguredDefaultLifetime() {
        val executor = AgentToolTimeoutExecutor({ AgentModelClient.ToolResult(JSONObject(it.argumentsJson).getLong("timeout_ms").toString()) }, timeoutSeconds = { 2 })
        assertEquals("2000", executor.execute(call("terminal_job", "{\"action\":\"start\"}")).content)
    }
}
