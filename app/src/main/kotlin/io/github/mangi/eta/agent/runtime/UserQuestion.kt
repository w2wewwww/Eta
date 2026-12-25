package io.github.mangi.eta.agent.runtime

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal data class UserQuestionRequest(
    val title: String,
    val questions: List<UserQuestion>,
) {
    fun toJson(): String = JSONObject()
        .put("title", title)
        .put("questions", JSONArray(questions.map(UserQuestion::toJson)))
        .toString()

    companion object {
        const val MAX_QUESTIONS = 4
        const val MAX_OPTIONS = 6
        const val MAX_FREE_TEXT = 4_000
        const val MAX_TITLE = 200
        const val MAX_PROMPT = 1_000
        const val MAX_HEADER = 80
        const val MAX_ID = 64

        fun parseJson(raw: String): UserQuestionRequest =
            parse(AgentModelClient.ToolCall(id = "replay", name = "ask_user", argumentsJson = raw))

        fun parse(call: AgentModelClient.ToolCall): UserQuestionRequest {
            require(call.name == "ask_user") { "不是 ask_user 工具调用" }
            val root = JSONObject(call.argumentsJson)
            val title = root.optString("title").trim().take(MAX_TITLE)
            val array = root.optJSONArray("questions")
                ?: throw IllegalArgumentException("ask_user 缺少 questions")
            require(array.length() in 1..MAX_QUESTIONS) { "ask_user 问题数量必须在 1-$MAX_QUESTIONS 之间" }
            val questions = buildList {
                val ids = mutableSetOf<String>()
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index)
                        ?: throw IllegalArgumentException("ask_user questions[$index] 无效")
                    val id = item.optString("id").trim().take(MAX_ID)
                    require(ID_PATTERN.matches(id) && ids.add(id)) { "ask_user question id 无效或重复" }
                    val optionsJson = item.optJSONArray("options")
                        ?: throw IllegalArgumentException("ask_user question $id 缺少 options")
                    require(optionsJson.length() in 1..MAX_OPTIONS) { "ask_user question $id 选项数量无效" }
                    val options = buildList {
                        val optionIds = mutableSetOf<String>()
                        for (optionIndex in 0 until optionsJson.length()) {
                            val option = optionsJson.optJSONObject(optionIndex)
                                ?: throw IllegalArgumentException("ask_user question $id 选项无效")
                            val optionId = option.optString("id").trim().take(MAX_ID)
                            require(ID_PATTERN.matches(optionId) && optionIds.add(optionId)) {
                                "ask_user question $id option id 无效或重复"
                            }
                            add(
                                UserQuestionOption(
                                    id = optionId,
                                    label = option.optString("label").trim().take(MAX_PROMPT),
                                    description = option.optString("description").trim().take(MAX_PROMPT),
                                )
                            )
                        }
                    }
                    add(
                        UserQuestion(
                            id = id,
                            header = item.optString("header").trim().take(MAX_HEADER),
                            prompt = item.optString("prompt").trim().take(MAX_PROMPT),
                            options = options,
                            multiSelect = item.optBoolean("multi_select", false),
                            allowOther = item.optBoolean("allow_other", true),
                            required = item.optBoolean("required", true),
                        )
                    )
                }
            }
            return UserQuestionRequest(title = title, questions = questions)
        }

        private val ID_PATTERN = Regex("[A-Za-z0-9_.-]{1,$MAX_ID}")
    }
}

internal data class UserQuestion(
    val id: String,
    val header: String,
    val prompt: String,
    val options: List<UserQuestionOption>,
    val multiSelect: Boolean,
    val allowOther: Boolean,
    val required: Boolean,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("header", header)
        .put("prompt", prompt)
        .put("options", JSONArray(options.map(UserQuestionOption::toJson)))
        .put("multi_select", multiSelect)
        .put("allow_other", allowOther)
        .put("required", required)
}

internal data class UserQuestionOption(
    val id: String,
    val label: String,
    val description: String,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("label", label)
        .put("description", description)
}

internal data class UserQuestionAnswer(
    val questionId: String,
    val selectedOptionIds: List<String>,
    val freeText: String = "",
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", questionId)
        .put("selected_option_ids", JSONArray(selectedOptionIds))
        .put("free_text", freeText)
}

internal data class UserQuestionAnswerSet(
    val answers: List<UserQuestionAnswer>,
    val cancelled: Boolean = false,
    val cancelReason: String = "",
) {
    fun toJson(): String = JSONObject()
        .put("ok", !cancelled)
        .put("answers", JSONArray(answers.map(UserQuestionAnswer::toJson)))
        .put("cancelled", cancelled)
        .put("cancel_reason", cancelReason)
        .toString()

    companion object {
        fun parse(request: UserQuestionRequest, raw: String): UserQuestionAnswerSet {
            val root = JSONObject(raw)
            if (root.optBoolean("cancelled", false)) {
                return UserQuestionAnswerSet(emptyList(), true, root.optString("cancel_reason").take(200))
            }
            val array = root.optJSONArray("answers") ?: JSONArray()
            val byId = mutableMapOf<String, UserQuestionAnswer>()
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val id = item.optString("id").trim()
                if (id.isBlank() || byId.containsKey(id)) continue
                val selected = buildList {
                    val selectedJson = item.optJSONArray("selected_option_ids") ?: JSONArray()
                    for (optionIndex in 0 until selectedJson.length()) {
                        selectedJson.optString(optionIndex).trim().takeIf(String::isNotBlank)?.let(::add)
                    }
                }.distinct()
                val freeText = item.optString("free_text").take(UserQuestionRequest.MAX_FREE_TEXT)
                byId[id] = UserQuestionAnswer(id, selected, freeText)
            }
            val answers = request.questions.map { question ->
                val answer = byId[question.id] ?: UserQuestionAnswer(question.id, emptyList())
                validate(question, answer)
                answer
            }
            return UserQuestionAnswerSet(answers)
        }

        private fun validate(question: UserQuestion, answer: UserQuestionAnswer) {
            val optionIds = question.options.mapTo(hashSetOf()) { it.id }
            require(answer.selectedOptionIds.all(optionIds::contains)) { "问题 ${question.id} 包含未知选项" }
            require(question.multiSelect || answer.selectedOptionIds.size <= 1) { "问题 ${question.id} 只能单选" }
            require(question.allowOther || answer.freeText.isBlank()) { "问题 ${question.id} 不允许自由输入" }
            require(!question.required || answer.selectedOptionIds.isNotEmpty() || answer.freeText.isNotBlank()) {
                "问题 ${question.id} 尚未回答"
            }
        }
    }
}

internal class UserQuestionBroker(
    private val runId: String,
    private val controller: AgentRunController,
    private val emit: (io.github.mangi.eta.agent.runtime.ipc.AgentEvent) -> Unit,
    private val onPending: (call: AgentModelClient.ToolCall, round: Int, request: UserQuestionRequest) -> Unit = { _, _, _ -> },
    private val onAnswered: (call: AgentModelClient.ToolCall, answerJson: String) -> Unit = { _, _ -> },
) {
    private class Pending(
        val call: AgentModelClient.ToolCall,
        val request: UserQuestionRequest,
    ) {
        val latch = CountDownLatch(1)
        val answer = AtomicReference<UserQuestionAnswerSet?>(null)
        val completed = AtomicBoolean(false)
        val cancelled = AtomicBoolean(false)
    }

    private val pending = AtomicReference<Pending?>(null)

    fun currentRequest(): UserQuestionRequest? = pending.get()?.request
    fun currentCallId(): String = pending.get()?.call?.id.orEmpty()

    fun await(call: AgentModelClient.ToolCall, round: Int): AgentModelClient.ToolResult {
        val request = UserQuestionRequest.parse(call)
        val item = Pending(call, request)
        check(pending.compareAndSet(null, item)) { "当前已经有一个待回答问题" }
        val cancellation = controller.register {
            item.cancelled.set(true)
            item.latch.countDown()
        }
        try {
            onPending(call, round, request)
            emit(io.github.mangi.eta.agent.runtime.ipc.AgentEvent.UserQuestionRequested(
                round = round,
                toolCallId = call.id,
                requestJson = request.toJson(),
            ))
            item.latch.await()
            controller.throwIfCancelled()
            val answer = item.answer.get()
                ?: return UserQuestionAnswerSet(emptyList(), true, "answer_unavailable").toToolResult()
            return answer.toToolResult()
        } finally {
            cancellation.close()
            pending.compareAndSet(item, null)
        }
    }

    fun answer(toolCallId: String, rawAnswer: String): Boolean {
        val item = pending.get() ?: return false
        if (item.call.id != toolCallId || item.completed.get()) return false
        val answer = runCatching { UserQuestionAnswerSet.parse(item.request, rawAnswer) }
            .getOrNull() ?: return false
        if (!item.completed.compareAndSet(false, true)) return false
        item.answer.set(answer)
        item.latch.countDown()
        onAnswered(item.call, answer.toJson())
        emit(io.github.mangi.eta.agent.runtime.ipc.AgentEvent.UserQuestionAnswered(
            round = item.call.round,
            toolCallId = toolCallId,
            answerJson = answer.toJson(),
        ))
        return true
    }

    private fun UserQuestionAnswerSet.toToolResult(): AgentModelClient.ToolResult =
        AgentModelClient.ToolResult(content = toJson())
}
