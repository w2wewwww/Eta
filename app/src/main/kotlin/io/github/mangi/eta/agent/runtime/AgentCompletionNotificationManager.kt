package io.github.mangi.eta.agent.runtime

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeWire
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.AppStrings
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.ui.MainActivity

/**
 * 普通对话结束后的系统结果通知，成功与失败均可投递。
 *
 * 只在用户离开 Eta 主界面、且不是定时任务交接来源时发送；通知文案固定为通用提示，
 * 不携带回复正文，锁屏下按 PRIVATE 级别显示。通知异常全部被吸收，
 * 绝不影响 [AgentRuntimeSession.complete] 的结果发布。
 *
 * 通知权限（POST_NOTIFICATIONS）与渠道开关完全交给系统：未授权时 [NotificationManager]
 * 查询返回关闭状态，这里直接跳过，不主动弹权限请求。
 */
internal object AgentCompletionNotificationManager {
    private const val CHANNEL_ID = "eta_agent_completion"

    /** 有界去重记录：runId -> 通知时间戳；超过容量或保留期即淘汰。 */
    private const val MAX_TRACKED_RUNS = 256
    private const val RETENTION_MS = 24 * 60 * 60 * 1000L
    private val notificationsLock = Any()
    private val notifiedRunIds = LinkedHashMap<String, Long>(16, 0.75f, false)

    /**
     * 尝试为一次 terminal 提交的 chat run 发送结果通知；取消、超时与失败也会经过此入口。
     *
     * @param result 已提交的终态结果（仅读取 runId/ok/operation）。
     * @param handoffSource 请求 handoff 来源。
     * @param handoffPayload 请求 handoff 载荷。
     * @param etaInForeground Eta 主界面是否前台。
     * @return 是否实际发出了通知。
     */
    fun notifyIfEligible(
        context: Context,
        result: AgentRuntimeWire.RunResult,
        handoffSource: String?,
        handoffPayload: String?,
        etaInForeground: Boolean,
    ): Boolean {
        return runCatching {
            notifyInternal(context, result, handoffSource, handoffPayload, etaInForeground)
        }.getOrElse { failure ->
            AndroidAgentLogger.warnThrottled("agent_completion_notification_failed") {
                "Agent completion notification failed: type=${failure.safeLogType()}"
            }
            false
        }
    }

    private fun notifyInternal(
        context: Context,
        result: AgentRuntimeWire.RunResult,
        handoffSource: String?,
        handoffPayload: String?,
        etaInForeground: Boolean,
    ): Boolean {
        val target = AgentCompletionNotificationPolicy.targetFromHandoff(handoffSource, handoffPayload)
        val eligible = AgentCompletionNotificationPolicy.shouldNotify(
            operation = result.operation,
            handoffSource = handoffSource,
            uiConversationId = (target as? AgentCompletionNotificationPolicy.Target.Conversation)?.conversationId,
            archiveSource = (target as? AgentCompletionNotificationPolicy.Target.Archived)?.source,
            archiveKey = (target as? AgentCompletionNotificationPolicy.Target.Archived)?.conversationKey,
            featureEnabled = Prefs.isEnabled(Prefs.Keys.AGENT_COMPLETION_NOTIFICATIONS),
            etaInForeground = etaInForeground,
        )
        if (!eligible || target == null || result.runId.isBlank()) return false
        synchronized(notificationsLock) {
            evictExpiredLocked()
            if (notifiedRunIds.containsKey(result.runId)) return false
            // Reserve atomically, so concurrent terminal callbacks cannot alert twice.
            notifiedRunIds[result.runId] = System.currentTimeMillis()
        }
        val posted = try { post(context, result.runId, target, result.ok) } catch (failure: Exception) {
            synchronized(notificationsLock) { notifiedRunIds.remove(result.runId) }
            throw failure
        }
        if (!posted) synchronized(notificationsLock) { notifiedRunIds.remove(result.runId) }
        if (posted) {
            synchronized(notificationsLock) {
                // 仅成功投递才登记去重；LinkedHashMap 插入序迭代，首个键即最旧记录。
                notifiedRunIds[result.runId] = System.currentTimeMillis()
                while (notifiedRunIds.size > MAX_TRACKED_RUNS) {
                    val iterator = notifiedRunIds.keys.iterator()
                    if (!iterator.hasNext()) break
                    iterator.next()
                    iterator.remove()
                }
            }
        }
        return posted
    }

    private fun post(
        context: Context,
        runId: String,
        target: AgentCompletionNotificationPolicy.Target,
        ok: Boolean,
    ): Boolean {
        val appContext = context.applicationContext
        val manager = appContext.getSystemService(NotificationManager::class.java) ?: return false
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                AppStrings.get(R.string.agent_completion_channel, "对话完成"),
                NotificationManager.IMPORTANCE_DEFAULT,
            )
        )
        // 通知权限与渠道静音完全遵循系统状态；未授权时静默跳过，不弹权限请求。
        if (!manager.areNotificationsEnabled()) return false
        if (manager.getNotificationChannel(CHANNEL_ID)?.importance == NotificationManager.IMPORTANCE_NONE) return false
        manager.notify("eta_completion:$runId", 41_000, buildNotification(appContext, runId, target, ok))
        return true
    }

    private fun buildNotification(
        context: Context,
        runId: String,
        target: AgentCompletionNotificationPolicy.Target,
        ok: Boolean,
    ): Notification {
        // Do not infer success from a terminal callback: cancellation and timeouts are
        // terminal too. Keep both outcomes private, with a generic message and no raw error.
        val title = if (ok) AppStrings.get(R.string.agent_completion_title, "回复已完成") else
            AppStrings.get(R.string.agent_completion_failure_title, "运行未成功")
        val text = if (ok) AppStrings.get(R.string.agent_completion_text, "点击查看本次对话结果") else
            AppStrings.get(R.string.agent_completion_failure_text, "点击查看本次运行结果与原因")
        val intent = when (target) {
            is AgentCompletionNotificationPolicy.Target.Conversation ->
                Intent(context, MainActivity::class.java).apply {
                    action = MainActivity.ACTION_OPEN_CONVERSATION_ID
                    putExtra(MainActivity.EXTRA_CONVERSATION_ID, target.conversationId)
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP
                    )
                }

            is AgentCompletionNotificationPolicy.Target.Archived ->
                Intent(context, MainActivity::class.java).apply {
                    action = MainActivity.ACTION_OPEN_ARCHIVED_CONVERSATION
                    putExtra(MainActivity.EXTRA_HANDOFF_SOURCE, target.source)
                    putExtra(MainActivity.EXTRA_CONVERSATION_KEY, target.conversationKey)
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP
                    )
                }
        }
        // Data participates in PendingIntent identity, avoiding hash-collision destination reuse.
        intent.data = android.net.Uri.parse("eta://completion/${android.net.Uri.encode(runId)}")
        val notificationId = notificationIdFor(runId)
        val pendingIntent = PendingIntent.getActivity(
            context,
            notificationId,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .setOngoing(false)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .build()
    }

    /** 仅测试可见：清空进程内去重状态。 */
    internal fun clearDedupStateForTesting() {
        synchronized(notificationsLock) { notifiedRunIds.clear() }
    }

    private fun evictExpiredLocked() {
        val cutoff = System.currentTimeMillis() - RETENTION_MS
        val expired = notifiedRunIds.entries.filter { it.value < cutoff }.map { it.key }
        expired.forEach { notifiedRunIds.remove(it) }
    }

    private fun notificationIdFor(runId: String): Int =
        runId.hashCode()
}
