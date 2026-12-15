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
import android.os.Build
import androidx.annotation.RequiresApi
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.format.DateUtils
import android.util.Log
import ai.antigem.core.resources.R
import ai.antigem.data.adb.ShizukuHyperIslandBypass
import ai.antigem.core.resources.AppleChatPalette
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.ToolSemanticCategory
import java.util.UUID

/**
 * Android 17 (API 37) Live Update for active agent turns (Dynamic Island / status bar chip / AOD).
 *
 * Uses native API 37 promoted templates, with an optional OEM focus view:
 * - Native small-icon vectors retain the status-bar safe zone; the optional focus view fits bare glyphs to 80/106.
 * - Single card-wide content intent without a trailing large icon so full horizontal width stays available for single-line text.
 * - Native progress only for an explicit plan; ordinary phases use a concise single-line text summary.
 * - System dismissal remains available without a redundant action row.
 */
internal object AgentLiveUpdateNotification {
    private const val TAG = "AgentLiveUpdate"
    private const val CHANNEL_ID = "agent_live_updates"
    private const val NOTIFICATION_ID = 1341
    private const val EXTRA_GENERATION = "agent_live_update_generation"
    private const val EXTRA_LIVE_ACTION = "agent_live_update_action"
    private const val EXTRA_CONVERSATION_ID = "agent_live_update_conversation_id"
    internal const val ACTION_APPROVE_ONCE = "approve_once"
    internal const val ACTION_REJECT = "reject"
    internal const val ACTION_STOP = "stop"
    private const val REQUEST_CODE_APPROVE = 1342
    private const val REQUEST_CODE_REJECT = 1343
    private const val REQUEST_CODE_STOP = 1344
    private const val THEME_PREFS_NAME = "app_themes"

    private data class IslandAccentPalette(
        val active: Int,
        val caution: Int,
        val safe: Int,
        val danger: Int,
        val apple: Boolean = false
    )

    // Vivid high-contrast dark-glass island accents harmonized with each ChatPalettePreset.
    private val PALETTE_FOCUSED = IslandAccentPalette(
        active = 0xFF38BDF8.toInt(),
        caution = 0xFFFBBF24.toInt(),
        safe = 0xFF4ADE80.toInt(),
        danger = 0xFFF87171.toInt()
    )
    private val PALETTE_CLASSIC = IslandAccentPalette(
        active = 0xFF4F8BFF.toInt(),
        caution = 0xFFF5B73B.toInt(),
        safe = 0xFF34D399.toInt(),
        danger = 0xFFFF5C6C.toInt()
    )
    private val PALETTE_FOCUSED_LIGHT = IslandAccentPalette(
        active = 0xFF0369A1.toInt(),
        caution = 0xFF925600.toInt(),
        safe = 0xFF15803D.toInt(),
        danger = 0xFFC81E1E.toInt()
    )
    private val PALETTE_CLASSIC_LIGHT = IslandAccentPalette(
        active = 0xFF175AC4.toInt(),
        caution = 0xFF855800.toInt(),
        safe = 0xFF08783A.toInt(),
        danger = 0xFFC52F42.toInt()
    )
    private val PALETTE_VIVID_LIGHT = IslandAccentPalette(
        active = 0xFF2146C7.toInt(),
        caution = 0xFF896000.toInt(),
        safe = 0xFF397500.toInt(),
        danger = 0xFFCF2035.toInt()
    )
    private fun appleIslandPalette(dark: Boolean) = AppleChatPalette.colors(dark).let {
        IslandAccentPalette(it.activity.toInt(), it.warning.toInt(), it.success.toInt(),
            it.error.toInt(), apple = true)
    }
    private val PALETTE_VIVID = IslandAccentPalette(
        active = 0xFF00C8FF.toInt(),
        caution = 0xFFFFD60A.toInt(),
        safe = 0xFF8CE02C.toInt(),
        danger = 0xFFFF3B5C.toInt()
    )

    private var lastCount = -1
    private var lastPostedWithShizukuBypass = false
    private var lastSummaryKey: String? = null
    private var channelLocales: android.os.LocaleList? = null
    private var generation: String? = null
    private var postedGeneration: String? = null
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
            channelLocales = app.resources.configuration.locales
        }.onFailure { Log.w(TAG, "Could not initialize agent notification channel", it) }
    }

    @Synchronized
    fun update(
        app: Application,
        activeSnapshots: List<AgentRunSnapshot>,
        conversations: List<Conversation> = emptyList()
    ) {
        val active = activeSnapshots.filter { it.isActive }
        val count = active.size
        val attentionTarget = active.firstOrNull { it.phase.needsAttention }
        val primary = attentionTarget ?: active.firstOrNull()
        val displayPhase = active.singleOrNull()?.phase ?: attentionTarget?.phase
        val darkPalette = resolveIslandPalette(app)
        val badgeColor = badgeColorOf(darkPalette, displayPhase)
        val lightBadgeColor = badgeColorOf(resolveIslandPalette(app, dark = false), displayPhase)
        val conversation = primary?.let { snap -> conversations.firstOrNull { it.id == snap.conversationId } }
        val layout = AgentLiveUpdateLayout(app)
        val phone = ai.antigem.data.automation.AutomationControl.status.value
        val rawTitle = if (count == 1 && attentionTarget == null && phone.activity != null) {
            if (phone.request != null) app.getString(R.string.phone_waiting)
            else app.getString(R.string.phone_running, phone.activity)
        } else buildContentTitle(app, active)
        val rawContent = buildContentText(app, active, conversation, conversations)
        val fixedCard = count >= 1 && (count > 1 || primary?.totalSteps?.let { it > 0 } != true)
        val titleText = rawTitle
        val contentText = rawContent
        val chipText = buildShortChipText(app, active)
        val subText = buildSubText(app, active)
        val contentKey = when (count) {
            0 -> ""
            1 -> "${primary!!.conversationId}|${primary.phase}|${primary.completedSteps}/${primary.totalSteps}|$badgeColor|$lightBadgeColor|${darkPalette.apple}|$rawTitle|$rawContent|$titleText|$contentText|$chipText"
            else -> "multi|$count|${attentionTarget?.conversationId}|${attentionTarget?.phase}|$badgeColor|$lightBadgeColor|${darkPalette.apple}|$titleText|$contentText|$chipText|$subText"
        }
        val previousCount = lastCount
        val wasIdle = previousCount <= 0
        // Track the task lifecycle separately from the last successfully posted presentation.
        lastCount = count
        runCatching {
            val manager = app.getSystemService(NotificationManager::class.java) ?: return
            if (count == 0) {
                generation = null
                postedGeneration = null
                dismissed = false
                startedAt = 0L
                if (previousCount != 0 || lastSummaryKey != "") {
                    if (lastPostedWithShizukuBypass && ShizukuHyperIslandBypass.isReady()) {
                        ShizukuHyperIslandBypass.dispatchWithXmsfBlocked(app) { manager.cancel(NOTIFICATION_ID) }
                    } else {
                        manager.cancel(NOTIFICATION_ID)
                    }
                }
                lastPostedWithShizukuBypass = false
                lastSummaryKey = ""
                return
            }
            val earliestStart = active.mapNotNull { it.startedAtMs?.takeIf { ts -> ts > 0L } }.minOrNull()
            if (wasIdle || generation == null) {
                generation = UUID.randomUUID().toString()
                startedAt = earliestStart ?: System.currentTimeMillis()
                dismissed = false
                lastSummaryKey = null
            } else if (earliestStart != null && (startedAt == 0L || earliestStart < startedAt)) {
                startedAt = earliestStart
            }
            if (dismissed) return
            if (!manager.areNotificationsEnabled()) {
                lastSummaryKey = null
                return
            }
            // Check OEM capability on existing state events, not on an added polling timer.
            val island = ChatCompletionMonitor.island.value
            val xiaomiCustom = island && ChatCompletionMonitor.xiaomiCustomIsland.value
            val shizukuBypassReady = ShizukuHyperIslandBypass.isReady()
            val focus = if (xiaomiCustom && fixedCard) {
                layout.focusPresentation(shizukuBypassAvailable = shizukuBypassReady)
            } else null
            val useXiaomiFocus = focus?.allowed == true
            val useNativePromoted = shouldRequestNativePromotion(
                islandEnabled = island,
                sdkInt = Build.VERSION.SDK_INT,
                xiaomiFocusActive = useXiaomiFocus
            )
            val promotedAllowed = if (useNativePromoted) {
                runCatching { manager.canPostPromotedNotifications() }.getOrDefault(false)
            } else false
            val locales = app.resources.configuration.locales
            if (channelLocales != locales) initialize(app)
            val summaryKey = "$locales|$contentKey|$startedAt|$island|$focus|$promotedAllowed"
            if (previousCount == count && summaryKey == lastSummaryKey) return
            val token = generation ?: return
            val dismissIntent = Intent(app, AgentLiveUpdateDismissReceiver::class.java).apply {
                data = Uri.parse("antigem://agent-live-update/$token")
                putExtra(EXTRA_GENERATION, token)
            }
            val deleteIntent = PendingIntent.getBroadcast(
                app, 0, dismissIntent, PendingIntent.FLAG_IMMUTABLE
            )

            val styledTitle = if (displayPhase != null) {
                buildSemanticContent(displayPhase, titleText)
            } else {
                titleText
            }
            val openPendingIntent = buildOpenConversationIntent(app, primary?.conversationId)

            // ui-native: promoted notifications must use system templates; the OEM owns expansion and size.
            val builder = Notification.Builder(app, CHANNEL_ID)
                .setSmallIcon(actionIconOf(displayPhase))
                .setColor(badgeColor)
                .apply {
                    if (focus?.mode != AgentLiveUpdateLayout.FocusMode.CUSTOM) {
                        setLargeIcon(layout.brandLargeIcon(actionIconOf(displayPhase), badgeColor))
                    }
                    if (subText.isNotBlank()) setSubText(subText)
                }
                .setContentTitle(styledTitle)
                .setContentText(contentText)
                .apply {
                    // HyperOS 3/4 routes PROMOTED_ONGOING notifications through its native Live Update
                    // FakeBigIsland bridge (miui.focus.pic_liveupdate), overriding miui.focus.param
                    // and custom DIY island views. Only request native promotion when Xiaomi focus
                    // payloads are not active (non-Xiaomi, denied/unavailable, plans, or multi-task).
                    if (useNativePromoted) {
                        setShortCriticalText(chipText)
                        setRequestPromotedOngoing(true)
                    }
                }
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setWhen(startedAt)
                .setShowWhen(true)
                .setUsesChronometer(true)
                .setDeleteIntent(deleteIntent)
                .apply {
                    applyLiveUpdateStyle(this, active, contentText, island)
                    openPendingIntent?.let { pi ->
                        setContentIntent(pi)
                        val convId = primary?.conversationId?.takeIf { it.isNotBlank() }
                        if (displayPhase == AgentRunPhase.WAITING_APPROVAL && convId != null) {
                            addAction(
                                Notification.Action.Builder(
                                    null,
                                    app.getString(R.string.live_agent_allow_once),
                                    buildLiveActionIntent(app, ACTION_APPROVE_ONCE, convId, REQUEST_CODE_APPROVE)
                                ).build()
                            )
                            addAction(
                                Notification.Action.Builder(
                                    null,
                                    app.getString(R.string.agent_approval_panel_deny),
                                    buildLiveActionIntent(app, ACTION_REJECT, convId, REQUEST_CODE_REJECT)
                                ).build()
                            )
                            val actionLabel = app.getString(R.string.agent_live_update_action_review)
                            addAction(Notification.Action.Builder(null, actionLabel, pi).build())
                        } else if (displayPhase?.needsAttention == true) {
                            val actionLabel = app.getString(R.string.agent_live_update_action_review)
                            addAction(Notification.Action.Builder(null, actionLabel, pi).build())
                        }
                    }
                }

            val notification = builder.build()
            // ui-native: OEM standard + DIY extras are optional; explicit plans retain native progress.
            val focusReady = if (primary != null && focus?.allowed == true) {
                val needsAttn = displayPhase?.needsAttention == true
                runCatching {
                    layout.addFocusExtras(notification, focus, rawTitle,
                        rawContent, chipText, actionIconOf(displayPhase),
                        badgeColor, lightBadgeColor, darkPalette.apple, startedAt,
                        !needsAttn, postedGeneration != token, openPendingIntent,
                        statusTag = if (needsAttn) displayPhase?.liveLabel(app) else null,
                        statusTagColor = badgeColor)
                }.onFailure { Log.w(TAG, "Focus payload unavailable; native notification retained", it) }
                    .getOrDefault(false)
            } else true
            if (focus?.usedShizukuBypass == true && focusReady) {
                lastPostedWithShizukuBypass = true
                ShizukuHyperIslandBypass.dispatchWithXmsfBlocked(app) {
                    manager.notify(NOTIFICATION_ID, notification)
                }
            } else {
                lastPostedWithShizukuBypass = false
                manager.notify(NOTIFICATION_ID, notification)
            }
            postedGeneration = token
            // Never suppress a retry after a failed post or local DIY construction.
            lastSummaryKey = if (focusReady) summaryKey else null
            Log.d(TAG, "posted focus=${focus?.mode ?: "NATIVE_PLAN_OR_MULTI"}, " +
                "standard=${notification.extras.containsKey(AgentLiveUpdateFocusParams.STANDARD_KEY)}, " +
                "custom=${notification.extras.containsKey(AgentLiveUpdateFocusParams.CUSTOM_KEY)}, " +
                "allowed=$promotedAllowed")
        }.onFailure {
            lastSummaryKey = null
            Log.w(TAG, "Could not update agent notification", it)
        }
    }

    /**
     * Briefly displays a terminal-state notification before auto-clearing,
     * keeping elapsed time frozen and monochrome/semantic styling consistent.
     */
    @Synchronized
    fun showFinished(
        app: Application,
        agent: AgentKind,
        phase: AgentRunPhase,
        conversationId: String,
        taskStartedAtMs: Long?,
        displayName: String = ""
    ) {
        if (!phase.isTerminal) return
        val elapsed = taskStartedAtMs?.takeIf { it > 0L }?.let {
            DateUtils.formatElapsedTime(((System.currentTimeMillis() - it) / 1000L).coerceAtLeast(0L))
        }
        lastCount = 0
        lastSummaryKey = ""
        generation = null
        postedGeneration = null
        dismissed = false
        startedAt = 0L
        runCatching {
            val manager = app.getSystemService(NotificationManager::class.java) ?: return
            if (!manager.areNotificationsEnabled()) return
            if (channelLocales != app.resources.configuration.locales) initialize(app)
            val phaseLabel = phase.liveLabel(app)
            val finishedText = when (phase) {
                AgentRunPhase.COMPLETED -> app.getString(R.string.agent_live_update_finished_done)
                AgentRunPhase.FAILED -> app.getString(R.string.agent_live_update_finished_failed)
                else -> app.getString(R.string.agent_live_update_finished_stopped)
            }
            val finColor = badgeColorOf(resolveIslandPalette(app), phase)
            val island = ChatCompletionMonitor.island.value
            val xiaomiCustom = island && ChatCompletionMonitor.xiaomiCustomIsland.value
            val finLayout = AgentLiveUpdateLayout(app)
            val shizukuBypassReady = ShizukuHyperIslandBypass.isReady()
            val focus = if (xiaomiCustom) finLayout.focusPresentation(shizukuBypassAvailable = shizukuBypassReady) else null
            val useXiaomiFocus = focus?.allowed == true
            val useNativePromoted = shouldRequestNativePromotion(
                islandEnabled = island,
                sdkInt = Build.VERSION.SDK_INT,
                xiaomiFocusActive = useXiaomiFocus
            )
            val builder = Notification.Builder(app, CHANNEL_ID)
                .setSmallIcon(actionIconOf(phase))
                .setColor(finColor)
                .apply {
                    if (focus?.mode != AgentLiveUpdateLayout.FocusMode.CUSTOM) {
                        setLargeIcon(finLayout.brandLargeIcon(actionIconOf(phase), finColor))
                    }
                }
                .setSubText(listOfNotNull(displayName.ifBlank { agentShortLabel(agent) }, elapsed).joinToString(" · "))
                .setContentTitle(buildSemanticContent(phase, phaseLabel))
                .setContentText(finishedText)
                .apply { if (useNativePromoted) setShortCriticalText(phaseLabel) }
                .setOngoing(false)
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setShowWhen(false)
                .setTimeoutAfter(if (phase == AgentRunPhase.FAILED) 20_000L else 8_000L)
                .apply {
                    buildOpenConversationIntent(app, conversationId)?.let { pi ->
                        setContentIntent(pi)
                        if (phase == AgentRunPhase.FAILED) {
                            val actionLabel = app.getString(R.string.agent_live_update_action_details)
                            addAction(Notification.Action.Builder(null, actionLabel, pi).build())
                        }
                    }
                }
            val notification = builder.build()
            if (focus?.allowed == true) {
                runCatching {
                    finLayout.addFocusExtras(
                        notification, focus, phaseLabel, finishedText, phaseLabel,
                        actionIconOf(phase), finColor,
                        badgeColorOf(resolveIslandPalette(app, dark = false), phase),
                        resolveIslandPalette(app).apple,
                        taskStartedAtMs?.takeIf { it > 0L } ?: System.currentTimeMillis(),
                        animate = false, firstPost = false,
                        openIntent = notification.contentIntent,
                        statusTag = phaseLabel, statusTagColor = finColor, frozenChronometer = true
                    )
                }.onFailure { Log.w(TAG, "Finished focus payload skipped", it) }
            }
            val needsShizukuDispatch = (focus?.usedShizukuBypass == true || lastPostedWithShizukuBypass) && shizukuBypassReady
            lastPostedWithShizukuBypass = false
            if (needsShizukuDispatch) {
                ShizukuHyperIslandBypass.dispatchWithXmsfBlocked(app) {
                    manager.notify(NOTIFICATION_ID, notification)
                }
            } else {
                manager.notify(NOTIFICATION_ID, notification)
            }
        }.onFailure { Log.w(TAG, "Could not show finished agent notification", it) }
    }

    private fun resolveIslandPalette(context: Context, dark: Boolean = true): IslandAccentPalette {
        val prefs = runCatching {
            context.applicationContext.getSharedPreferences(THEME_PREFS_NAME, Context.MODE_PRIVATE)
        }.getOrNull() ?: return if (dark) PALETTE_FOCUSED else PALETTE_FOCUSED_LIGHT
        val base = when (prefs.getString("chat_palette_preset", null)) {
            "CLASSIC" -> if (dark) PALETTE_CLASSIC else PALETTE_CLASSIC_LIGHT
            AppleChatPalette.STORED_PRESET -> appleIslandPalette(dark)
            "VIVID" -> if (dark) PALETTE_VIVID else PALETTE_VIVID_LIGHT
            else -> if (dark) PALETTE_FOCUSED else PALETTE_FOCUSED_LIGHT
        }
        if (!prefs.getBoolean("chat_palette_custom", false)) return base
        val mode = if (dark) "dark" else "light"
        val activityRole = if (base.apple) "ACTIVITY" else "LINK"
        return base.copy(
            active = parseHex(prefs.getString("chat_palette_${mode}_$activityRole", null)) ?: base.active,
            caution = parseHex(prefs.getString("chat_palette_${mode}_WARNING", null)) ?: base.caution,
            safe = parseHex(prefs.getString("chat_palette_${mode}_SUCCESS", null)) ?: base.safe,
            danger = parseHex(prefs.getString("chat_palette_${mode}_ERROR", null)) ?: base.danger
        )
    }

    private fun parseHex(text: String?): Int? {
        val digits = text?.trim()?.removePrefix("#") ?: return null
        if (digits.length != 6 || !digits.all { it in '0'..'9' || it.lowercaseChar() in 'a'..'f' }) return null
        return digits.toInt(16) or (0xFF shl 24)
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
        contentText: String,
        island: Boolean
    ) {
        val snap = active.singleOrNull()
        if (snap == null) {
            if (contentText.isNotBlank()) builder.setStyle(Notification.BigTextStyle().bigText(contentText))
            return
        }
        val total = snap.totalSteps?.takeIf { it > 0 }
        if (total != null && !snap.phase.needsAttention) {
            val done = snap.completedSteps.coerceIn(0, total)
            if (island && Build.VERSION.SDK_INT >= 36) {
                applyPromotedProgressStyle(builder, snap.phase, done, total)
            } else {
                builder.setProgress(total, done, false)
            }
        }
    }

    @RequiresApi(36)
    private fun applyPromotedProgressStyle(
        builder: Notification.Builder,
        phase: AgentRunPhase,
        done: Int,
        total: Int
    ) {
        val style = Notification.ProgressStyle()
            .setProgress(done)
            .setStyledByProgress(true)
        if (done > 0) {
            val doneSegment = Notification.ProgressStyle.Segment(done).apply {
                if (Build.VERSION.SDK_INT >= 37) {
                    setSemanticStyle(semanticStyleOf(phase))
                }
            }
            style.addProgressSegment(doneSegment)
        }
        val remaining = (total - done).coerceAtLeast(0)
        if (remaining > 0) {
            style.addProgressSegment(Notification.ProgressStyle.Segment(remaining))
        }
        builder.setStyle(style)
    }

    // The notification layer uses the same resources as the chat UI without depending on Compose.
    private fun AgentRunPhase.liveLabel(app: Application): String = app.getString(when (this) {
        AgentRunPhase.IDLE -> R.string.agclio_chat_run_phase_idle
        AgentRunPhase.QUEUED -> R.string.agclio_execution_state_queued
        AgentRunPhase.WAITING_MODEL -> R.string.agclio_chat_run_phase_waiting_model
        AgentRunPhase.THINKING -> R.string.run_notification_thinking
        AgentRunPhase.GENERATING -> R.string.agclio_chat_run_phase_generating
        AgentRunPhase.READING -> R.string.agclio_chat_run_phase_reading
        AgentRunPhase.SEARCHING -> R.string.agclio_chat_run_phase_searching
        AgentRunPhase.EDITING -> R.string.agclio_chat_run_phase_editing
        AgentRunPhase.RUNNING_COMMAND -> R.string.agclio_chat_run_phase_running_command
        AgentRunPhase.CALLING_MCP -> R.string.agclio_chat_run_phase_calling_mcp
        AgentRunPhase.TESTING_BUILDING -> R.string.agclio_chat_run_phase_testing_building
        AgentRunPhase.DELEGATING -> R.string.agclio_chat_run_phase_delegating
        AgentRunPhase.WAITING_APPROVAL -> R.string.agclio_execution_state_waiting_approval
        AgentRunPhase.WAITING_INPUT -> R.string.agclio_execution_state_waiting_input
        AgentRunPhase.COMPACTING -> R.string.agclio_chat_run_phase_compacting
        AgentRunPhase.RETRYING -> R.string.agclio_chat_run_phase_retrying
        AgentRunPhase.RATE_LIMITED -> R.string.agclio_chat_run_phase_rate_limited
        AgentRunPhase.RECONNECTING -> R.string.agclio_chat_run_phase_reconnecting
        AgentRunPhase.COMPLETED -> R.string.agclio_execution_state_success
        AgentRunPhase.INTERRUPTED -> R.string.agclio_chat_run_phase_interrupted
        AgentRunPhase.FAILED -> R.string.run_notification_failed
        AgentRunPhase.CANCELED -> R.string.agclio_execution_state_canceled
    })

    private fun buildSubText(app: Application, active: List<AgentRunSnapshot>): String {
        if (active.size <= 1) return ""
        return app.getString(R.string.agent_live_update_chip_count, active.size)
    }

    private fun buildContentTitle(
        app: Application,
        active: List<AgentRunSnapshot>
    ): String {
        val snap = active.singleOrNull()
        if (snap != null) {
            val base = snap.label.takeUnless { it.isBlank() || it == snap.phase.defaultLabel() || it == snap.phase.compactLabel() }
                ?: snap.phase.liveLabel(app)
            val target = snap.targetObject?.trim()?.takeIf { it.isNotEmpty() }
            return if (target != null && !base.contains(target, ignoreCase = true)) {
                "$base · $target"
            } else {
                base
            }
        }
        val attentionCount = active.count { it.phase.needsAttention }
        if (attentionCount > 0) {
            return buildSubText(app, active) + " · " + app.getString(R.string.live_agent_pending, attentionCount)
        }
        return app.resources.getQuantityString(R.plurals.agent_live_update_count, active.size, active.size)
    }

    private fun buildContentText(
        app: Application,
        active: List<AgentRunSnapshot>,
        conversation: Conversation?,
        conversations: List<Conversation> = emptyList(),
    ): String {
        val snap = active.singleOrNull()
        if (snap != null) {
            val agent = if (conversation?.paseo == true) "Paseo" else agentShortLabel(snap.agent)
            val ops = buildCompactOperationsText(app, snap, maxItems = 2)
            val steps = snap.totalSteps?.takeIf { it > 0 }?.let { "${snap.completedSteps.coerceIn(0, it)}/$it" }
            if (ops.isNotBlank() || steps != null) {
                return listOfNotNull(agent, ops.takeIf { it.isNotBlank() }, steps).joinToString(" · ")
            }
            val notice = snap.notice?.trim()
            if (snap.phase.needsAttention && !notice.isNullOrEmpty()) {
                return "$agent · $notice"
            }
            val model = snap.displayName.trim().takeIf { it.isNotEmpty() && !it.equals(agent, ignoreCase = true) }
                ?: conversation?.modelId?.trim()?.takeIf { it.isNotEmpty() && !it.equals(agent, ignoreCase = true) }
            if (model != null) return if (model.startsWith("$agent · ", ignoreCase = true)) model else "$agent · $model"
            return agent
        }
        val convById = conversations.associateBy { it.id }
        fun shortName(item: AgentRunSnapshot): String =
            if (convById[item.conversationId]?.paseo == true) "Paseo" else agentShortLabel(item.agent)
        val attention = active.firstOrNull { it.phase.needsAttention }
        if (attention != null) {
            val others = active.size - 1
            return app.getString(R.string.live_agent_others, shortName(attention), attention.phase.liveLabel(app), others)
        }
        val names = active.map(::shortName).distinct()
        return if (names.size <= 3) names.joinToString(" · ")
        else app.getString(R.string.live_agent_many, names.take(2).joinToString(" · "), active.size)
    }

    private fun buildCompactOperationsText(
        app: Application,
        snap: AgentRunSnapshot,
        maxItems: Int
    ): String = snap.operationCounts
        .asSequence()
        .filter { it.count > 0 }
        .take(maxItems)
        .joinToString(" · ") { op ->
            val resId = when (op.category) {
                ToolSemanticCategory.READ_FILE -> R.string.agent_live_update_read
                ToolSemanticCategory.SEARCH -> R.string.agent_live_update_search
                ToolSemanticCategory.EDIT_FILE -> R.string.agent_live_update_edit
                ToolSemanticCategory.RUN_COMMAND -> R.string.agent_live_update_command
                ToolSemanticCategory.TEST_BUILD -> R.string.agent_live_update_test
                ToolSemanticCategory.MCP -> R.string.agent_live_update_mcp
                ToolSemanticCategory.WEB -> R.string.agent_live_update_web
                ToolSemanticCategory.SUBAGENT -> R.string.agent_live_update_subagent
                ToolSemanticCategory.PLAN -> R.string.agent_live_update_plan
                ToolSemanticCategory.INTERACTION -> R.string.agent_live_update_interaction
                ToolSemanticCategory.IMAGE -> R.string.agent_live_update_image
                ToolSemanticCategory.OTHER -> R.string.agent_live_update_tool
            }
            app.getString(resId, op.count)
        }

    private fun buildSemanticContent(phase: AgentRunPhase, content: String): CharSequence {
        if (content.isBlank() || Build.VERSION.SDK_INT < 37) return content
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
        if (active.size > 1) {
            val attentionCount = active.count { it.phase.needsAttention }
            return if (attentionCount > 0) app.getString(R.string.live_agent_pending, attentionCount)
            else app.getString(R.string.agent_live_update_chip_count, active.size)
        }
        val snap = active[0]
        val compact = snap.phase.liveLabel(app)
        val total = snap.totalSteps?.takeIf { it > 0 }
        if (total != null && !snap.phase.needsAttention) {
            val step = "${snap.completedSteps.coerceIn(0, total)}/$total"
            return if (compact.length + 1 + step.length <= 9) "$compact $step" else step
        }
        val totalOps = snap.operationCounts.sumOf { it.count }
        if (totalOps > 0 && !snap.phase.needsAttention) {
            return "$compact · $totalOps"
        }
        return compact
    }

    private fun actionIconOf(phase: AgentRunPhase?): Int = when (phase) {
        AgentRunPhase.THINKING -> R.drawable.ic_live_update_reasoning
        AgentRunPhase.WAITING_MODEL, AgentRunPhase.GENERATING,
        AgentRunPhase.COMPACTING -> R.drawable.ic_live_update_thinking
        AgentRunPhase.SEARCHING -> R.drawable.ic_live_update_search
        AgentRunPhase.READING -> R.drawable.ic_live_update_reading
        AgentRunPhase.EDITING -> R.drawable.ic_live_update_editing
        AgentRunPhase.RUNNING_COMMAND, AgentRunPhase.TESTING_BUILDING -> R.drawable.ic_live_update_working
        AgentRunPhase.CALLING_MCP -> R.drawable.ic_live_update_mcp
        AgentRunPhase.DELEGATING -> R.drawable.ic_live_update_branch
        AgentRunPhase.WAITING_INPUT -> R.drawable.ic_live_update_question
        AgentRunPhase.QUEUED, AgentRunPhase.WAITING_APPROVAL, AgentRunPhase.RATE_LIMITED,
        AgentRunPhase.RETRYING, AgentRunPhase.RECONNECTING -> R.drawable.ic_live_update_waiting
        AgentRunPhase.COMPLETED -> R.drawable.ic_live_update_done
        AgentRunPhase.FAILED, AgentRunPhase.CANCELED, AgentRunPhase.INTERRUPTED -> R.drawable.ic_live_update_stopped
        else -> R.drawable.ic_live_update_working
    }

    private fun badgeColorOf(palette: IslandAccentPalette, phase: AgentRunPhase?): Int {
        return when (phase) {
            AgentRunPhase.WAITING_APPROVAL,
            AgentRunPhase.WAITING_INPUT,
            AgentRunPhase.RATE_LIMITED,
            AgentRunPhase.RETRYING,
            AgentRunPhase.RECONNECTING -> palette.caution
            AgentRunPhase.COMPLETED -> palette.safe
            AgentRunPhase.FAILED,
            AgentRunPhase.CANCELED,
            AgentRunPhase.INTERRUPTED -> palette.danger
            else -> palette.active
        }
    }

    @RequiresApi(37)
    private fun semanticStyleOf(phase: AgentRunPhase): Int = when (phase) {
        AgentRunPhase.WAITING_APPROVAL,
        AgentRunPhase.WAITING_INPUT,
        AgentRunPhase.RATE_LIMITED,
        AgentRunPhase.RETRYING,
        AgentRunPhase.RECONNECTING -> Notification.SEMANTIC_STYLE_CAUTION
        AgentRunPhase.FAILED -> Notification.SEMANTIC_STYLE_DANGER
        AgentRunPhase.COMPLETED -> Notification.SEMANTIC_STYLE_SAFE
        // Keep ordinary title text neutral; the phase icon carries the behavior color.
        else -> Notification.SEMANTIC_STYLE_UNSPECIFIED
    }

    private fun agentShortLabel(agent: AgentKind): String = when (agent) {
        AgentKind.AGY -> "Antigravity"
        AgentKind.CLAUDE -> "Claude"
        AgentKind.OPENCODE -> "OpenCode"
        AgentKind.CODEX -> "Codex"
        AgentKind.DSH -> "DeepSeek"
    }

    internal fun shouldRequestNativePromotion(
        islandEnabled: Boolean,
        sdkInt: Int,
        xiaomiFocusActive: Boolean
    ): Boolean = islandEnabled && sdkInt >= 36 && !xiaomiFocusActive

    private fun buildLiveActionIntent(
        app: Context,
        action: String,
        conversationId: String,
        requestCode: Int
    ): PendingIntent {
        val intent = Intent(app, AgentLiveUpdateDismissReceiver::class.java).apply {
            putExtra(EXTRA_LIVE_ACTION, action)
            putExtra(EXTRA_CONVERSATION_ID, conversationId)
        }
        return PendingIntent.getBroadcast(
            app,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    @Synchronized
    fun dismiss(intent: Intent) {
        if (generation != null && intent.getStringExtra(EXTRA_GENERATION) == generation) {
            dismissed = true
        }
    }

    fun handleReceiverIntent(intent: Intent) {
        val action = intent.getStringExtra(EXTRA_LIVE_ACTION)
        val conversationId = intent.getStringExtra(EXTRA_CONVERSATION_ID)
        if (!action.isNullOrBlank() && !conversationId.isNullOrBlank()) {
            ChatCompletionMonitor.handleNotificationAction(action, conversationId)
            return
        }
        dismiss(intent)
    }
}

class AgentLiveUpdateDismissReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        AgentLiveUpdateNotification.handleReceiverIntent(intent)
    }
}
