package com.agclio.data.updater

import com.agclio.data.notification.AppNotificationChannels
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.agclio.core.resources.R
import java.util.concurrent.TimeUnit

private const val WORK_NAME = "app_update_check"
private const val CHANNEL_ID = "app_updates"
private const val NOTIFICATION_ID = 7301
private const val PREFS = "app_update_prefs"
private const val KEY_INTERVAL_HOURS = "interval_hours"
private const val KEY_LAST_NOTIFIED = "last_notified_version_code"

/**
 * Checks version.json on the configured background schedule and posts a notification
 * when a newer release is published. Each version is notified only once.
 */
class UpdateCheckWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        // Failures (offline, rate limit) are ignored; the next scheduled run tries again.
        val info = AppUpdateManager(applicationContext).checkForUpdates().getOrNull() ?: return Result.success()

        val prefs = applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getInt(KEY_LAST_NOTIFIED, 0) >= info.versionCode) return Result.success()

        if (showNotification(info)) {
            prefs.edit().putInt(KEY_LAST_NOTIFIED, info.versionCode).apply()
        }
        return Result.success()
    }

    private fun showNotification(info: AppUpdateInfo): Boolean {
        val context = applicationContext
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return false

        AppNotificationChannels.ensureChannel(
            context = context,
            id = CHANNEL_ID,
            name = context.getString(R.string.notification_app_updates_channel),
            importance = NotificationManager.IMPORTANCE_DEFAULT,
            description = context.getString(R.string.notification_app_updates_channel_description),
        )

        // Route the explicit notification action into the existing in-app update
        // UI. MainActivity is singleTask, including when it is already running.
        val launchIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?.setAction(UpdateLaunchRequests.OPEN_ACTION)
            ?.putExtra(UpdateLaunchRequests.EXTRA_REQUEST_TOKEN, java.util.UUID.randomUUID().toString())
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            ?: return false
        val pendingIntent = PendingIntent.getActivity(context, NOTIFICATION_ID, launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(context.applicationInfo.icon)
            .setContentTitle(context.getString(R.string.notification_app_update_available, info.versionName))
            .setContentText(info.changelog.firstOrNull() ?: context.getString(R.string.notification_app_update_tap))
            .setStyle(NotificationCompat.BigTextStyle().bigText(info.changelog.joinToString("\n") { "• $it" }))
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()

        return try {
            manager.notify(NOTIFICATION_ID, notification)
            true
        } catch (_: SecurityException) {
            false
        }
    }

    companion object {
        fun intervalHours(context: Context): Int {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val hours = try {
                prefs.getInt(KEY_INTERVAL_HOURS, 12)
            } catch (_: ClassCastException) {
                12
            }
            return hours.takeIf { it == 0 || it in 6..72 } ?: 12
        }

        fun setIntervalHours(context: Context, hours: Int) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putInt(KEY_INTERVAL_HOURS, hours).apply()
            schedule(context)
        }

        fun schedule(context: Context) {
            val hours = intervalHours(context)
            val manager = WorkManager.getInstance(context)
            if (hours == 0) {
                manager.cancelUniqueWork(WORK_NAME)
                return
            }
            val request = PeriodicWorkRequestBuilder<UpdateCheckWorker>(hours.toLong(), TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            manager.enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
        }
    }
}
