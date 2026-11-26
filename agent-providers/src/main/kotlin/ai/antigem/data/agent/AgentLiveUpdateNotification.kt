package ai.antigem.data.agent

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.util.Log
import ai.antigem.core.resources.R
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import java.time.Instant
import java.util.UUID

/**
 * Android 17 (API 37) Live Update for active agent turns (Dynamic Island / status bar chip / AOD).
 *
 * Uses native API 37 templates without custom RemoteViews:
 * - [Notification.ProgressStyle] with semantic-colored segments when a task plan has known total steps.
 * - [Notification.MetricStyle] with live phase, native [Notification.Metric.TimeDifference] stopwatch,
 *   and operation count otherwise.
 * - Dynamic concise [Notification.Builder.setShortCriticalText] reflecting real-time phase or step progress.
 */
internal object AgentLiveUpdateNotification {
    private const val TAG = "AgentLiveUpdate"
    private const val CHANNEL_ID = "agent_live_updates"
    private const val NOTIFICATION_ID = 1341
    private const val EXTRA_GENERATION = "agent_live_update_generation"

    private var lastCount = -1
    private var lastSummaryKey = ""
    private var generation: String? = null
    private var dismissed = false
    private var startedAt = 0L

    fun initialize(app: Application) {
        runCatching {
            val manager = app.getSystemService(NotificationManager::class.java) ?: return
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    app.getString(R.string.agent_live_update_channel),
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = app.getString(R.string.agent_live_update_channel_description)
                    setShowBadge(false)
                }
            )
        }.onFailure { Log.w(TAG, "Could not initialize agent notification channel", it) }
    }

    @Synchronized
    fun update(
        app: Application,
        activeSnapshots: List<AgentRunSnapshot>,
        conversationTitles: Map<String, String> = emptyMap(),
        conversationModels: Map<String, String> = emptyMap()
    ) {
        val active = activeSnapshots.filter { it.isActive }
        val count = active.size
        val primary = active.firstOrNull()
        val titleText = buildContentTitle(app, active)
        val contentText = buildContentText(app, active, conversationTitles)
        val subText = primary?.takeIf { count == 1 }?.let { snap ->
            conversationModels[snap.conversationId]?.takeIf { it.isNotBlank() }
        }.orEmpty()
        val chipText = buildShortChipText(active)
        val totalOps = primary?.operationCounts?.sumOf { it.count } ?: 0
        val summaryKey = when (count) {
            0 -> ""
            1 -> "${primary!!.conversationId}|${primary.phase}|${primary.completedSteps}/${primary.totalSteps}|$totalOps|$titleText|$contentText|$subText|$chipText"
            else -> "multi|$count|$titleText|$contentText"
        }
        if (count == lastCount && summaryKey == lastSummaryKey) return
        val wasIdle = lastCount <= 0
        lastCount = count
        lastSummaryKey = summaryKey
        runCatching {
            val manager = app.getSystemService(NotificationManager::class.java) ?: return
            if (count == 0) {
                generation = null
                dismissed = false
                startedAt = 0L
                manager.cancel(NOTIFICATION_ID)
                return
            }
            val earliestStart = active.mapNotNull { it.startedAtMs?.takeIf { ts -> ts > 0L } }.minOrNull()
            if (wasIdle) {
                generation = UUID.randomUUID().toString()
                startedAt = earliestStart ?: System.currentTimeMillis()
                dismissed = false
            } else if (earliestStart != null && (startedAt == 0L || earliestStart < startedAt)) {
                startedAt = earliestStart
            }
            if (dismissed || !manager.areNotificationsEnabled()) return
            val token = generation ?: return
            val dismissIntent = Intent(app, AgentLiveUpdateDismissReceiver::class.java).apply {
                data = Uri.parse("antigem://agent-live-update/$token")
                putExtra(EXTRA_GENERATION, token)
            }
            val deleteIntent = PendingIntent.getBroadcast(
                app, 0, dismissIntent, PendingIntent.FLAG_IMMUTABLE
            )

            val styledContent: CharSequence = if (count == 1 && primary != null) {
                buildSemanticContent(primary, contentText)
            } else {
                contentText
            }
            val smallIcon = if (count == 1 && primary != null) phaseIconOf(primary.phase) else R.drawable.ic_run_notification_terminal

            val builder = Notification.Builder(app, CHANNEL_ID)
                .setSmallIcon(smallIcon)
                .setContentTitle(titleText)
                .setContentText(styledContent)
                .setShortCriticalText(chipText)
                .setOngoing(true)
                .setRequestPromotedOngoing(true)
                .setOnlyAlertOnce(true)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setWhen(startedAt)
                .setShowWhen(true)
                .setUsesChronometer(true)
                .setDeleteIntent(deleteIntent)
                .apply {
                    if (subText.isNotBlank()) setSubText(subText)
                    applyLiveUpdateStyle(this, active, startedAt)
                    app.packageManager.getLaunchIntentForPackage(app.packageName)?.let {
                        setContentIntent(
                            PendingIntent.getActivity(
                                app, NOTIFICATION_ID, it,
                                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                            )
                        )
                    }
                }

            val notification = builder.build()
            manager.notify(NOTIFICATION_ID, notification)
            if (wasIdle) {
                Log.d(
                    TAG,
                    "promotable=${notification.hasPromotableCharacteristics()}, allowed=${manager.canPostPromotedNotifications()}"
                )
            }
        }.onFailure { Log.w(TAG, "Could not update agent notification", it) }
    }

    /**
     * Briefly displays the completed (green) or failed (red) live-update card before auto-clearing,
     * keeping elapsed time frozen and monochrome/semantic styling consistent.
     */
    @Synchronized
    fun showFinished(
        app: Application,
        agent: AgentKind,
        modelName: String?,
        taskTitle: String?,
        phase: AgentRunPhase
    ) {
        if (lastCount > 1) return
        val elapsedMs = if (startedAt > 0L) (System.currentTimeMillis() - startedAt).coerceAtLeast(0L) else 0L
        lastCount = 0
        lastSummaryKey = ""
        generation = null
        dismissed = false
        startedAt = 0L
        runCatching {
            val manager = app.getSystemService(NotificationManager::class.java) ?: return
            if (!manager.areNotificationsEnabled()) return
            val phaseLabel = shortPhaseLabel(phase)
            val totalSec = elapsedMs / 1000L
            val elapsedText = String.format(java.util.Locale.getDefault(), "%02d:%02d", totalSec / 60L, totalSec % 60L)
            val metricStyle = Notification.MetricStyle()
                .addMetric(
                    Notification.Metric(
                        Notification.Metric.FixedText(phaseLabel),
                        "当前状态",
                        semanticStyleOf(phase)
                    )
                )
                .addMetric(
                    Notification.Metric(
                        Notification.Metric.FixedText(elapsedText),
                        "总耗时"
                    )
                )
                .setCriticalMetric(0)

            val builder = Notification.Builder(app, CHANNEL_ID)
                .setSmallIcon(phaseIconOf(phase))
                .setContentTitle(agentShortLabel(agent))
                .setContentText(taskTitle?.takeIf { it.isNotBlank() && !it.equals("New Chat", ignoreCase = true) } ?: phaseLabel)
                .setShortCriticalText(phaseLabel)
                .setOngoing(false)
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setShowWhen(false)
                .setTimeoutAfter(if (phase == AgentRunPhase.FAILED) 25_000L else 10_000L)
                .setStyle(metricStyle)
                .apply {
                    if (!modelName.isNullOrBlank()) setSubText(modelName)
                    app.packageManager.getLaunchIntentForPackage(app.packageName)?.let {
                        setContentIntent(
                            PendingIntent.getActivity(
                                app, NOTIFICATION_ID, it,
                                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                            )
                        )
                    }
                }
            manager.notify(NOTIFICATION_ID, builder.build())
        }.onFailure { Log.w(TAG, "Could not show finished agent notification", it) }
    }

    private fun applyLiveUpdateStyle(
        builder: Notification.Builder,
        active: List<AgentRunSnapshot>,
        startedAtMs: Long
    ) {
        if (active.size == 1) {
            val snap = active[0]
            val semanticStyle = semanticStyleOf(snap.phase)
            val total = snap.totalSteps
            if (total != null && total > 0) {
                val completed = snap.completedSteps.coerceIn(0, total)
                val progressStyle = Notification.ProgressStyle()
                    .addProgressSegment(
                        Notification.ProgressStyle.Segment(total)
                            .setSemanticStyle(semanticStyle)
                    )
                    .setProgress(completed)
                    .setStyledByProgress(true)
                builder.setStyle(progressStyle)
                return
            }

            // Android 17 MetricStyle: monochrome live phase + tool call count (no duplicate stopwatch; header chronometer shows elapsed time)
            val metricStyle = Notification.MetricStyle()
                .addMetric(
                    Notification.Metric(
                        Notification.Metric.FixedText(shortPhaseLabel(snap.phase)),
                        "当前状态",
                        semanticStyle
                    )
                )
            val totalOps = snap.operationCounts.sumOf { it.count }
            if (totalOps > 0) {
                metricStyle.addMetric(
                    Notification.Metric(
                        Notification.Metric.FixedText("$totalOps 次"),
                        "工具调用"
                    )
                )
            } else if (snap.activeSubagentCount > 0) {
                metricStyle.addMetric(
                    Notification.Metric(
                        Notification.Metric.FixedText("${snap.activeSubagentCount} 个"),
                        "子任务"
                    )
                )
            }
            metricStyle.setCriticalMetric(0)
            builder.setStyle(metricStyle)
        } else if (active.size > 1) {
            val metricStyle = Notification.MetricStyle()
                .addMetric(
                    Notification.Metric(
                        Notification.Metric.FixedText("${active.size} 个"),
                        "运行中",
                        Notification.SEMANTIC_STYLE_UNSPECIFIED
                    )
                )
                .setCriticalMetric(0)
            builder.setStyle(metricStyle)
        }
    }

    private fun buildContentTitle(
        app: Application,
        active: List<AgentRunSnapshot>
    ): String {
        if (active.size == 1) {
            return agentShortLabel(active[0].agent)
        }
        return app.resources.getQuantityString(R.plurals.agent_live_update_count, active.size, active.size)
    }

    private fun buildContentText(
        app: Application,
        active: List<AgentRunSnapshot>,
        conversationTitles: Map<String, String>
    ): String {
        val count = active.size
        if (count == 1) {
            val snap = active[0]
            val target = snap.targetObject?.trim()?.takeIf { it.isNotBlank() }?.let { raw ->
                if (raw.length > 44) raw.take(43) + "…" else raw
            }
            if (target != null) return target
            val baseLabel = snap.effectiveLabel.trim()
            if (baseLabel.isNotBlank() && baseLabel != shortPhaseLabel(snap.phase)) return baseLabel
            val convTitle = conversationTitles[snap.conversationId]
                ?.trim()
                ?.takeIf { it.isNotBlank() && !it.equals("New Chat", ignoreCase = true) }
            if (convTitle != null) return convTitle
            return shortPhaseLabel(snap.phase)
        }
        if (count > 0) {
            return active.take(2).joinToString(" · ") { snap ->
                "${agentShortLabel(snap.agent)}: ${shortPhaseLabel(snap.phase)}"
            }
        }
        return ""
    }

    private fun buildSemanticContent(snap: AgentRunSnapshot, content: String): CharSequence {
        if (content.isBlank()) return content
        val style = semanticStyleOf(snap.phase)
        if (style == Notification.SEMANTIC_STYLE_UNSPECIFIED || style == Notification.SEMANTIC_STYLE_INFO) {
            return content
        }
        return SpannableStringBuilder(content).apply {
            setSpan(
                Notification.createSemanticStyleAnnotation(style),
                0,
                length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
    }

    private fun buildShortChipText(active: List<AgentRunSnapshot>): String {
        if (active.isEmpty()) return ""
        if (active.size > 1) return "${active.size}个任务"
        val snap = active[0]
        val total = snap.totalSteps
        if (total != null && total > 0 && !snap.phase.needsAttention) {
            return "${snap.completedSteps.coerceIn(0, total)}/$total 步"
        }
        return shortPhaseLabel(snap.phase)
    }

    private fun shortPhaseLabel(phase: AgentRunPhase): String = when (phase) {
        AgentRunPhase.QUEUED -> "排队中"
        AgentRunPhase.WAITING_MODEL -> "思考中"
        AgentRunPhase.THINKING -> "思考中"
        AgentRunPhase.GENERATING -> "思考中"
        AgentRunPhase.READING -> "读取文件"
        AgentRunPhase.SEARCHING -> "搜索中"
        AgentRunPhase.EDITING -> "编辑文件"
        AgentRunPhase.RUNNING_COMMAND -> "执行命令"
        AgentRunPhase.CALLING_MCP -> "调用工具"
        AgentRunPhase.TESTING_BUILDING -> "执行命令"
        AgentRunPhase.DELEGATING -> "子任务"
        AgentRunPhase.WAITING_APPROVAL -> "等待授权"
        AgentRunPhase.WAITING_INPUT -> "等待回复"
        AgentRunPhase.COMPACTING -> "压缩上下文"
        AgentRunPhase.RETRYING, AgentRunPhase.RATE_LIMITED, AgentRunPhase.RECONNECTING -> "重试中"
        AgentRunPhase.COMPLETED -> "已完成"
        AgentRunPhase.FAILED -> "执行失败"
        AgentRunPhase.CANCELED, AgentRunPhase.INTERRUPTED -> phase.defaultLabel()
        else -> "运行中"
    }

    private fun phaseIconOf(phase: AgentRunPhase): Int = when (phase) {
        AgentRunPhase.THINKING, AgentRunPhase.WAITING_MODEL, AgentRunPhase.GENERATING -> R.drawable.ic_run_notification_thinking
        AgentRunPhase.WAITING_APPROVAL, AgentRunPhase.WAITING_INPUT -> R.drawable.ic_run_notification_approval
        AgentRunPhase.COMPLETED -> R.drawable.ic_run_notification_done
        AgentRunPhase.FAILED -> R.drawable.ic_run_notification_failed
        else -> R.drawable.ic_run_notification_terminal
    }

    private fun semanticStyleOf(phase: AgentRunPhase): Int = when (phase) {
        AgentRunPhase.WAITING_APPROVAL,
        AgentRunPhase.WAITING_INPUT,
        AgentRunPhase.RATE_LIMITED,
        AgentRunPhase.RETRYING,
        AgentRunPhase.RECONNECTING -> Notification.SEMANTIC_STYLE_CAUTION
        AgentRunPhase.FAILED -> Notification.SEMANTIC_STYLE_DANGER
        AgentRunPhase.COMPLETED -> Notification.SEMANTIC_STYLE_SAFE
        // Normal running states strictly stay monochrome (white/gray), matching AntiGem design principles.
        else -> Notification.SEMANTIC_STYLE_UNSPECIFIED
    }

    private fun agentShortLabel(agent: AgentKind): String = when (agent) {
        AgentKind.AGY -> "AGY"
        AgentKind.CLAUDE -> "Claude"
        AgentKind.OPENCODE -> "OpenCode"
        AgentKind.CODEX -> "Codex"
    }

    @Synchronized
    fun dismiss(intent: Intent) {
        if (generation != null && intent.getStringExtra(EXTRA_GENERATION) == generation) {
            dismissed = true
        }
    }
}

class AgentLiveUpdateDismissReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        AgentLiveUpdateNotification.dismiss(intent)
    }
}
