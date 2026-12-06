package ai.antigem.data.agent

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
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
 * Uses native API 37 templates without custom RemoteViews:
 * - [Notification.ProgressStyle] with semantic-colored segments when a task plan has known total steps.
 * - BigText/Standard Style otherwise, with a compact operation summary and native illustration slot.
 * - Native header chronometer for elapsed time.
 * - Shared compact phase labels with the composer status pill; the chip retains the brand mark.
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
        activeSnapshots: List<AgentRunSnapshot>
    ) {
        val active = activeSnapshots.filter { it.isActive }
        val count = active.size
        val primary = active.firstOrNull()
        val titleText = buildContentTitle(app, active)
        val contentText = buildContentText(app, active)
        val chipText = buildShortChipText(app, active)
        val summaryKey = when (count) {
            0 -> ""
            1 -> "${primary!!.conversationId}|${primary.phase}|${primary.completedSteps}/${primary.totalSteps}|$titleText|$contentText|$chipText"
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

            val styledTitle = if (count == 1 && primary != null) {
                buildSemanticContent(primary.phase, titleText)
            } else {
                titleText
            }
            val illustration = illustrationOf(active.singleOrNull()?.phase)

            // ui-native: promoted notifications must use system templates; the OEM owns expansion and size.
            val builder = Notification.Builder(app, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_agclio_notification)
                .setLargeIcon(Icon.createWithResource(app, illustration))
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
     * Briefly displays a terminal-state notification before auto-clearing,
     * keeping elapsed time frozen and monochrome/semantic styling consistent.
     */
    @Synchronized
    fun showFinished(
        app: Application,
        agent: AgentKind,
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
            val phaseLabel = phase.compactLabel()
            val totalSec = elapsedMs / 1000L
            val elapsedText = String.format(java.util.Locale.getDefault(), "%02d:%02d", totalSec / 60L, totalSec % 60L)
            val finishedText = app.getString(R.string.agent_live_update_elapsed, elapsedText)

            val builder = Notification.Builder(app, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_agclio_notification)
                .setLargeIcon(Icon.createWithResource(app, illustrationOf(phase)))
                .setContentTitle(buildSemanticContent(phase, "${agentShortLabel(agent)} · $phaseLabel"))
                .setContentText(finishedText)
                .setShortCriticalText(phaseLabel)
                .setOngoing(false)
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setShowWhen(false)
                .setTimeoutAfter(if (phase == AgentRunPhase.FAILED) 25_000L else 10_000L)
                .apply {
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
        contentText: String
    ) {
        val snap = active.singleOrNull()
        val total = snap?.totalSteps
        // Only known native plan totals get a progress bar. Otherwise allow text to wrap
        // in the expanded native template instead of forcing a fixed-height custom card.
        if (snap == null || total == null || total <= 0 || snap.phase.needsAttention) {
            if (contentText.isNotBlank()) builder.setStyle(Notification.BigTextStyle().bigText(contentText))
            return
        }
        builder.setStyle(
            Notification.ProgressStyle()
                .addProgressSegment(
                    Notification.ProgressStyle.Segment(total)
                        .setSemanticStyle(semanticStyleOf(snap.phase))
                )
                .setProgress(snap.completedSteps.coerceIn(0, total))
                .setStyledByProgress(true)
        )
    }

    private fun buildContentTitle(
        app: Application,
        active: List<AgentRunSnapshot>
    ): String {
        val snap = active.singleOrNull()
        if (snap != null) return "${agentShortLabel(snap.agent)} · ${snap.phase.compactLabel()}"
        return app.resources.getQuantityString(R.plurals.agent_live_update_count, active.size, active.size)
    }

    private fun buildContentText(app: Application, active: List<AgentRunSnapshot>): String {
        val snap = active.singleOrNull() ?: return active.take(2).joinToString(" · ") {
            "${agentShortLabel(it.agent)}: ${it.phase.compactLabel()}"
        }
        val parts = mutableListOf<String>()
        val total = snap.totalSteps?.takeIf { it > 0 }
        if (total != null && !snap.phase.needsAttention) {
            parts += app.getString(R.string.agent_live_update_steps, snap.completedSteps.coerceIn(0, total), total)
        }
        // Counts are observed tool operations, not plan steps or inferred progress.
        snap.operationCounts.filter { it.count > 0 }
            .sortedBy { when (it.category) {
                ToolSemanticCategory.READ_FILE -> 0
                ToolSemanticCategory.EDIT_FILE -> 1
                ToolSemanticCategory.RUN_COMMAND -> 2
                else -> 3
            } }
            .take(3 - parts.size)
            .forEach { parts += app.getString(operationLabel(it.category), it.count) }
        return parts.joinToString(" · ")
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
        return active[0].phase.compactLabel()
    }

    private fun illustrationOf(phase: AgentRunPhase?): Int = when (phase) {
        AgentRunPhase.THINKING, AgentRunPhase.WAITING_MODEL, AgentRunPhase.GENERATING,
        AgentRunPhase.COMPACTING -> R.drawable.ic_live_update_thinking
        AgentRunPhase.READING, AgentRunPhase.SEARCHING -> R.drawable.ic_live_update_reading
        AgentRunPhase.EDITING -> R.drawable.ic_live_update_editing
        AgentRunPhase.WAITING_APPROVAL, AgentRunPhase.WAITING_INPUT, AgentRunPhase.RATE_LIMITED,
        AgentRunPhase.RETRYING, AgentRunPhase.RECONNECTING -> R.drawable.ic_live_update_waiting
        AgentRunPhase.COMPLETED -> R.drawable.ic_live_update_done
        AgentRunPhase.FAILED, AgentRunPhase.CANCELED, AgentRunPhase.INTERRUPTED -> R.drawable.ic_live_update_stopped
        else -> R.drawable.ic_live_update_working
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
