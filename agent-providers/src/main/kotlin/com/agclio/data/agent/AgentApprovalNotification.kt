package com.agclio.data.agent

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import com.agclio.data.local.LocalAgentLifecycleSignal
import com.agclio.data.session.PendingApprovalNotificationBridge
import com.agclio.data.session.PendingApprovalNotificationBridge.Decision
import com.agclio.data.session.PendingApprovalNotificationBridge.PendingApprovalEntry
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Posts a dedicated high-priority approval notification when Agclio is backgrounded
 * and an agent turn is blocked waiting on a permission/approval request.
 *
 * Inline `Allow Once` / `Reject` actions are attached strictly when a single pending
 * approval with a non-blank `requestId` exists, using URI-scoped `PendingIntent`s so
 * stale buttons can never resolve a newer request.
 */
object AgentApprovalNotification {
    private const val TAG = "AgentApprovalNotif"
    const val CHANNEL_ID = "agent_approval"
    const val NOTIFICATION_ID = 1342
    const val ACTION_DECIDE = "com.agclio.action.AGENT_APPROVAL_DECIDE"
    const val EXTRA_CONVERSATION_ID = "approval_conversation_id"
    const val EXTRA_REQUEST_ID = "approval_request_id"
    const val EXTRA_ALERT_IDENTITY = "approval_alert_identity"
    const val EXTRA_DECISION = "approval_decision"
    private const val REQ_CODE_OPEN = 13420
    private const val REQ_CODE_ALLOW = 13421
    private const val REQ_CODE_REJECT = 13422

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val entriesByScope = ConcurrentHashMap<String, List<PendingApprovalEntry>>()

    @Volatile
    private var appRef: Application? = null

    @Volatile
    private var installed = false

    fun install(app: Application) {
        if (installed) return
        synchronized(this) {
            if (installed) return
            installed = true
            appRef = app
            PendingApprovalNotificationBridge.onPendingApprovalsChanged = { scopeKey, entries ->
                updateScope(scopeKey, entries)
            }
            scope.launch {
                LocalAgentLifecycleSignal.window
                    .map { it.foreground }
                    .distinctUntilChanged()
                    .collect { render() }
            }
        }
    }

    fun updateScope(scopeKey: String, entries: List<PendingApprovalEntry>) {
        if (entries.isEmpty()) {
            entriesByScope.remove(scopeKey)
        } else {
            entriesByScope[scopeKey] = entries
        }
        render()
    }

    internal suspend fun resolveFromNotification(
        context: Context,
        conversationId: String,
        requestId: String,
        alertIdentity: String,
        decision: Decision,
    ): Boolean {
        val all = entriesByScope.values.flatten()
        val match = all.firstOrNull {
            it.conversationId == conversationId && it.requestId == requestId && it.alertIdentity == alertIdentity
        }
        if (match == null) {
            Log.d(TAG, "Ignoring stale notification approval requestId=$requestId")
            // The stale action must not remove a newer request notification.
            render(context)
            return false
        }
        val handled = runCatching { match.resolve(decision) }
            .onFailure { Log.w(TAG, "Approval dispatch failed for requestId=$requestId", it) }
            .getOrDefault(false)
        if (handled) {
            for ((scopeKey, list) in entriesByScope) {
                val filtered = list.filterNot {
                    it.alertIdentity == alertIdentity
                }
                if (filtered.isEmpty()) entriesByScope.remove(scopeKey)
                else entriesByScope[scopeKey] = filtered
            }
        }
        render(context)
        return handled
    }

    fun cancel(context: Context? = appRef) {
        val ctx = context ?: return
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        runCatching { nm.cancel(NOTIFICATION_ID) }
    }

    private fun render(contextOverride: Context? = null) {
        scope.launch { renderCurrent(contextOverride) }
    }

    private var lastPosted: List<Triple<String, String, String?>>? = null

    private fun renderCurrent(contextOverride: Context? = null) {
        val ctx = contextOverride ?: appRef ?: return
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val inForeground = LocalAgentLifecycleSignal.window.value.foreground
        val allPending = entriesByScope.values
            .flatten()
            .filter { it.requestId.isNotBlank() }
            .distinctBy { it.alertIdentity }
            .sortedBy { it.alertIdentity }

        if (inForeground || allPending.isEmpty()) {
            runCatching { nm.cancel(NOTIFICATION_ID) }
            lastPosted = null
            return
        }

        // A dismissed/foreground-cleared old pending request must not alert
        // again. It remains actionable in the original conversation.
        val fresh = allPending.map { DeveloperAlertReceipts.claim(ctx, it.alertIdentity) }.any { it }
        val posted = runCatching { nm.activeNotifications.any { it.id == NOTIFICATION_ID } }.getOrDefault(false)
        val presentation = allPending.map { Triple(it.alertIdentity, it.title, it.preview) }
        if (!shouldPostApprovalNotice(fresh, posted, lastPosted != presentation)) return
        ensureChannel(nm)
        val single = allPending.singleOrNull()
        val title = if (single != null) {
            single.title.ifBlank { "需要审批权限" }
        } else {
            "${allPending.size} 个待审批请求"
        }
        val body = if (single != null) {
            single.preview?.trim()?.take(180)?.ifBlank { null } ?: "智能体正在等待你的确认"
        } else {
            "多个会话正在等待确认，点击打开 Agclio 查看"
        }

        val openPending = buildOpenIntent(ctx, single?.conversationId)
        val builder = Notification.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(ctx.applicationInfo.icon)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setCategory(Notification.CATEGORY_STATUS)
            .setAutoCancel(true)
            .setOnlyAlertOnce(!fresh)
            .setVisibility(Notification.VISIBILITY_PRIVATE)

        if (openPending != null) {
            builder.setContentIntent(openPending)
        }

        // Only attach inline Allow/Reject buttons when exactly one request is pending.
        if (single != null) {
            val allowPi = buildActionIntent(ctx, single.conversationId, single.requestId, single.alertIdentity, Decision.ALLOW_ONCE, REQ_CODE_ALLOW)
            val rejectPi = buildActionIntent(ctx, single.conversationId, single.requestId, single.alertIdentity, Decision.REJECT, REQ_CODE_REJECT)
            builder.addAction(Notification.Action.Builder(null, "允许一次", allowPi).build())
            builder.addAction(Notification.Action.Builder(null, "拒绝", rejectPi).build())
        }

        if (LocalAgentLifecycleSignal.window.value.foreground) return
        runCatching { nm.notify(NOTIFICATION_ID, builder.build()) }
            .onSuccess { lastPosted = presentation }
            .onFailure { Log.w(TAG, "Failed to post approval notification", it) }
    }

    private fun ensureChannel(nm: NotificationManager) {
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "智能体审批通知",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "后台智能体等待权限或操作确认时发送提醒"
            setShowBadge(true)
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildOpenIntent(ctx: Context, conversationId: String?): PendingIntent? {
        val launch = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName) ?: return null
        launch.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (!conversationId.isNullOrBlank()) {
            ChatRunNotification.bindConversation(launch, conversationId)
        }
        return PendingIntent.getActivity(
            ctx,
            REQ_CODE_OPEN,
            launch,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun buildActionIntent(
        ctx: Context,
        conversationId: String,
        requestId: String,
        alertIdentity: String,
        decision: Decision,
        requestCode: Int,
    ): PendingIntent {
        val uri = Uri.Builder()
            .scheme("agclio")
            .authority("approval")
            .appendPath(conversationId)
            .appendPath(requestId)
            .appendPath(com.agclio.domain.util.sha256Hex(alertIdentity))
            .appendPath(decision.name)
            .build()
        val intent = Intent(ctx, AgentApprovalActionReceiver::class.java).apply {
            action = ACTION_DECIDE
            data = uri
            putExtra(EXTRA_CONVERSATION_ID, conversationId)
            putExtra(EXTRA_REQUEST_ID, requestId)
            putExtra(EXTRA_ALERT_IDENTITY, alertIdentity)
            putExtra(EXTRA_DECISION, decision.name)
        }
        return PendingIntent.getBroadcast(
            ctx,
            requestCode,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }
}


/** A dismissed request does not resurrect; an existing card can update silently. */
internal fun shouldPostApprovalNotice(freshReceipt: Boolean, alreadyPosted: Boolean, changed: Boolean): Boolean =
    freshReceipt || (alreadyPosted && changed)
