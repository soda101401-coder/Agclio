package com.agclio.data.remote

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.agclio.data.notification.AppNotificationChannels
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/**
 * High-importance Android notification approval gate for sensitive external MCP tool calls.
 * Supports 3 actions (`允许` / `拒绝` / `10 分钟内允许同级`), 30-second auto-deny timeout,
 * and immediate revocation on gateway stop or token rotation. No floating overlay is used.
 */
internal object ExternalMcpApproval {
    private const val CHANNEL_ID = "external_mcp_approval"
    private const val NOTIFICATION_BASE_ID = 7420
    private const val APPROVAL_TIMEOUT_MS = 30_000L
    private const val TIER_GRANT_DURATION_MS = 10 * 60_000L

    const val ACTION_ALLOW = "com.agclio.action.EXTERNAL_MCP_ALLOW"
    const val ACTION_DENY = "com.agclio.action.EXTERNAL_MCP_DENY"
    const val ACTION_ALLOW_10M = "com.agclio.action.EXTERNAL_MCP_ALLOW_10M"
    const val EXTRA_REQUEST_ID = "request_id"
    const val EXTRA_TIER = "tier"

    private data class PendingRequest(
        val id: String,
        val notificationId: Int,
        val tier: ExternalMcpTier,
        val remoteIp: String,
        val epoch: Long,
        val future: CompletableFuture<ExternalMcpDecision>
    )

    private val nextNotificationOffset = AtomicInteger(1)
    private val pending = ConcurrentHashMap<String, PendingRequest>()
    private data class GrantKey(val tier: ExternalMcpTier, val remoteIp: String)
    private val tierGrantExpiryMs = ConcurrentHashMap<GrantKey, Long>()
    @Volatile private var epoch = 0L

    @Volatile internal var clockMs: () -> Long = {
        runCatching { SystemClock.elapsedRealtime() }.getOrElse { System.currentTimeMillis() }
    }

    @Volatile internal var testApprovalHandler: ((String, ExternalMcpTier, String) -> ExternalMcpDecision)? = null

    @Synchronized
    fun hasActiveTierGrant(tier: ExternalMcpTier, remoteIp: String = ""): Boolean {
        val key = GrantKey(tier, remoteIp)
        val expiry = tierGrantExpiryMs[key] ?: return false
        if (clockMs() <= expiry) return true
        tierGrantExpiryMs.remove(key, expiry)
        return false
    }

    @Synchronized
    fun grantTierForTenMinutes(tier: ExternalMcpTier, remoteIp: String = "") {
        tierGrantExpiryMs[GrantKey(tier, remoteIp)] = clockMs() + TIER_GRANT_DURATION_MS
    }

    fun requestApproval(
        context: Context?,
        toolName: String,
        tier: ExternalMcpTier,
        remoteIp: String,
        timeoutMs: Long = APPROVAL_TIMEOUT_MS,
        admitted: () -> Boolean = { true }
    ): ExternalMcpDecision {
        val requestEpoch = epoch
        if (!admitted()) return ExternalMcpDecision.DENIED
        if (hasActiveTierGrant(tier, remoteIp)) return if (admitted()) ExternalMcpDecision.ALLOWED else ExternalMcpDecision.DENIED

        testApprovalHandler?.let { handler ->
            val decision = handler(toolName, tier, remoteIp)
            return if (admitted()) decision else ExternalMcpDecision.DENIED
        }

        // Pure JVM unit tests without an Android context or explicit test handler skip notification blocking.
        val appContext = context?.applicationContext ?: return ExternalMcpDecision.ALLOWED

        val requestId = UUID.randomUUID().toString()
        val notificationId = NOTIFICATION_BASE_ID + (nextNotificationOffset.getAndIncrement() and 0x3FF)
        val future = CompletableFuture<ExternalMcpDecision>()
        val entry = PendingRequest(requestId, notificationId, tier, remoteIp, requestEpoch, future)
        synchronized(this) {
            if (epoch != requestEpoch) return ExternalMcpDecision.DENIED
            pending[requestId] = entry
        }
        if (!admitted()) {
            pending.remove(requestId, entry)
            return ExternalMcpDecision.DENIED
        }

        if (!postNotification(appContext, entry, toolName, remoteIp)) {
            pending.remove(requestId)
            return ExternalMcpDecision.DENIED
        }

        return try {
            val decision = future.get(timeoutMs, TimeUnit.MILLISECONDS)
            if (admitted()) decision else ExternalMcpDecision.DENIED
        } catch (_: TimeoutException) {
            ExternalMcpDecision.TIMEOUT
        } catch (_: Exception) {
            ExternalMcpDecision.DENIED
        } finally {
            pending.remove(requestId)
            cancelNotification(appContext, notificationId)
        }
    }

    @Synchronized
    fun resolve(context: Context?, requestId: String, decision: ExternalMcpDecision, grantTier10m: Boolean = false) {
        val entry = pending.remove(requestId) ?: return
        if (entry.epoch != epoch) return
        if (grantTier10m && decision == ExternalMcpDecision.ALLOWED) {
            grantTierForTenMinutes(entry.tier, entry.remoteIp)
        }
        entry.future.complete(decision)
        if (context != null) {
            cancelNotification(context.applicationContext, entry.notificationId)
        }
    }

    @Synchronized
    fun reset(context: Context? = null) {
        epoch++
        tierGrantExpiryMs.clear()
        val snapshot = pending.values.toList()
        pending.clear()
        snapshot.forEach { entry ->
            entry.future.complete(ExternalMcpDecision.DENIED)
            if (context != null) {
                cancelNotification(context.applicationContext, entry.notificationId)
            }
        }
    }

    @Synchronized
    fun revokeTier(tier: ExternalMcpTier, context: Context?) {
        tierGrantExpiryMs.keys.removeIf { it.tier == tier }
        val revoked = pending.values.filter { it.tier == tier }
        for (entry in revoked) {
            if (pending.remove(entry.id, entry)) {
                entry.future.complete(ExternalMcpDecision.DENIED)
                context?.let { cancelNotification(it.applicationContext, entry.notificationId) }
            }
        }
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun postNotification(
        context: Context,
        entry: PendingRequest,
        toolName: String,
        remoteIp: String
    ): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        val isZh = context.resources.configuration.locales.get(0)?.language?.startsWith("zh") == true
        val channelName = if (isZh) "外部 MCP 审批" else "External MCP Approvals"
        AppNotificationChannels.ensureChannel(context, CHANNEL_ID, channelName, NotificationManager.IMPORTANCE_HIGH)

        val title = if (isZh) "允许外部 MCP 调用？" else "Allow external MCP call?"
        val body = "$remoteIp · $toolName"
        val allowLabel = if (isZh) "允许" else "Allow"
        val denyLabel = if (isZh) "拒绝" else "Deny"
        val grantLabel = if (isZh) "10 分钟内允许同级" else "Allow tier 10m"

        fun actionIntent(action: String, codeOffset: Int): PendingIntent {
            val intent = Intent(context, ExternalMcpActionReceiver::class.java)
                .setAction(action)
                .setData(Uri.parse("agclio-mcp://approval/${entry.id}/$codeOffset"))
                .putExtra(EXTRA_REQUEST_ID, entry.id)
                .putExtra(EXTRA_TIER, entry.tier.name)
            return PendingIntent.getBroadcast(
                context,
                entry.notificationId * 4 + codeOffset,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        }

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle(title)
            .setContentText(body)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setAutoCancel(true)
            .setTimeoutAfter(APPROVAL_TIMEOUT_MS)
            .setDeleteIntent(actionIntent(ACTION_DENY, 3))
            .addAction(0, allowLabel, actionIntent(ACTION_ALLOW, 0))
            .addAction(0, denyLabel, actionIntent(ACTION_DENY, 1))
            .addAction(0, grantLabel, actionIntent(ACTION_ALLOW_10M, 2))
            .build()

        return runCatching {
            manager.notify(entry.notificationId, notification)
            true
        }.getOrDefault(false)
    }

    private fun cancelNotification(context: Context, notificationId: Int) {
        runCatching {
            context.getSystemService(NotificationManager::class.java)?.cancel(notificationId)
        }
    }
}

/** Handles notification actions for external MCP approvals and foreground host stop button. */
class ExternalMcpActionReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_STOP_GATEWAY = "com.agclio.action.EXTERNAL_MCP_STOP"
    }
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ExternalMcpApproval.ACTION_ALLOW -> {
                val id = intent.getStringExtra(ExternalMcpApproval.EXTRA_REQUEST_ID) ?: return
                ExternalMcpApproval.resolve(context, id, ExternalMcpDecision.ALLOWED, grantTier10m = false)
            }
            ExternalMcpApproval.ACTION_ALLOW_10M -> {
                val id = intent.getStringExtra(ExternalMcpApproval.EXTRA_REQUEST_ID) ?: return
                ExternalMcpApproval.resolve(context, id, ExternalMcpDecision.ALLOWED, grantTier10m = true)
            }
            ExternalMcpApproval.ACTION_DENY -> {
                val id = intent.getStringExtra(ExternalMcpApproval.EXTRA_REQUEST_ID) ?: return
                ExternalMcpApproval.resolve(context, id, ExternalMcpDecision.DENIED, grantTier10m = false)
            }
            ACTION_STOP_GATEWAY -> {
                ExternalMcpGateway.stop(persistDisabled = true)
            }
        }
    }
}
