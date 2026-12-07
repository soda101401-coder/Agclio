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
import ai.antigem.domain.model.ToolSemanticCategory
import java.util.UUID

/**
 * Android 17 (API 37) Live Update for active agent turns (Dynamic Island / status bar chip / AOD).
 *
 * Uses native API 37 promoted templates without custom RemoteViews:
 * - Action-driven 24dp monochrome [DsRoundedIcons]-aligned small icons with dark neutral / semantic badge color.
 * - No redundant right-side largeIcon so real targetObject (file/command) and chronometer stay crisp and legible.
 * - Multi-segment [Notification.ProgressStyle] for both explicit plans and 3-stage phase progress.
 * - Native action buttons to jump straight into the active conversation or approval prompt.
 */
internal object AgentLiveUpdateNotification {
    private const val TAG = "AgentLiveUpdate"
    private const val CHANNEL_ID = "agent_live_updates"
    private const val NOTIFICATION_ID = 1341
    private const val EXTRA_GENERATION = "agent_live_update_generation"

    private const val COLOR_BADGE_NEUTRAL = 0xFF222734.toInt()
    private const val COLOR_BADGE_CAUTION = 0xFFB45309.toInt()
    private const val COLOR_BADGE_SAFE = 0xFF15803D.toInt()
    private const val COLOR_BADGE_DANGER = 0xFFB91C1C.toInt()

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
        activeSnapshots: List<AgentRunSnapshot>
    ) {
        val active = activeSnapshots.filter { it.isActive }
        val count = active.size
        val primary = active.firstOrNull()
        val titleText = buildContentTitle(app, active)
        val contentText = buildContentText(app, active)
        val chipText = buildShortChipText(app, active)
        val subText = buildSubText(active)
        val summaryKey = when (count) {
            0 -> ""
            1 -> "${primary!!.conversationId}|${primary.phase}|${primary.targetObject}|${primary.notice}|${primary.completedSteps}/${primary.totalSteps}|${primary.activeSubagentCount}|$titleText|$contentText|$chipText"
            else -> "multi|$count|$titleText|$contentText|$subText"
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

            val singlePhase = active.singleOrNull()?.phase
            val styledTitle = if (count == 1 && primary != null) {
                buildSemanticContent(primary.phase, titleText)
            } else {
                titleText
            }
            val openPendingIntent = buildOpenConversationIntent(app, primary?.conversationId)

            // ui-native: promoted notifications must use system templates; the OEM owns expansion and size.
            val builder = Notification.Builder(app, CHANNEL_ID)
                .setSmallIcon(actionIconOf(singlePhase))
                .setColor(badgeColorOf(singlePhase))
                .setSubText(subText)
                .setContentTitle(styledTitle)
                .setContentText(contentText)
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
                    applyLiveUpdateStyle(this, active, contentText)
                    openPendingIntent?.let { openPi ->
                        setContentIntent(openPi)
                        val primaryActionLabel = when (singlePhase) {
                            AgentRunPhase.WAITING_APPROVAL -> "立即审批"
                            AgentRunPhase.WAITING_INPUT -> "去回复"
                            else -> "打开会话"
                        }
                        addAction(Notification.Action.Builder(null, primaryActionLabel, openPi).build())
                    }
                    addAction(Notification.Action.Builder(null, "隐藏通知", deleteIntent).build())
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
     * Briefly displays a terminal-state notification before auto-clearing,
     * keeping elapsed time frozen and monochrome/semantic styling consistent.
     */
    @Synchronized
    fun showFinished(
        app: Application,
        agent: AgentKind,
        phase: AgentRunPhase
    ) {
        if (!phase.isTerminal) return
        lastCount = 0
        lastSummaryKey = ""
        generation = null
        dismissed = false
        startedAt = 0L
        runCatching {
            val manager = app.getSystemService(NotificationManager::class.java) ?: return
            if (!manager.areNotificationsEnabled()) return
            val phaseLabel = phase.compactLabel()
            val finishedText = when (phase) {
                AgentRunPhase.COMPLETED -> app.getString(R.string.agent_live_update_finished_done)
                AgentRunPhase.FAILED -> app.getString(R.string.agent_live_update_finished_failed)
                else -> app.getString(R.string.agent_live_update_finished_stopped)
            }
            val builder = Notification.Builder(app, CHANNEL_ID)
                .setSmallIcon(actionIconOf(phase))
                .setColor(badgeColorOf(phase))
                .setSubText(agentShortLabel(agent))
                .setContentTitle(buildSemanticContent(phase, phaseLabel))
                .setContentText(finishedText)
                .setShortCriticalText(phaseLabel)
                .setOngoing(false)
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setShowWhen(false)
                .setTimeoutAfter(if (phase == AgentRunPhase.FAILED) 25_000L else 10_000L)
                .apply {
                    buildOpenConversationIntent(app, null)?.let { setContentIntent(it) }
                }
            manager.notify(NOTIFICATION_ID, builder.build())
        }.onFailure { Log.w(TAG, "Could not show finished agent notification", it) }
    }

    private fun buildOpenConversationIntent(app: Application, conversationId: String?): PendingIntent? {
        val launch = app.packageManager.getLaunchIntentForPackage(app.packageName) ?: return null
        val intent = Intent(launch).apply {
            if (!conversationId.isNullOrBlank()) {
                putExtra(ChatRunNotification.EXTRA_CONVERSATION, conversationId)
            }
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        return PendingIntent.getActivity(
            app,
            NOTIFICATION_ID,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun applyLiveUpdateStyle(
        builder: Notification.Builder,
        active: List<AgentRunSnapshot>,
        contentText: String
    ) {
        val snap = active.singleOrNull()
        if (snap == null) {
            if (contentText.isNotBlank()) builder.setStyle(Notification.BigTextStyle().bigText(contentText))
            return
        }
        val total = snap.totalSteps?.takeIf { it > 0 }
        val semantic = semanticStyleOf(snap.phase)
        if (total != null && !snap.phase.needsAttention) {
            val done = snap.completedSteps.coerceIn(0, total)
            val style = Notification.ProgressStyle()
                .setProgress(done)
                .setStyledByProgress(true)
            if (done > 0) {
                style.addProgressSegment(
                    Notification.ProgressStyle.Segment(done).setSemanticStyle(semantic)
                )
            }
            val remaining = (total - done).coerceAtLeast(0)
            if (remaining > 0) {
                style.addProgressSegment(Notification.ProgressStyle.Segment(remaining))
            }
            builder.setStyle(style)
            return
        }
        // Planless single turn: map real phase onto a 3-stage native progress track (plan -> execute -> finalize).
        val stageProgress = phaseStageProgress(snap.phase)
        builder.setStyle(
            Notification.ProgressStyle()
                .addProgressSegment(Notification.ProgressStyle.Segment(1).setSemanticStyle(semantic))
                .addProgressSegment(Notification.ProgressStyle.Segment(1).setSemanticStyle(semantic))
                .addProgressSegment(Notification.ProgressStyle.Segment(1).setSemanticStyle(semantic))
                .setProgress(stageProgress)
                .setStyledByProgress(true)
        )
    }

    private fun phaseStageProgress(phase: AgentRunPhase): Int = when (phase) {
        AgentRunPhase.QUEUED, AgentRunPhase.WAITING_MODEL, AgentRunPhase.THINKING -> 1
        AgentRunPhase.READING, AgentRunPhase.SEARCHING, AgentRunPhase.EDITING,
        AgentRunPhase.RUNNING_COMMAND, AgentRunPhase.CALLING_MCP, AgentRunPhase.TESTING_BUILDING,
        AgentRunPhase.DELEGATING, AgentRunPhase.WAITING_APPROVAL, AgentRunPhase.WAITING_INPUT,
        AgentRunPhase.COMPACTING, AgentRunPhase.RETRYING, AgentRunPhase.RATE_LIMITED,
        AgentRunPhase.RECONNECTING -> 2
        AgentRunPhase.GENERATING, AgentRunPhase.COMPLETED -> 3
        else -> 1
    }

    private fun buildSubText(active: List<AgentRunSnapshot>): String {
        val snap = active.singleOrNull() ?: return "${active.size} 个任务"
        val total = snap.totalSteps?.takeIf { it > 0 }
        val base = agentShortLabel(snap.agent)
        return if (total != null && !snap.phase.needsAttention) {
            "$base · ${snap.completedSteps.coerceIn(0, total)}/$total"
        } else {
            base
        }
    }

    private fun buildContentTitle(
        app: Application,
        active: List<AgentRunSnapshot>
    ): String {
        val snap = active.singleOrNull()
        if (snap != null) {
            val phaseLabel = snap.phase.compactLabel()
            val target = snap.targetObject?.trim()?.takeIf { it.isNotBlank() }?.let { raw ->
                if (raw.length > 36) raw.take(35) + "…" else raw
            }
            return if (target != null) "$phaseLabel · $target" else "${agentShortLabel(snap.agent)} · $phaseLabel"
        }
        return app.resources.getQuantityString(R.plurals.agent_live_update_count, active.size, active.size)
    }

    private fun buildContentText(app: Application, active: List<AgentRunSnapshot>): String {
        val snap = active.singleOrNull() ?: return active.take(2).joinToString(" · ") {
            "${agentShortLabel(it.agent)}: ${it.phase.compactLabel()}"
        }
        val notice = snap.notice?.trim()?.takeIf { it.isNotBlank() }
        if (snap.phase.needsAttention && notice != null) return notice

        val parts = mutableListOf<String>()
        val total = snap.totalSteps?.takeIf { it > 0 }
        if (total != null && !snap.phase.needsAttention) {
            parts += app.getString(R.string.agent_live_update_steps, snap.completedSteps.coerceIn(0, total), total)
        }
        if (snap.activeSubagentCount > 0) {
            parts += "子任务 ${snap.activeSubagentCount} 个"
        }
        // Counts are observed tool operations, not plan steps or inferred progress.
        snap.operationCounts.filter { it.count > 0 }
            .sortedBy {
                when (it.category) {
                    ToolSemanticCategory.READ_FILE -> 0
                    ToolSemanticCategory.EDIT_FILE -> 1
                    ToolSemanticCategory.RUN_COMMAND -> 2
                    else -> 3
                }
            }
            .take((3 - parts.size).coerceAtLeast(0))
            .forEach { parts += app.getString(operationLabel(it.category), it.count) }
        if (parts.isEmpty() && notice != null) return notice
        return parts.joinToString(" · ").ifBlank { snap.effectiveLabel }
    }

    private fun operationLabel(category: ToolSemanticCategory): Int = when (category) {
        ToolSemanticCategory.READ_FILE -> R.string.agent_live_update_read
        ToolSemanticCategory.EDIT_FILE -> R.string.agent_live_update_edit
        ToolSemanticCategory.RUN_COMMAND -> R.string.agent_live_update_command
        ToolSemanticCategory.SEARCH -> R.string.agent_live_update_search
        ToolSemanticCategory.WEB -> R.string.agent_live_update_web
        ToolSemanticCategory.TEST_BUILD -> R.string.agent_live_update_test
        ToolSemanticCategory.MCP -> R.string.agent_live_update_mcp
        ToolSemanticCategory.SUBAGENT -> R.string.agent_live_update_subagent
        ToolSemanticCategory.PLAN -> R.string.agent_live_update_plan
        ToolSemanticCategory.INTERACTION -> R.string.agent_live_update_interaction
        ToolSemanticCategory.IMAGE -> R.string.agent_live_update_image
        ToolSemanticCategory.OTHER -> R.string.agent_live_update_tool
    }

    private fun buildSemanticContent(phase: AgentRunPhase, content: String): CharSequence {
        if (content.isBlank()) return content
        val style = semanticStyleOf(phase)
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

    private fun buildShortChipText(app: Application, active: List<AgentRunSnapshot>): String {
        if (active.isEmpty()) return ""
        if (active.size > 1) return app.getString(R.string.agent_live_update_chip_count, active.size)
        val snap = active[0]
        val total = snap.totalSteps?.takeIf { it > 0 }
        if (total != null && !snap.phase.needsAttention) {
            return "${snap.completedSteps.coerceIn(0, total)}/$total"
        }
        return snap.phase.compactLabel()
    }

    private fun actionIconOf(phase: AgentRunPhase?): Int = when (phase) {
        AgentRunPhase.THINKING, AgentRunPhase.WAITING_MODEL, AgentRunPhase.GENERATING,
        AgentRunPhase.COMPACTING -> R.drawable.ic_live_update_thinking
        AgentRunPhase.SEARCHING -> R.drawable.ic_live_update_search
        AgentRunPhase.READING -> R.drawable.ic_live_update_reading
        AgentRunPhase.EDITING -> R.drawable.ic_live_update_editing
        AgentRunPhase.CALLING_MCP -> R.drawable.ic_live_update_mcp
        AgentRunPhase.DELEGATING -> R.drawable.ic_live_update_branch
        AgentRunPhase.WAITING_APPROVAL, AgentRunPhase.WAITING_INPUT, AgentRunPhase.RATE_LIMITED,
        AgentRunPhase.RETRYING, AgentRunPhase.RECONNECTING -> R.drawable.ic_live_update_waiting
        AgentRunPhase.COMPLETED -> R.drawable.ic_live_update_done
        AgentRunPhase.FAILED, AgentRunPhase.CANCELED, AgentRunPhase.INTERRUPTED -> R.drawable.ic_live_update_stopped
        else -> R.drawable.ic_live_update_working
    }

    private fun badgeColorOf(phase: AgentRunPhase?): Int = when (phase) {
        AgentRunPhase.WAITING_APPROVAL,
        AgentRunPhase.WAITING_INPUT,
        AgentRunPhase.RATE_LIMITED,
        AgentRunPhase.RETRYING,
        AgentRunPhase.RECONNECTING -> COLOR_BADGE_CAUTION
        AgentRunPhase.COMPLETED -> COLOR_BADGE_SAFE
        AgentRunPhase.FAILED,
        AgentRunPhase.CANCELED,
        AgentRunPhase.INTERRUPTED -> COLOR_BADGE_DANGER
        else -> COLOR_BADGE_NEUTRAL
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
