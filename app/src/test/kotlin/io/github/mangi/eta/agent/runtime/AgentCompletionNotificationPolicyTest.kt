package io.github.mangi.eta.agent.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeWire
import io.github.mangi.eta.agent.runtime.archive.AgentExternalArchivePayload

class AgentCompletionNotificationPolicyTest {

    private val uiPayload = """{"type":"agent_ui_handoff","version":1,"conversationId":"conv-42"}"""

    private fun archivePayload(key: String = "key-1"): String =
        AgentExternalArchivePayload(
            userText = "帮我查天气",
            conversationKey = key,
            title = "外部助手",
        ).toJson()

    @Test
    fun backgroundChatSuccessIsEligible() {
        assertTrue(
            AgentCompletionNotificationPolicy.shouldNotify(
                operation = AgentRuntimeWire.OP_CHAT,
                ok = true,
                handoffSource = AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE,
                uiConversationId = "conv-42",
                archiveSource = null,
                archiveKey = null,
                featureEnabled = true,
                etaInForeground = false,
            )
        )
    }

    @Test
    fun foregroundSuppressesNotification() {
        assertTrue(
            !AgentCompletionNotificationPolicy.shouldNotify(
                operation = AgentRuntimeWire.OP_CHAT,
                ok = true,
                handoffSource = AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE,
                uiConversationId = "conv-42",
                archiveSource = null,
                archiveKey = null,
                featureEnabled = true,
                etaInForeground = true,
            )
        )
    }

    @Test
    fun scheduledTaskHandoffIsSuppressed() {
        assertTrue(
            !AgentCompletionNotificationPolicy.shouldNotify(
                operation = AgentRuntimeWire.OP_CHAT,
                ok = true,
                handoffSource = AgentRuntimeWire.SCHEDULED_TASK_HANDOFF_SOURCE,
                uiConversationId = null,
                archiveSource = "scheduled_task",
                archiveKey = "key-1",
                featureEnabled = true,
                etaInForeground = false,
            )
        )
    }

    @Test
    fun mindPulseKeepsItsIndependentNotificationPolicy() {
        assertTrue(!AgentCompletionNotificationPolicy.shouldNotify(
            operation = AgentRuntimeWire.OP_CHAT,
            ok = true,
            handoffSource = AgentRuntimeWire.ETA_MIND_PULSE_HANDOFF_SOURCE,
            uiConversationId = null,
            archiveSource = AgentRuntimeWire.ETA_MIND_PULSE_HANDOFF_SOURCE,
            archiveKey = "mind-result-1",
            featureEnabled = true,
            etaInForeground = false,
        ))
    }

    @Test
    fun failedCancelledOrTimedOutResultsAreSuppressed() {
        assertTrue(
            !AgentCompletionNotificationPolicy.shouldNotify(
                operation = AgentRuntimeWire.OP_CHAT,
                ok = false,
                handoffSource = AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE,
                uiConversationId = "conv-42",
                archiveSource = null,
                archiveKey = null,
                featureEnabled = true,
                etaInForeground = false,
            )
        )
    }

    @Test
    fun nonChatOperationsAreSuppressed() {
        for (operation in listOf(AgentRuntimeWire.OP_COMPACT, AgentRuntimeWire.OP_REWRITE_REPLY, "unknown")) {
            assertTrue(
                !AgentCompletionNotificationPolicy.shouldNotify(
                    operation = operation,
                    ok = true,
                    handoffSource = AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE,
                    uiConversationId = "conv-42",
                    archiveSource = null,
                    archiveKey = null,
                    featureEnabled = true,
                    etaInForeground = false,
                )
            )
        }
    }

    @Test
    fun disabledFeatureSuppressesNotification() {
        assertTrue(
            !AgentCompletionNotificationPolicy.shouldNotify(
                operation = AgentRuntimeWire.OP_CHAT,
                ok = true,
                handoffSource = AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE,
                uiConversationId = "conv-42",
                archiveSource = null,
                archiveKey = null,
                featureEnabled = false,
                etaInForeground = false,
            )
        )
    }

    @Test
    fun missingHandoffFallsBackToUiTarget() {
        assertTrue(
            AgentCompletionNotificationPolicy.shouldNotify(
                operation = AgentRuntimeWire.OP_CHAT,
                ok = true,
                handoffSource = null,
                uiConversationId = "run:fallback",
                archiveSource = null,
                archiveKey = null,
                featureEnabled = true,
                etaInForeground = false,
            )
        )
    }

    @Test
    fun uiHandoffParsesConversationTarget() {
        val target = AgentCompletionNotificationPolicy.targetFromHandoff(
            AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE,
            uiPayload,
        )
        assertEquals(AgentCompletionNotificationPolicy.Target.Conversation("conv-42"), target)
    }

    @Test
    fun missingHandoffWithoutPayloadHasNoTarget() {
        assertNull(AgentCompletionNotificationPolicy.targetFromHandoff(null, null))
        assertNull(AgentCompletionNotificationPolicy.targetFromHandoff(null, ""))
    }

    @Test
    fun uiHandoffWithoutConversationIdHasNoTarget() {
        val target = AgentCompletionNotificationPolicy.targetFromHandoff(
            AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE,
            """{"type":"agent_ui_handoff","version":1}""",
        )
        assertNull(target)
    }

    @Test
    fun malformedPayloadHasNoTarget() {
        assertNull(AgentCompletionNotificationPolicy.targetFromHandoff(
            AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE, "{not-json"))
        assertNull(AgentCompletionNotificationPolicy.targetFromHandoff(
            "some_external_source", "not-the-archive-payload"))
    }

    @Test
    fun externalHandoffParsesArchivedTarget() {
        val payload = archivePayload("key-77")
        val target = AgentCompletionNotificationPolicy.targetFromHandoff(
            "assistant_plugin",
            payload,
        )
        assertEquals(
            AgentCompletionNotificationPolicy.Target.Archived("assistant_plugin", "key-77"),
            target,
        )
    }

    @Test
    fun voiceHandoffParsesArchivedTarget() {
        val target = AgentCompletionNotificationPolicy.targetFromHandoff(
            AgentRuntimeWire.ETA_VOICE_HANDOFF_SOURCE,
            archivePayload("voice-key"),
        )
        assertEquals(
            AgentCompletionNotificationPolicy.Target.Archived(AgentRuntimeWire.ETA_VOICE_HANDOFF_SOURCE, "voice-key"),
            target,
        )
    }
}
