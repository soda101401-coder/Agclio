package com.agclio.data.automation

import com.agclio.data.notification.AppNotificationChannels
import com.agclio.core.platform.R
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import android.os.Build
import com.agclio.data.automation.background.ExperimentalPhoneSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

internal object AutomationNotice {
    private const val ID = 7371
    private const val CHANNEL = "phone_automation"
    private var lastRendered: Triple<AutomationControl.State, String?, ExperimentalPhoneSession.DisplayNotice?>? = null
    private var legacyCleared = false
    private var channelEnsured = false
    fun title(c: Context, tool: String) = c.getString(when (tool) {
        "android_batch" -> R.string.phone_notice_batch
        "android_tap" -> R.string.phone_notice_tap
        "android_swipe", "android_scroll", "android_drag" -> R.string.phone_notice_scroll
        "android_type_text" -> R.string.phone_notice_type
        "android_screenshot", "android_get_ui_tree" -> R.string.phone_notice_read
        "android_launch_app", "android_open_intent" -> R.string.phone_notice_open
        "android_force_stop_app" -> R.string.phone_notice_force
        "android_install_apk" -> R.string.phone_notice_install
        "android_uninstall_app" -> R.string.phone_notice_uninstall
        "android_adb_shell" -> R.string.phone_notice_command
        "android_global_action", "android_press_key" -> R.string.phone_notice_key
        else -> R.string.phone_notice_check
    })

    @Synchronized
    @android.annotation.SuppressLint("MissingPermission")
    fun render(c: Context, status: AutomationControl.Status) {
        val display = ExperimentalPhoneSession.displayNotice.value
        val accessible = AutomationControl.accessibilityRunning.value
        val effectiveState = if (accessible) status.state else AutomationControl.State.STOPPED
        val activity = status.activity.takeIf { accessible }
        val key = Triple(effectiveState, activity, display)
        if (key == lastRendered) return
        val manager = c.getSystemService(NotificationManager::class.java) ?: return
        val paused = effectiveState == AutomationControl.State.PAUSED
        if (!legacyCleared) {
            legacyCleared = true
            // Clear any old per-action confirmation notification during migration.
            manager.cancel(ID + 1)
        }
        if (display == null && activity == null && !paused) {
            manager.cancel(ID)
            lastRendered = key
            return
        }
        val title = c.getString(R.string.phone_notice_control)
        if (!channelEnsured) {
            AppNotificationChannels.ensureChannel(c, CHANNEL, title, NotificationManager.IMPORTANCE_LOW)
            channelEnsured = true
        }
        val body = if (display != null) c.getString(when (display.phase) {
            ExperimentalPhoneSession.DisplayNoticePhase.RUNNING -> R.string.phone_notice_secondary_running
            ExperimentalPhoneSession.DisplayNoticePhase.RELEASING -> R.string.phone_notice_secondary_releasing
            ExperimentalPhoneSession.DisplayNoticePhase.RELEASE_UNCONFIRMED -> R.string.phone_notice_secondary_unconfirmed
        }) else if (paused) c.getString(R.string.phone_notice_paused) else activity.orEmpty()
        val builder = NotificationCompat.Builder(c, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_view).setContentTitle(title)
            .setContentText(body.lineSequence().first()).setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setVisibility(if (display != null) NotificationCompat.VISIBILITY_PUBLIC else NotificationCompat.VISIBILITY_SECRET)
            .setOngoing(display?.phase != ExperimentalPhoneSession.DisplayNoticePhase.RELEASE_UNCONFIRMED)
            .setOnlyAlertOnce(true).setShowWhen(false)
        fun action(key: String, label: Int) {
            val intent = Intent(c, AutomationActionReceiver::class.java).setAction(key)
                .setData(android.net.Uri.parse("agclio-control://phone/status"))
            builder.addAction(0, c.getString(label), PendingIntent.getBroadcast(c, ID, intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        }
        if (display == null) {
            if (paused) action("resume", R.string.phone_notice_resume)
            else action("pause", R.string.phone_notice_pause)
            action("stop", R.string.phone_notice_stop)
        } else if (display.phase == ExperimentalPhoneSession.DisplayNoticePhase.RUNNING) {
            if (paused) action("resume", R.string.phone_notice_resume)
            val uri = android.net.Uri.Builder().scheme("agclio-control").authority("phone")
                .appendPath("secondary").appendPath(display.displayId.toString())
                .appendPath(display.generation.toString()).appendPath(display.token).appendPath(display.owner).build()
            val intent = Intent(c, AutomationActionReceiver::class.java).setAction("stop_secondary").setData(uri)
            builder.addAction(0, c.getString(R.string.phone_notice_secondary_stop),
                PendingIntent.getBroadcast(c, ID, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        }
        c.packageManager.getLaunchIntentForPackage(c.packageName)?.let {
            builder.setContentIntent(PendingIntent.getActivity(c, ID, it, PendingIntent.FLAG_IMMUTABLE))
        }
        // A denied notification is not a successful publication receipt.
        if (!manager.areNotificationsEnabled()) return
        try {
            val fallback = builder.build()
            val notification = if (display?.phase == ExperimentalPhoneSession.DisplayNoticePhase.RUNNING &&
                Build.VERSION.SDK_INT >= 36) runCatching {
                Notification.Builder.recoverBuilder(c, fallback)
                    .setShortCriticalText(c.getString(R.string.phone_notice_secondary_chip))
                    .setRequestPromotedOngoing(true)
                    .build()
            }.getOrDefault(fallback) else fallback
            manager.notify(ID, notification)
            lastRendered = key
        } catch (_: SecurityException) {
            // The settings screen still exposes pause and stop.
        }
    }
}

class AutomationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        AutomationControl.initialize(context)
        if (intent.action == "stop_secondary") {
            val path = intent.data?.takeIf { it.scheme == "agclio-control" && it.authority == "phone" }?.pathSegments ?: return
            if (path.size != 5 || path[0] != "secondary") return
            val displayId = path[1].toIntOrNull() ?: return
            val generation = path[2].toLongOrNull() ?: return
            val pending = goAsync()
            CoroutineScope(Dispatchers.Main.immediate).launch {
                try { ExperimentalPhoneSession.stopIfCurrent(displayId, generation, path[3], path[4]) }
                finally { pending.finish() }
            }
            return
        }
        if (intent.data?.lastPathSegment != "status") return
        when (intent.action) {
            "pause" -> AutomationControl.configure(context, state = AutomationControl.State.PAUSED)
            "resume" -> if (AutomationControl.status.value.state == AutomationControl.State.PAUSED)
                AutomationControl.configure(context, state = AutomationControl.State.READY)
            "stop" -> AutomationControl.configure(context, state = AutomationControl.State.STOPPED)
        }
    }
}
