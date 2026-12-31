package com.agclio.data.agent

import android.annotation.SuppressLint
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.SystemClock
import android.view.View
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import com.agclio.core.resources.R
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.Conversation
import java.util.Locale

enum class RunNotificationPhase(val label: Int, val icon: Int) {
    WORKING(R.string.run_notification_working, R.drawable.ic_run_notification_terminal),
    THINKING(R.string.run_notification_thinking, R.drawable.ic_run_notification_thinking),
    COMMAND(R.string.run_notification_command, R.drawable.ic_run_notification_terminal),
    APPROVAL(R.string.run_notification_approval, R.drawable.ic_run_notification_approval),
    DONE(R.string.run_notification_done, R.drawable.ic_run_notification_done),
    FAILED(R.string.run_notification_failed, R.drawable.ic_run_notification_failed);

    val running: Boolean get() = this != DONE && this != FAILED
    val accent: Int
        get() = when (this) {
            APPROVAL -> 0xFFF0C477.toInt()
            DONE -> 0xFF83C8A3.toInt()
            FAILED -> 0xFFE9939C.toInt()
            else -> Color.LTGRAY
        }
}

data class RunNotificationDetails(
    val conversationId: String,
    val model: String?,
    val phase: RunNotificationPhase,
    val toolCalls: Int?,
    val failed: Boolean
)

class ChatRunNotification(private val app: Application) {
    private val manager = app.getSystemService(NotificationManager::class.java)
    private val runs = mutableMapOf<String, Run>()

    private data class Run(
        val startedAt: Long,
        var latest: RunNotificationDetails? = null,
        var posted: NotificationContent? = null
    )

    private data class NotificationContent(
        val agent: String,
        val model: String?,
        val phase: RunNotificationPhase,
        val tools: Int?,
        val task: String?,
        val locales: android.os.LocaleList
    )

    fun update(conversation: Conversation, details: RunNotificationDetails?) {
        val run = runs.getOrPut(conversation.id) { Run(SystemClock.elapsedRealtime()) }
        if (details != null) run.latest = details
        val content = content(conversation, run.latest, details?.phase ?: RunNotificationPhase.WORKING)
        if (run.posted != content && post(conversation.id, run, content)) run.posted = content
    }

    fun finish(conversation: Conversation, details: RunNotificationDetails?) {
        val run = runs.remove(conversation.id) ?: return
        if (run.posted == null) return
        val latest = details ?: run.latest
        val failed = latest?.failed == true || conversation.runStatus.contains("FAIL", ignoreCase = true) ||
            conversation.runStatus.contains("ERROR", ignoreCase = true)
        val phase = if (failed) RunNotificationPhase.FAILED else RunNotificationPhase.DONE
        post(conversation.id, run, content(conversation, latest, phase))
    }

    fun remove(id: String) {
        if (runs.remove(id)?.posted != null) manager.cancel(id, NOTIFICATION_ID)
    }

    private fun content(conversation: Conversation, detail: RunNotificationDetails?, phase: RunNotificationPhase): NotificationContent {
        val agent = when {
            !conversation.acpProviderName.isNullOrBlank() -> conversation.acpProviderName!!
            else -> when (conversation.agent) {
                AgentKind.AGY -> "Antigravity"
                AgentKind.CLAUDE -> "Claude Code"
                AgentKind.OPENCODE -> "OpenCode"
                AgentKind.CODEX -> "Codex"
                AgentKind.DSH -> "DeepSeek DSH"
            }
        }
        return NotificationContent(
            agent = agent,
            model = detail?.model ?: conversation.modelId.takeIf(String::isNotBlank),
            phase = phase,
            tools = detail?.toolCalls,
            task = conversation.title.takeIf { it.isNotBlank() && it != "New Chat" }?.take(160),
            locales = app.resources.configuration.locales
        )
    }

    @SuppressLint("MissingPermission")
    private fun post(id: String, run: Run, content: NotificationContent): Boolean {
        if (!manager.areNotificationsEnabled()) return false
        val channelName = app.getString(R.string.run_notification_channel)
        if (manager.getNotificationChannel(CHANNEL)?.name?.toString() != channelName) {
            manager.createNotificationChannel(NotificationChannel(
                CHANNEL, channelName, NotificationManager.IMPORTANCE_LOW
            ))
        }
        if (manager.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE) return false
        val intent = (app.packageManager.getLaunchIntentForPackage(app.packageName) ?: Intent()).apply {
            bindConversation(this, id)
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val pending = PendingIntent.getActivity(app, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val label = app.getString(content.phase.label)
        val notification = NotificationCompat.Builder(app, CHANNEL)
            .setContentTitle(content.agent)
            .setContentText(label)
            .setSmallIcon(content.phase.icon)
            .setContentIntent(pending)
            .setOnlyAlertOnce(true)
            .setOngoing(content.phase.running)
            .setAutoCancel(!content.phase.running)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setShowWhen(false)
            .setStyle(NotificationCompat.DecoratedCustomViewStyle())
            .setCustomContentView(layout(run, content, label, expanded = false))
            .setCustomBigContentView(layout(run, content, label, expanded = true))
            .apply { if (!content.phase.running) setTimeoutAfter(if (content.phase == RunNotificationPhase.FAILED) 30_000L else 12_000L) }
            .build()
        return runCatching { manager.notify(id, NOTIFICATION_ID, notification) }.isSuccess
    }

    private fun layout(run: Run, content: NotificationContent, label: String, expanded: Boolean): RemoteViews {
        val phase = content.phase
        return RemoteViews(app.packageName, if (expanded) R.layout.run_notification_expanded else R.layout.run_notification_compact).apply {
            val ink = when (phase) {
                RunNotificationPhase.APPROVAL -> 0xFF815C12.toInt()
                RunNotificationPhase.DONE -> 0xFF28674B.toInt()
                RunNotificationPhase.FAILED -> 0xFFA6404D.toInt()
                else -> 0xFF202020.toInt()
            }
            setImageViewIcon(R.id.run_phase_icon, Icon.createWithResource(app, phase.icon).setTint(ink))
            setTextViewText(R.id.run_agent, content.agent)
            setTextViewText(R.id.run_phase, label)
            setTextColor(R.id.run_phase, if (expanded && phase.running && phase != RunNotificationPhase.APPROVAL) Color.WHITE else phase.accent)
            setViewVisibility(R.id.run_clock, if (phase.running) View.VISIBLE else View.GONE)
            setViewVisibility(R.id.run_elapsed, if (phase.running) View.GONE else View.VISIBLE)
            if (phase.running) {
                setChronometer(R.id.run_clock, run.startedAt, null, true)
            } else {
                val seconds = (SystemClock.elapsedRealtime() - run.startedAt).coerceAtLeast(0L) / 1000
                setTextViewText(R.id.run_elapsed, String.format(Locale.getDefault(), "%02d:%02d", seconds / 60, seconds % 60))
            }
            if (expanded) {
                setViewVisibility(R.id.run_model, if (content.model == null) View.GONE else View.VISIBLE)
                setTextViewText(R.id.run_model, content.model)
                setViewVisibility(R.id.run_tool_metric, if (content.tools == null) View.GONE else View.VISIBLE)
                if (content.tools != null) setTextViewText(R.id.run_tools, app.getString(R.string.run_notification_tool_count, content.tools))
                setViewVisibility(R.id.run_task, if (content.task == null) View.GONE else View.VISIBLE)
                setTextViewText(R.id.run_task, content.task)
            }
        }
    }

    companion object {
        const val OPEN_ACTION = "com.agclio.action.OPEN_CHAT_RUN"
        const val EXTRA_CONVERSATION = "run_conversation_id"
        const val OPEN_DOT_ROOM_ACTION = "com.agclio.action.OPEN_DOT_ROOM"
        const val EXTRA_DOT_ROOM = "dot_room_id"
        private const val CHANNEL = "agent_run_updates"
        private const val NOTIFICATION_ID = 7351

        /** Distinct URI identity keeps independently posted room taps from replacing each other. */
        fun bindDotRoom(intent: Intent, roomId: String) {
            intent.action = OPEN_DOT_ROOM_ACTION
            intent.data = Uri.Builder().scheme("agclio").authority("dot-room").appendPath(roomId).build()
            intent.putExtra(EXTRA_DOT_ROOM, roomId)
        }

        fun dotRoomTarget(intent: Intent): String? {
            if (intent.action != OPEN_DOT_ROOM_ACTION) return null
            val data = intent.data ?: return null
            if (data.scheme != "agclio" || data.authority != "dot-room") return null
            return data.pathSegments.singleOrNull()?.takeIf {
                it.isNotBlank() && it == intent.getStringExtra(EXTRA_DOT_ROOM)
            }
        }

        internal fun bindConversation(intent: Intent, id: String) {
            intent.action = OPEN_ACTION
            intent.data = Uri.Builder().scheme("agclio").authority("live-run").appendPath(id).build()
            intent.putExtra(EXTRA_CONVERSATION, id)
        }
    }
}
