package io.github.mangi.eta.agent.runtime

import io.github.mangi.eta.agent.runtime.archive.AgentExternalArchivePayload
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeWire
import io.github.mangi.eta.agent.runtime.ipc.AgentUiHandoffPayload

/**
 * 普通对话完成通知的纯判定策略。
 *
 * 只关注"是否应该为本次成功结束的 chat run 发送系统通知"，不触碰 Android 框架 API，
 * 便于单元测试覆盖前后台、定时任务交接、取消/失败/手动压缩等分支。
 */
internal object AgentCompletionNotificationPolicy {

    /** 通知目标会话：UI 会话直接打开 conversationId；外部来源按 source/key 打开归档会话。 */
    internal sealed interface Target {
        data class Conversation(val conversationId: String) : Target
        data class Archived(val source: String, val conversationKey: String) : Target
    }

    /**
     * @param operation 终态结果的 operation；仅 OP_CHAT 允许发送成功通知。
     * @param ok 结果是否成功；取消/超时/失败均为 false。
     * @param handoffSource 请求 handoff 来源；null 表示没有 handoff（视作 UI 发起）。
     * @param uiConversationId UI handoff 中的会话 ID；可为空。
     * @param archiveSource 外部归档来源；仅非 UI handoff 时有值。
     * @param archiveKey 外部归档会话键；仅非 UI handoff 时有值。
     * @param featureEnabled 用户是否开启"对话完成通知"。
     * @param etaInForeground Eta 主界面是否处于前台；前台时不重复打扰。
     */
    fun shouldNotify(
        operation: String,
        ok: Boolean,
        handoffSource: String?,
        uiConversationId: String?,
        archiveSource: String?,
        archiveKey: String?,
        featureEnabled: Boolean,
        etaInForeground: Boolean,
    ): Boolean {
        if (!featureEnabled) return false
        if (operation != AgentRuntimeWire.OP_CHAT) return false
        if (!ok) return false
        if (handoffSource == AgentRuntimeWire.SCHEDULED_TASK_HANDOFF_SOURCE ||
            handoffSource == AgentRuntimeWire.ETA_MIND_PULSE_HANDOFF_SOURCE) return false
        if (etaInForeground) return false
        return if (handoffSource == null || handoffSource == AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE) {
            !uiConversationId.isNullOrBlank()
        } else {
            !archiveSource.isNullOrBlank() && !archiveKey.isNullOrBlank()
        }
    }

    /**
     * 从 handoff 解析通知点击目标。解析失败返回 null，调用方跳过通知而不是发一条
     * 无法回到正确会话的通知。
     */
    fun targetFromHandoff(handoffSource: String?, payload: String?): Target? {
        return when {
            handoffSource == null || handoffSource == AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE -> {
                // AgentUiHandoffPayload.from 对非 JSON 输入会原样当作 conversationId；
                // 空载荷与解析为空都视为无目标。
                val conversationId = runCatching {
                    val raw = payload?.trim().orEmpty()
                    if (raw.startsWith("{")) {
                        val json = org.json.JSONObject(raw)
                        if (json.optString("type") != "agent_ui_handoff") "" else json.optString("conversationId")
                    } else if (raw.startsWith("[")) "" else AgentUiHandoffPayload.from(raw).conversationId
                }.getOrDefault("")
                if (conversationId.isNotBlank()) Target.Conversation(conversationId) else null
            }

            else -> {
                val key = if (payload.isNullOrBlank()) {
                    null
                } else {
                    runCatching { AgentExternalArchivePayload.from(payload)?.conversationKey }.getOrNull()
                }
                if (key.isNullOrBlank()) null else Target.Archived(handoffSource, key)
            }
        }
    }
}
