package io.github.mangi.eta.agent.runtime.archive

import android.content.Context
import io.github.mangi.eta.agent.model.AgentContextSnapshot
import io.github.mangi.eta.agent.model.AgentConversationCodec
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.AgentToolBatchRecovery
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.db.RuntimeInFlightEventEntity
import io.github.mangi.eta.data.db.RuntimeInFlightRunEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import io.github.mangi.eta.agent.runtime.AgentRuntimeProcessIdentity
import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import io.github.mangi.eta.agent.runtime.ipc.AgentEventJsonCodec
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeWire
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.json.JSONObject

/**
 * 在途 run 的 UI 事件、完整脱敏 transcript 与模型上下文快照。
 * 三者用途独立；配置和密钥不落盘，敏感工具原始数据由会话 codec 过滤。
 */
internal object AgentRunCheckpointStore {
    private val recoveryJson = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    data class RecoveryRequest(
        val prompt: String,
        val config: AgentModelClient.ModelConfig,
        val history: List<AgentModelClient.ConversationMessage>,
        val modelSessionId: String,
        val operation: String,
        val rewriteTargetMessageId: String?,
        val assistantScreenContext: String,
    )

    data class Checkpoint(
        val runId: String,
        val ownerInstanceId: String,
        val handoff: AgentRuntimeWire.EntryHandoff,
        val events: List<AgentEvent>,
        val createdAt: Long,
        val updatedAt: Long,
        val contextSnapshot: AgentContextSnapshot? = null,
        val operation: String = AgentRuntimeWire.OP_CHAT,
        val transcript: List<AgentModelClient.ConversationMessage> = emptyList(),
        val rewriteTargetMessageId: String? = null,
        val recoveryRequestJson: String = "",
        val pendingInteractionJson: String = "",
        val phase: String = "running",
    )

    fun start(
        context: Context,
        request: AgentRuntimeWire.RunRequest,
        ownerInstanceId: String = AgentRuntimeProcessIdentity.id,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        val handoff = request.handoff ?: return false
        if (handoff.source != AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE) return false
        val runId = request.runId.takeIf(String::isNotBlank) ?: return false
        runBlocking(Dispatchers.IO) {
            EtaDatabase.get(context.applicationContext).runtimeRunDao().replaceInFlightRun(
                RuntimeInFlightRunEntity(
                    runId = runId,
                    ownerInstanceId = ownerInstanceId,
                    operation = request.operation,
                    rewriteTargetMessageId = request.rewriteTargetMessageId,
                    handoffId = handoff.id,
                    handoffSource = handoff.source,
                    handoffPayload = handoff.payload,
                    dismissEntrySurface = handoff.dismissEntrySurfaceOnForegroundOperation,
                    recoveryRequestJson = recoveryRequestJson(request),
                    phase = "running",
                    createdAt = now,
                    updatedAt = now,
                )
            )
        }
        return true
    }

    private fun recoveryRequestJson(request: AgentRuntimeWire.RunRequest): String {
        val redactedConfig = request.config.copy(apiKey = "")
        return JSONObject()
            .put("prompt", request.prompt)
            .put("config_json", recoveryJson.encodeToString(redactedConfig))
            .put("history_json", AgentConversationCodec.encodeTranscriptForStorage(
                request.history + listOfNotNull(
                    request.prompt.takeIf { it.isNotBlank() || request.images.isNotEmpty() }?.let {
                        AgentModelClient.buildUserHistoryMessage(it, request.images)
                            .copy(messageId = "user-${request.runId}")
                    }
                )
            ))
            .put("model_session_id", request.modelSessionId)
            .put("operation", request.operation)
            .put("rewrite_target_message_id", request.rewriteTargetMessageId)
            .put("assistant_screen_context", request.assistantScreenContext)
            .toString()
    }

    fun append(
        context: Context,
        runId: String,
        sortIndex: Int,
        event: AgentEvent,
        now: Long = System.currentTimeMillis(),
    ) {
        val durableEvent = event.recoveryProjection() ?: return
        runBlocking(Dispatchers.IO) {
            EtaDatabase.get(context.applicationContext).runtimeRunDao().appendInFlightEvent(
                event = RuntimeInFlightEventEntity(
                    runId = runId,
                    sortIndex = sortIndex,
                    eventJson = AgentEventJsonCodec.encode(durableEvent),
                ),
                updatedAt = now,
            )
        }
    }

    /** 返回所有未确认 run；是否 active 或已完成由恢复协调器结合 Runtime 状态判断。 */
    fun list(context: Context): List<Checkpoint> =
        runBlocking(Dispatchers.IO) {
            EtaDatabase.get(context.applicationContext)
                .runtimeRunDao()
                .inFlightRuns()
                .asSequence()
                .map { stored ->
                    Checkpoint(
                        runId = stored.run.runId,
                        ownerInstanceId = stored.run.ownerInstanceId,
                        contextSnapshot = AgentContextSnapshot.decode(stored.run.contextSnapshotJson),
                        operation = stored.run.operation,
                        rewriteTargetMessageId = stored.run.rewriteTargetMessageId,
                        transcript = if (stored.run.phase == "waiting_for_user") {
                            AgentConversationCodec.decodeTranscript(stored.run.transcriptJson)
                        } else {
                            AgentToolBatchRecovery.completeInterrupted(AgentConversationCodec.decodeTranscript(stored.run.transcriptJson))
                        },
                        handoff = AgentRuntimeWire.EntryHandoff(
                            id = stored.run.handoffId,
                            source = stored.run.handoffSource,
                            payload = stored.run.handoffPayload,
                            dismissEntrySurfaceOnForegroundOperation =
                                stored.run.dismissEntrySurface,
                        ),
                        events = stored.events
                            .sortedBy { it.sortIndex }
                            .mapNotNull { AgentEventJsonCodec.decode(it.eventJson) },
                        createdAt = stored.run.createdAt,
                        updatedAt = stored.run.updatedAt,
                        recoveryRequestJson = stored.run.recoveryRequestJson,
                        pendingInteractionJson = stored.run.pendingInteractionJson,
                        phase = stored.run.phase,
                    )
                }
                .toList()
        }

    fun decodeRecoveryRequest(checkpoint: Checkpoint): RecoveryRequest? {
        if (checkpoint.recoveryRequestJson.isBlank()) return null
        return runCatching {
            val root = JSONObject(checkpoint.recoveryRequestJson)
            RecoveryRequest(
                prompt = root.optString("prompt"),
                config = recoveryJson.decodeFromString(root.getString("config_json")),
                history = AgentConversationCodec.decodeTranscript(root.optString("history_json")),
                modelSessionId = root.optString("model_session_id"),
                operation = root.optString("operation", AgentRuntimeWire.OP_CHAT),
                rewriteTargetMessageId = root.optString("rewrite_target_message_id").takeIf(String::isNotBlank),
                assistantScreenContext = root.optString("assistant_screen_context"),
            )
        }.getOrNull()
    }

    fun claimResume(
        context: Context,
        runId: String,
        ownerInstanceId: String = AgentRuntimeProcessIdentity.id,
    ): Boolean = runBlocking(Dispatchers.IO) {
        EtaDatabase.get(context.applicationContext).runtimeRunDao()
            .claimInFlightResume(runId, ownerInstanceId, System.currentTimeMillis())
    }

    fun setAnsweredInteraction(
        context: Context,
        runId: String,
        callId: String,
        round: Int,
        requestJson: String,
        answerJson: String,
    ) {
        val pending = JSONObject()
            .put("call_id", callId)
            .put("round", round)
            .put("request_json", requestJson.take(64_000))
            .put("answer_json", answerJson.take(64_000))
            .put("created_at", System.currentTimeMillis())
            .toString()
        runBlocking(Dispatchers.IO) {
            EtaDatabase.get(context.applicationContext).runtimeRunDao()
                .updateInteraction(runId, "", "resuming", pending, System.currentTimeMillis())
        }
    }

    fun setPendingInteraction(context: Context, runId: String, callId: String, round: Int, requestJson: String) {
        val pending = JSONObject()
            .put("call_id", callId)
            .put("round", round)
            .put("request_json", requestJson.take(64_000))
            .put("created_at", System.currentTimeMillis())
            .toString()
        runBlocking(Dispatchers.IO) {
            EtaDatabase.get(context.applicationContext).runtimeRunDao()
                .updateInteraction(runId, "", "waiting_for_user", pending, System.currentTimeMillis())
        }
    }

    fun prepareAnsweredInteraction(
        context: Context,
        runId: String,
        callId: String,
        round: Int,
        requestJson: String,
        answerJson: String,
    ): Boolean {
        val checkpoints = list(context)
        val checkpoint = checkpoints.firstOrNull { it.runId == runId } ?: return false
        val resultMessage = AgentModelClient.ConversationMessage(
            role = "tool",
            content = answerJson.take(64_000),
            toolCallId = callId,
            messageId = "tool-$runId-$callId",
        )
        val transcript = if (checkpoint.transcript.any {
                it.role == "tool" && it.toolCallId == callId
            }) {
            checkpoint.transcript
        } else {
            checkpoint.transcript + resultMessage
        }
        val pending = JSONObject()
            .put("call_id", callId)
            .put("round", round)
            .put("request_json", requestJson.take(64_000))
            .put("answer_json", answerJson.take(64_000))
            .put("created_at", System.currentTimeMillis())
            .toString()
        val sortIndex = checkpoint.events.size.coerceAtLeast(0)
        val answerEvent = RuntimeInFlightEventEntity(
            runId = runId,
            sortIndex = sortIndex,
            eventJson = AgentEventJsonCodec.encode(
                AgentEvent.UserQuestionAnswered(
                    round = round,
                    toolCallId = callId,
                    answerJson = answerJson.take(64_000),
                )
            ),
        )
        return runBlocking(Dispatchers.IO) {
            EtaDatabase.get(context.applicationContext).runtimeRunDao().prepareInFlightResume(
                runId = runId,
                transcript = AgentConversationCodec.encodeTranscriptForStorage(transcript),
                pendingJson = pending,
                answerEvent = answerEvent,
                updatedAt = System.currentTimeMillis(),
            )
        }
    }

    fun clearPendingInteraction(context: Context, runId: String, phase: String = "running") {
        runBlocking(Dispatchers.IO) {
            EtaDatabase.get(context.applicationContext).runtimeRunDao()
                .updateInteraction(runId, "", phase, "", System.currentTimeMillis())
        }
    }

    fun saveTranscript(context: Context, runId: String, transcript: List<AgentModelClient.ConversationMessage>) {
        runBlocking(Dispatchers.IO) {
            EtaDatabase.get(context.applicationContext).runtimeRunDao()
                .updateTranscript(runId, AgentConversationCodec.encodeTranscriptForStorage(transcript))
        }
    }

    fun saveContext(context: Context, runId: String, snapshot: AgentContextSnapshot) {
        runBlocking(Dispatchers.IO) {
            EtaDatabase.get(context.applicationContext).runtimeRunDao().updateContextSnapshot(runId, snapshot.encode())
        }
    }

    fun remove(context: Context, runId: String) {
        if (runId.isBlank()) return
        runBlocking(Dispatchers.IO) {
            EtaDatabase.get(context.applicationContext)
                .runtimeRunDao()
                .deleteInFlightRun(runId)
        }
    }
}
