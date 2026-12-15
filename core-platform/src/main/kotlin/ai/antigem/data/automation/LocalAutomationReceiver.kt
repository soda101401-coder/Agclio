package ai.antigem.data.automation

import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class LocalAutomationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            LocalAutomationScheduler.ACTION_ALARM_TRIGGER -> {
                val pending = goAsync()
                // Hold the broadcast only until WorkManager has persisted the wake, never for CLI work.
                LocalAutomationScheduler.wake(context) { pending.finish() }
            }
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED -> {
                val pending = goAsync()
                val clockChanged = intent.action in setOf(
                    Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED
                )
                LocalAutomationScheduler.initialize(context, clockChanged) { pending.finish() }
            }
        }
    }
}
