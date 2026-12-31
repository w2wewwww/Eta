package io.github.mangi.eta.agent.runtime

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import io.github.mangi.eta.agent.runtime.archive.AgentExternalArchivePayload
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeWire
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.ui.MainActivity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AgentCompletionNotificationManagerTest {
    private val context = RuntimeEnvironment.getApplication()

    @After
    fun tearDown() {
        AgentCompletionNotificationManager.clearDedupStateForTesting()
    }

    private fun runResult(
        runId: String = "run-1",
        ok: Boolean = true,
        operation: String = AgentRuntimeWire.OP_CHAT,
    ) = AgentRuntimeWire.RunResult(runId = runId, ok = ok, content = "", operation = operation)

    private fun uiHandoffPayload(conversationId: String = "conv-1"): String =
        """{"type":"agent_ui_handoff","version":1,"conversationId":"$conversationId"}"""

    private fun setFeature(enabled: Boolean) {
        Prefs.initLocal(context)
        Prefs.localAgentPreferences()!!
            .edit()
            .putBoolean(Prefs.Keys.AGENT_COMPLETION_NOTIFICATIONS, enabled)
            .commit()
    }

    private fun activeNotifications() =
        context.getSystemService(NotificationManager::class.java).activeNotifications

    @Test
    fun backgroundChatSuccessPostsNotificationWithConversationIntent() {
        setFeature(true)
        val posted = AgentCompletionNotificationManager.notifyIfEligible(
            context = context,
            result = runResult(),
            handoffSource = AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE,
            handoffPayload = uiHandoffPayload("conv-7"),
            etaInForeground = false,
        )
        assertTrue(posted)
        val notification = activeNotifications().single().notification
        val savedIntent = shadowOf(notification.contentIntent).savedIntent
        assertEquals(MainActivity.ACTION_OPEN_CONVERSATION_ID, savedIntent.action)
        assertEquals("conv-7", savedIntent.getStringExtra(MainActivity.EXTRA_CONVERSATION_ID))
    }

    @Test
    fun foregroundRunDoesNotPost() {
        setFeature(true)
        val posted = AgentCompletionNotificationManager.notifyIfEligible(
            context = context,
            result = runResult(),
            handoffSource = AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE,
            handoffPayload = uiHandoffPayload(),
            etaInForeground = true,
        )
        assertFalse(posted)
        assertTrue(activeNotifications().isEmpty())
    }

    @Test
    fun scheduledHandoffDoesNotPost() {
        setFeature(true)
        val payload = AgentExternalArchivePayload(
            userText = "定时任务",
            conversationKey = "key-1",
            title = "定时任务",
        ).toJson()
        val posted = AgentCompletionNotificationManager.notifyIfEligible(
            context = context,
            result = runResult(),
            handoffSource = AgentRuntimeWire.SCHEDULED_TASK_HANDOFF_SOURCE,
            handoffPayload = payload,
            etaInForeground = false,
        )
        assertFalse(posted)
        assertTrue(activeNotifications().isEmpty())
    }

    @Test
    fun failedResultDoesNotPost() {
        setFeature(true)
        val posted = AgentCompletionNotificationManager.notifyIfEligible(
            context = context,
            result = runResult(ok = false),
            handoffSource = AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE,
            handoffPayload = uiHandoffPayload(),
            etaInForeground = false,
        )
        assertFalse(posted)
        assertTrue(activeNotifications().isEmpty())
    }

    @Test
    fun compactOperationDoesNotPost() {
        setFeature(true)
        val posted = AgentCompletionNotificationManager.notifyIfEligible(
            context = context,
            result = runResult(operation = AgentRuntimeWire.OP_COMPACT),
            handoffSource = AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE,
            handoffPayload = uiHandoffPayload(),
            etaInForeground = false,
        )
        assertFalse(posted)
        assertTrue(activeNotifications().isEmpty())
    }

    @Test
    fun disabledFeatureDoesNotPost() {
        setFeature(false)
        val posted = AgentCompletionNotificationManager.notifyIfEligible(
            context = context,
            result = runResult(),
            handoffSource = AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE,
            handoffPayload = uiHandoffPayload(),
            etaInForeground = false,
        )
        assertFalse(posted)
        assertTrue(activeNotifications().isEmpty())
    }

    @Test
    fun sameRunIdIsNotifiedOnlyOnce() {
        setFeature(true)
        val first = AgentCompletionNotificationManager.notifyIfEligible(
            context = context,
            result = runResult(runId = "dup-run"),
            handoffSource = AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE,
            handoffPayload = uiHandoffPayload(),
            etaInForeground = false,
        )
        val second = AgentCompletionNotificationManager.notifyIfEligible(
            context = context,
            result = runResult(runId = "dup-run"),
            handoffSource = AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE,
            handoffPayload = uiHandoffPayload(),
            etaInForeground = false,
        )
        assertTrue(first)
        assertFalse(second)
    }

    @Test
    fun archivedHandoffPostsArchivedConversationIntent() {
        setFeature(true)
        val payload = AgentExternalArchivePayload(
            userText = "外部助手请求",
            conversationKey = "external-key",
            title = "外部助手",
        ).toJson()
        val posted = AgentCompletionNotificationManager.notifyIfEligible(
            context = context,
            result = runResult(runId = "arch-run"),
            handoffSource = "assistant_plugin",
            handoffPayload = payload,
            etaInForeground = false,
        )
        assertTrue(posted)
        val notification = activeNotifications().single().notification
        val savedIntent = shadowOf(notification.contentIntent).savedIntent
        assertEquals(MainActivity.ACTION_OPEN_ARCHIVED_CONVERSATION, savedIntent.action)
        assertEquals("assistant_plugin", savedIntent.getStringExtra(MainActivity.EXTRA_HANDOFF_SOURCE))
        assertEquals("external-key", savedIntent.getStringExtra(MainActivity.EXTRA_CONVERSATION_KEY))
    }

    @Test
    fun notificationTextIsGenericAndPrivate() {
        setFeature(true)
        AgentCompletionNotificationManager.notifyIfEligible(
            context = context,
            result = runResult(runId = "privacy-run"),
            handoffSource = AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE,
            handoffPayload = uiHandoffPayload("conv-privacy"),
            etaInForeground = false,
        )
        val notification = activeNotifications().single().notification
        // 不泄露回复正文：内容仅为通用提示文案（资源缺失时回退代码内文案，两者都含"结果/完成"）。
        val text = notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        assertTrue(text.contains("结果") || text.contains("完成"))
        assertEquals(Notification.VISIBILITY_PRIVATE, notification.visibility)
    }
}
