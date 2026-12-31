package io.github.mangi.eta.agent.tool

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.runtime.AgentRunCancelledException
import io.github.mangi.eta.agent.runtime.AgentRunController
import java.util.concurrent.CancellationException
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject

/** A call-scoped cancellation boundary. It never stops the app or cancels an unrelated run. */
internal object AgentToolExecutionContext {
    internal class Scope(val callId: String, val name: String, val timeoutMillis: Long) {
        private val deadline = if (timeoutMillis > 0) System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis) else 0L
        private val cancelled = AtomicBoolean(false)
        private val cancellationHooks = CopyOnWriteArraySet<() -> Unit>()

        fun remainingMillis(): Long = if (deadline == 0L) 0L else
            TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()).coerceAtLeast(1L)

        fun throwIfCancelled() {
            if (cancelled.get() || Thread.currentThread().isInterrupted) throw AgentRunCancelledException()
        }

        fun onCancel(block: () -> Unit): AutoCloseable {
            val invoked = AtomicBoolean(false)
            val hook = { if (invoked.compareAndSet(false, true)) block() }
            cancellationHooks.add(hook)
            if (cancelled.get()) runCatching(hook)
            return AutoCloseable { cancellationHooks.remove(hook) }
        }

        fun cancel() {
            if (cancelled.compareAndSet(false, true)) cancellationHooks.forEach { runCatching(it) }
        }
    }

    private val current = ThreadLocal<Scope?>()
    internal fun scope(): Scope? = current.get()

    internal fun <T> within(scope: Scope, block: () -> T): T {
        val previous = current.get()
        current.set(scope)
        return try {
            scope.throwIfCancelled()
            block()
        } finally {
            if (previous == null) current.remove() else current.set(previous)
        }
    }

    fun throwIfCancelled() { current.get()?.throwIfCancelled() }
    fun onCancel(block: () -> Unit): AutoCloseable = current.get()?.onCancel(block) ?: AutoCloseable {}

    /** Internal I/O defaults may be extended by the configured call budget, but never beyond its deadline. */
    fun timeoutMillis(fallback: Long): Long = current.get()?.remainingMillis()?.takeIf { it > 0 } ?: fallback
}

/** Applies to every model tool, including routing, MCP, image generation and delegated agents. */
internal class AgentToolTimeoutExecutor(
    private val delegate: AgentModelClient.ToolExecutor,
    private val controller: AgentRunController? = null,
    private val timeoutSeconds: (AgentModelClient.ToolCall) -> Int = { AgentToolTimeouts.timeoutSeconds(it) },
) : AgentModelClient.ToolExecutor {
    override fun execute(toolCall: AgentModelClient.ToolCall): AgentModelClient.ToolResult {
        controller?.throwIfCancelled()
        AgentToolExecutionContext.throwIfCancelled()
        val parent = AgentToolExecutionContext.scope()
        // Local tools and Eta's MCP host can also use this boundary; do not time the same call twice.
        if (parent?.callId == toolCall.id && parent.name == toolCall.name) return delegate.execute(toolCall)
        val configuredMillis = timeoutSeconds(toolCall).coerceIn(0, 86_400) * 1_000L
        val parentMillis = parent?.remainingMillis() ?: 0L
        val budget = when {
            configuredMillis == 0L -> parentMillis
            parentMillis == 0L -> configuredMillis
            else -> minOf(configuredMillis, parentMillis)
        }
        val scope = AgentToolExecutionContext.Scope(toolCall.id, toolCall.name, budget)
        val parentBinding = parent?.onCancel(scope::cancel)
        val preparedCall = nativeTimeoutArguments(toolCall, budget)
        if (budget == 0L) {
            return try { AgentToolExecutionContext.within(scope) { delegate.execute(preparedCall) } }
            finally { parentBinding?.close() }
        }
        val finished = CountDownLatch(1)
        val task = FutureTask {
            AgentToolExecutionContext.within(scope) { delegate.execute(preparedCall) }
        }
        val runBinding = controller?.register {
            scope.cancel()
            task.cancel(true)
        }
        val nestedBinding = parent?.onCancel { task.cancel(true) }
        return try {
            workers.execute {
                try { task.run() }
                finally {
                    finished.countDown()
                    // Only this owned worker's interruption is cleared, never the calling thread's.
                    Thread.interrupted()
                }
            }
            task.get(scope.remainingMillis(), TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            scope.cancel()
            task.cancel(true)
            val stopped = awaitCleanup(finished)
            controller?.throwIfCancelled()
            failure(toolCall, "TOOL_TIMEOUT", budget, stopped,
                "工具已达到设置中的单次时限，已请求取消。可能已有操作生效；请先检查实际状态，不要直接重试。")
        } catch (_: RejectedExecutionException) {
            scope.cancel()
            task.cancel(true)
            failure(toolCall, "TOOL_EXECUTION_BUSY", budget, true, "工具工作线程已满，本次工具未执行。")
        } catch (failure: ExecutionException) {
            throw failure.cause ?: failure
        } catch (_: CancellationException) {
            scope.cancel()
            controller?.throwIfCancelled()
            throw AgentRunCancelledException()
        } catch (_: InterruptedException) {
            scope.cancel()
            task.cancel(true)
            Thread.currentThread().interrupt()
            throw AgentRunCancelledException()
        } finally {
            runBinding?.close()
            nestedBinding?.close()
            parentBinding?.close()
        }
    }

    private fun awaitCleanup(finished: CountDownLatch): Boolean = try {
        finished.await(1_000L, TimeUnit.MILLISECONDS)
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        false
    }

    private fun failure(
        call: AgentModelClient.ToolCall, code: String, timeout: Long, stopped: Boolean, message: String,
    ) = AgentModelClient.ToolResult(JSONObject()
        .put("ok", false).put("tool", call.name).put("code", code)
        .put("timeout_ms", timeout).put("execution_state", if (stopped) "stopped" else "unconfirmed")
        .put("message", message).toString())

    private fun nativeTimeoutArguments(call: AgentModelClient.ToolCall, budget: Long): AgentModelClient.ToolCall {
        if (call.name !in nativeTimeoutTools && call.name != "terminal_job") return call
        return runCatching {
            val args = JSONObject(call.argumentsJson)
            if (call.name == "terminal_job") {
                // A new detached job gets the configured default, while an explicit lifetime
                // (including 0) and every already-running job are left untouched.
                when (args.optString("action")) {
                    "start" -> if (!args.has("timeout_ms")) args.put("timeout_ms", budget)
                    "wait" -> if (!args.has("wait_ms") && budget > 0L) args.put("wait_ms", budget)
                }
            } else if (budget > 0L) {
                val requested = (args.opt("timeout_ms") as? Number)?.toLong()?.takeIf { it > 0 }
                args.put("timeout_ms", minOf(requested ?: budget, budget))
            } else return@runCatching call
            call.copy(argumentsJson = args.toString())
        }.getOrDefault(call)
    }

    private companion object {
        val nativeTimeoutTools = setOf("terminal", "browser_use", "wait_for_text", "wait_for_package")
        val workerIds = AtomicInteger()
        // No unbounded queue and no process termination; stuck non-cooperative calls cannot grow without bound.
        val workers = ThreadPoolExecutor(0, 64, 30L, TimeUnit.SECONDS, SynchronousQueue<Runnable>(),
            { command -> Thread(command, "eta-tool-${workerIds.incrementAndGet()}").apply { isDaemon = true } })
    }
}
