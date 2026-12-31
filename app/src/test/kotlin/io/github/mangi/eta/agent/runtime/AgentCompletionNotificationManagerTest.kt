package io.github.mangi.eta.agent.runtime

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import io.github.mangi.eta.agent.runtime.archive.AgentExternalArchivePayload
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeWire
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.ui.MainActivity
import org.junit.After
import org.junit.Before
import io.github.mangi.eta.R
import io.github.mangi.eta.core.AppStrings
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

    @Before
    fun setUp() {
        AppStrings.init(context)
        AgentCompletionNotificationManager.clearDedupStateForTesting()
        context.getSystemService(NotificationManager::class.java).cancelAll()
        setFeature(true)
    }

    @After
    fun tearDown() {
        context.getSystemService(NotificationManager::class.java).cancelAll()
        AgentCompletionNotificationManager.clearDedupStateForTesting()
        AppStrings.resetForTest()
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
    fun failedResultPostsFailureTitleAndOpensOriginalConversation() {
        val posted = AgentCompletionNotificationManager.notifyIfEligible(
            context = context,
            result = runResult(ok = false).copy(error = "private failure reason", upstreamError = "private raw response"),
            handoffSource = AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE,
            handoffPayload = uiHandoffPayload("conv-failed"),
            etaInForeground = false,
        )
        assertTrue(posted)
        val notification = activeNotifications().single().notification
        assertEquals(context.getString(R.string.agent_completion_failure_title),
            notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString())
        assertEquals(context.getString(R.string.agent_completion_failure_text),
            notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString())
        assertFalse(notification.extras.toString().contains("private failure reason"))
        assertFalse(notification.extras.toString().contains("private raw response"))
        assertEquals(Notification.VISIBILITY_PRIVATE, notification.visibility)
        val intent = shadowOf(notification.contentIntent).savedIntent
        assertEquals(MainActivity.ACTION_OPEN_CONVERSATION_ID, intent.action)
        assertEquals("conv-failed", intent.getStringExtra(MainActivity.EXTRA_CONVERSATION_ID))
    }

    @Test
    fun successAndFailureAreBothNotifiedButUseDifferentTitles() {
        for (ok in listOf(true, false)) {
            val id = if (ok) "outcome-success" else "outcome-failure"
            assertTrue(AgentCompletionNotificationManager.notifyIfEligible(
                context, runResult(id, ok), AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE,
                uiHandoffPayload(), etaInForeground = false,
            ))
        }
        val titles = activeNotifications().map {
            it.notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        }.toSet()
        assertEquals(setOf(context.getString(R.string.agent_completion_title),
            context.getString(R.string.agent_completion_failure_title)), titles)
    }

    @Test
    fun successFailureTimeoutAndCancellationSessionTerminalsAllNotifyExactlyOnce() {
        val delivered = mutableListOf<AgentRuntimeWire.RunResult>()
        for (outcome in listOf("success", "failure", "timeout", "cancelled")) {
            val runId = "session-$outcome"
            val session = AgentRuntimeSession(
                runId = runId,
                resultSink = delivered::add,
                beforeTerminalPublish = { result ->
                    assertTrue(AgentCompletionNotificationManager.notifyIfEligible(
                        context, result, AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE,
                        uiHandoffPayload("conv-$outcome"), etaInForeground = false,
                    ))
                },
            )
            if (outcome == "cancelled") {
                assertTrue(session.cancel("Stopped"))
            } else {
                assertTrue(session.complete(runResult(runId, outcome == "success").copy(
                    error = if (outcome == "success") null else "$outcome private detail",
                )))
            }
            assertFalse(session.complete(runResult(runId)))
            assertFalse(session.cancel("duplicate"))
        }
        assertEquals(4, delivered.size)
        assertEquals(4, activeNotifications().size)
        assertEquals(1, delivered.count { it.ok })
        assertEquals(3, activeNotifications().count {
            it.notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ==
                context.getString(R.string.agent_completion_failure_title)
        })
    }

    @Test
    fun failedDuplicateRunDoesNotAlertAgainOrChangeItsOutcome() {
        val result = runResult("failed-duplicate", ok = false)
        assertTrue(AgentCompletionNotificationManager.notifyIfEligible(
            context, result, AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE, uiHandoffPayload(), false,
        ))
        assertFalse(AgentCompletionNotificationManager.notifyIfEligible(
            context, result.copy(ok = true), AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE, uiHandoffPayload(), false,
        ))
        assertEquals(1, activeNotifications().size)
        assertEquals(context.getString(R.string.agent_completion_failure_title),
            activeNotifications().single().notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString())
    }

    @Test
    fun failuresStillRespectForegroundSwitchAndIndependentBackgroundSources() {
        val failed = runResult("filtered-failure", ok = false)
        assertFalse(AgentCompletionNotificationManager.notifyIfEligible(
            context, failed, AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE, uiHandoffPayload(), true,
        ))
        setFeature(false)
        assertFalse(AgentCompletionNotificationManager.notifyIfEligible(
            context, failed, AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE, uiHandoffPayload(), false,
        ))
        setFeature(true)
        val external = AgentExternalArchivePayload("background request", "background-key", "background").toJson()
        for (source in listOf(AgentRuntimeWire.SCHEDULED_TASK_HANDOFF_SOURCE, AgentRuntimeWire.ETA_MIND_PULSE_HANDOFF_SOURCE)) {
            assertFalse(AgentCompletionNotificationManager.notifyIfEligible(context, failed, source, external, false))
        }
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
        // Notification copy is generic even when the model output contains private content.
        val text = notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        assertEquals(context.getString(R.string.agent_completion_text), text)
        assertEquals(Notification.VISIBILITY_PRIVATE, notification.visibility)
    }
}
