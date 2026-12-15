package ai.antigem.data.automation

import ai.antigem.core.platform.R
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat

internal object AutomationNotice {
    private const val ID = 7371
    private const val CHANNEL = "phone_automation"
    fun title(c: Context, tool: String) = c.getString(when (tool) {
        "android_batch" -> R.string.phone_notice_batch
        "android_tap" -> R.string.phone_notice_tap
        "android_swipe", "android_scroll" -> R.string.phone_notice_scroll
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

    @android.annotation.SuppressLint("MissingPermission")
    fun render(c: Context, status: AutomationControl.Status) {
        val manager = c.getSystemService(NotificationManager::class.java) ?: return
        val pending = status.request
        val paused = status.state == AutomationControl.State.PAUSED
        val noticeId = if (pending == null) ID else ID + 1
        manager.cancel(if (pending == null) ID + 1 else ID)
        if (status.activity == null && !paused) {
            manager.cancel(ID)
            return
        }
        val channel = if (pending == null) CHANNEL else CHANNEL + "_review"
        val title = c.getString(if (pending != null) R.string.phone_notice_review else R.string.phone_notice_control)
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(NotificationChannel(channel, title,
                if (pending == null) NotificationManager.IMPORTANCE_LOW else NotificationManager.IMPORTANCE_HIGH))
        }
        val details = if (paused) c.getString(R.string.phone_notice_paused)
            else listOfNotNull(status.activity, pending?.description).joinToString("\n")
        val fullReview = pending != null && (pending.reviewInApp || details.length > 220 || details.lines().size > 4)
        val body = if (fullReview) c.getString(R.string.phone_notice_details) else details
        val builder = NotificationCompat.Builder(c, channel)
            .setSmallIcon(android.R.drawable.ic_menu_view).setContentTitle(title)
            .setContentText(body.lineSequence().first()).setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setVisibility(NotificationCompat.VISIBILITY_SECRET).setOngoing(true)
            .setOnlyAlertOnce(pending == null).setShowWhen(false)
        fun action(key: String, label: Int) {
            val intent = Intent(c, AutomationActionReceiver::class.java).setAction(key)
                .setData(android.net.Uri.parse("agclio-control://phone/${pending?.id ?: "status"}"))
            builder.addAction(0, c.getString(label), PendingIntent.getBroadcast(c, ID, intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        }
        if (pending != null) {
            // Long details require the full settings view, never approve a truncated command.
            if (!fullReview) action("approve", R.string.phone_notice_once)
            action("reject", R.string.phone_notice_reject)
        } else if (paused) action("resume", R.string.phone_notice_resume)
        else action("pause", R.string.phone_notice_pause)
        action("stop", R.string.phone_notice_stop)
        c.packageManager.getLaunchIntentForPackage(c.packageName)?.let {
            builder.setContentIntent(PendingIntent.getActivity(c, ID, it, PendingIntent.FLAG_IMMUTABLE))
        }
        try {
            manager.notify(noticeId, builder.build())
        } catch (_: SecurityException) {
            // The settings screen can still approve a pending request.
        }
    }
}

class AutomationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        AutomationControl.initialize(context)
        val id = intent.data?.lastPathSegment ?: return
        when (intent.action) {
            "approve", "reject" -> AutomationControl.respond(context, id, intent.action == "approve")
            "pause" -> AutomationControl.configure(context, state = AutomationControl.State.PAUSED)
            "resume" -> if (AutomationControl.status.value.state == AutomationControl.State.PAUSED)
                AutomationControl.configure(context, state = AutomationControl.State.READY)
            "stop" -> AutomationControl.configure(context, state = AutomationControl.State.STOPPED)
        }
    }
}
