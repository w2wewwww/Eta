package io.github.mangi.eta.ui.state

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.ui.model.AgentChatMessageUi
import io.github.mangi.eta.ui.model.AgentChatUiState
import io.github.mangi.eta.ui.model.AgentMessageUi
import io.github.mangi.eta.ui.model.MessageEditKind
import io.github.mangi.eta.ui.model.ThinkingMessageUi
import io.github.mangi.eta.ui.model.UserMessageUi

/** 以用户轮次为边界同步裁剪展示消息与模型上下文。 */
internal object AgentConversationRevisionReducer {
    const val LEGACY_ASSISTANT_CONTENT_ID = "__legacy_assistant_content__"

    data class Boundary(
        val userMessage: UserMessageUi,
        val userMessageIndex: Int,
        val historyPrefix: List<AgentModelClient.ConversationMessage>,
        val journalPrefix: List<AgentModelClient.ConversationMessage> = historyPrefix,
        val laterTurnCount: Int,
        val contextWasCompacted: Boolean,
    )

    fun boundary(state: AgentChatUiState, targetMessageId: String): Boundary? {
        val targetIndex = state.messages.indexOfFirst { it.id == targetMessageId }
        if (targetIndex < 0) return null
        val userMessageIndex = (targetIndex downTo 0).firstOrNull { index ->
            state.messages[index] is UserMessageUi
        } ?: return null
        val userMessage = state.messages[userMessageIndex] as UserMessageUi
        val userMessageIndices = state.messages.indices.filter { state.messages[it] is UserMessageUi }
        val targetUserOrdinal = userMessageIndices.indexOf(userMessageIndex)
        if (targetUserOrdinal < 0) return null
        val turnsFromEnd = userMessageIndices.size - targetUserOrdinal

        val historySlice = sliceBeforeTurnFromTail(state.history, turnsFromEnd)
        val journalSlice = sliceBeforeTurnFromTail(state.journal, turnsFromEnd)

        // 优先保留已压缩的活跃 history；只有目标轮次已被折叠或使摘要失效时，才从原始 journal 重建。
        val (historyPrefix, compacted) = when {
            historySlice != null && !historySlice.invalidatesSummary -> {
                historySlice.prefix to false
            }
            journalSlice != null && !journalSlice.invalidatesSummary -> {
                journalSlice.prefix to false
            }
            historySlice != null -> {
                historySlice.cleanedPrefix to true
            }
            else -> {
                emptyList<AgentModelClient.ConversationMessage>() to true
            }
        }
        val journalPrefix = if (state.journal.isNotEmpty()) {
            journalSlice?.cleanedPrefix ?: emptyList()
        } else {
            historyPrefix
        }

        return Boundary(
            userMessage = userMessage,
            userMessageIndex = userMessageIndex,
            historyPrefix = historyPrefix,
            journalPrefix = journalPrefix,
            laterTurnCount = turnsFromEnd - 1,
            contextWasCompacted = compacted,
        )
    }

    private data class PrefixSlice(
        val prefix: List<AgentModelClient.ConversationMessage>,
        val invalidatesSummary: Boolean,
        val cleanedPrefix: List<AgentModelClient.ConversationMessage>,
    )

    private fun sliceBeforeTurnFromTail(
        source: List<AgentModelClient.ConversationMessage>,
        turnsFromEnd: Int,
    ): PrefixSlice? {
        if (source.isEmpty()) return null
        val userIndices = source.indices.filter { source[it].role == "user" }
        // 旧版本可能已经丢失前缀；只能对已有记录做尾部对齐，不能伪造恢复。
        val retainedUserOrdinal = userIndices.size - turnsFromEnd
        val cutIndex = userIndices.getOrNull(retainedUserOrdinal) ?: return null
        val prefix = source.take(cutIndex)
        val targetTurn = prefix.sumOf { it.compactedUserTurns + if (it.role == "user") 1 else 0 } + 1
        val invalidatesSummary = prefix.any { it.contextSummary && it.summaryThroughUserTurn >= targetTurn }
        val cleanedPrefix = if (invalidatesSummary) {
            prefix.filterNot { it.contextSummary && it.summaryThroughUserTurn >= targetTurn }
        } else {
            prefix
        }
        return PrefixSlice(
            prefix = prefix,
            invalidatesSummary = invalidatesSummary,
            cleanedPrefix = cleanedPrefix,
        )
    }

    fun deleteFromTurn(state: AgentChatUiState, targetMessageId: String): AgentChatUiState? {
        val boundary = boundary(state, targetMessageId) ?: return null
        return state.copy(
            messages = state.messages.take(boundary.userMessageIndex),
            history = boundary.historyPrefix,
            journal = boundary.journalPrefix,
            messageEdit = null,
        )
    }

    /**
     * 修改 assistant 展示正文或思考轨迹，并同步活跃 history、完整 journal 和 UI 消息。
     * 如果被编辑的原文已被活跃上下文摘要折叠，则丢弃覆盖该轮的陈旧摘要，并从 journal
     * 恢复完整上下文，让后续请求确实读到修改后的原文；运行时可再按模型上下文预算压缩。
     */
    fun editHistoricalAssistant(
        state: AgentChatUiState,
        targetMessageId: String,
        historyMessageId: String,
        kind: MessageEditKind,
        text: String,
        transcriptText: String = text,
    ): AgentChatUiState? {
        if (kind == MessageEditKind.UserPrompt || historyMessageId.isBlank()) return null
        val target = state.messages.firstOrNull { it.id == targetMessageId } ?: return null
        if ((kind == MessageEditKind.AssistantReply && target !is AgentMessageUi) ||
            (kind == MessageEditKind.ThinkingTrace && target !is ThinkingMessageUi)
        ) return null

        fun revise(entry: AgentModelClient.ConversationMessage) = when (kind) {
            MessageEditKind.AssistantReply -> entry.copy(content = transcriptText)
            MessageEditKind.ThinkingTrace -> entry.copy(
                reasoningContent = transcriptText,
                reasoningContextVisible = transcriptText.isNotBlank(),
            )
            MessageEditKind.UserPrompt -> entry
        }

        fun isTarget(entry: AgentModelClient.ConversationMessage): Boolean =
            entry.role == "assistant" && (
                entry.messageId == historyMessageId ||
                    historyMessageId == LEGACY_ASSISTANT_CONTENT_ID &&
                    entry.messageId.isBlank() &&
                    kind == MessageEditKind.AssistantReply &&
                    target is AgentMessageUi &&
                    entry.content == target.content
                )

        fun updateTranscript(
            source: List<AgentModelClient.ConversationMessage>,
        ): Pair<List<AgentModelClient.ConversationMessage>, Boolean> {
            var changed = false
            val updated = source.map { entry ->
                if (isTarget(entry)) {
                    changed = true
                    revise(entry)
                } else entry
            }
            return updated to changed
        }

        val sourceJournal = state.journal.ifEmpty { state.history }
        val (updatedHistory, historyChanged) = updateTranscript(state.history)
        val (updatedJournal, journalChanged) = updateTranscript(sourceJournal)
        if (!historyChanged && !journalChanged) return null

        val journalTargetIndex = sourceJournal.indexOfFirst(::isTarget)
        val targetUserTurn = if (journalTargetIndex >= 0) {
            sourceJournal.take(journalTargetIndex).sumOf {
                it.compactedUserTurns + if (it.role == "user") 1 else 0
            }.coerceAtLeast(1)
        } else null
        fun summaryIsStale(entry: AgentModelClient.ConversationMessage): Boolean =
            entry.contextSummary && targetUserTurn != null &&
                (entry.summaryThroughUserTurn <= 0 || entry.summaryThroughUserTurn >= targetUserTurn)

        val staleSummaryExists = (state.history + updatedJournal).any(::summaryIsStale)
        val revisedJournal = if (staleSummaryExists) {
            updatedJournal.filterNot(::summaryIsStale)
        } else updatedJournal
        val revisedHistory = when {
            staleSummaryExists -> revisedJournal
            historyChanged -> updatedHistory
            journalChanged -> revisedJournal
            else -> state.history
        }

        val editedThinkingSource = if (kind == MessageEditKind.ThinkingTrace) {
            sourceAssistantMessageId(target as ThinkingMessageUi)
        } else null
        val revisedMessages = state.messages
            .filterNot { message ->
                message is ThinkingMessageUi &&
                    message.id != targetMessageId &&
                    editedThinkingSource != null &&
                    sourceAssistantMessageId(message) == editedThinkingSource
            }
            .map { message ->
                if (message.id != targetMessageId) return@map message
                when (kind) {
                    MessageEditKind.AssistantReply -> (message as AgentMessageUi).copy(
                        content = text,
                        isEdited = true,
                    )
                    MessageEditKind.ThinkingTrace -> (message as ThinkingMessageUi).copy(
                        content = text,
                        isEdited = true,
                    )
                    MessageEditKind.UserPrompt -> message
                }
            }
        return state.copy(
            messages = revisedMessages,
            history = revisedHistory,
            journal = revisedJournal,
            messageEdit = null,
        )
    }

    private fun sourceAssistantMessageId(message: ThinkingMessageUi): String? {
        message.sourceMessageId.takeIf(String::isNotBlank)?.let { return it }
        val marker = "-thinking-"
        val markerIndex = message.id.lastIndexOf(marker)
        if (markerIndex <= 0) return null
        val runId = message.id.substring(0, markerIndex)
        val round = message.id.substring(markerIndex + marker.length).substringBefore('-')
            .takeIf(String::isNotBlank) ?: return null
        return "assistant-$runId-$round"
    }

    fun visibleMessagesForEdit(
        messages: List<AgentChatMessageUi>,
        targetMessageId: String?,
    ): List<AgentChatMessageUi> {
        if (targetMessageId == null) return messages
        val targetIndex = messages.indexOfFirst { it.id == targetMessageId }
        return if (targetIndex < 0) messages else messages.take(targetIndex + 1)
    }
}
