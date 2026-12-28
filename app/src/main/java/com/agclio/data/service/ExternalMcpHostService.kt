package com.agclio.data.service

import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.agclio.data.notification.AppNotificationChannels
import com.agclio.data.remote.ExternalMcpActionReceiver
import com.agclio.data.remote.ExternalMcpApproval
import com.agclio.data.remote.ExternalMcpGateway

/**
 * Dedicated foreground service keeping the external LAN MCP HTTP server alive when LAN access is enabled,
 * showing the active endpoint URL and a direct Stop action in the system notification shade.
 */
class ExternalMcpHostService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val state = ExternalMcpGateway.state.value
        if (state.url == null && !state.starting) {
            stopSelf()
            return START_NOT_STICKY
        }
        val isZh = resources.configuration.locales.get(0)?.language?.startsWith("zh") == true
        val channelName = if (isZh) "局域网 MCP 服务" else "LAN MCP Host"
        AppNotificationChannels.ensureChannel(this, CHANNEL_ID, channelName, NotificationManager.IMPORTANCE_LOW)

        val endpoint = state.lanUrls.firstOrNull() ?: state.url.orEmpty()
        val title = if (isZh) "局域网 MCP 运行中" else "LAN MCP Running"
        val stopLabel = if (isZh) "停止服务" else "Stop"

        val stopIntent = Intent(this, ExternalMcpActionReceiver::class.java)
            .setAction(ExternalMcpApproval.ACTION_STOP_GATEWAY)
        val stopPending = PendingIntent.getBroadcast(
            this,
            NOTIFICATION_ID,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle(title)
            .setContentText(endpoint.ifEmpty { "0.0.0.0:${state.port ?: ExternalMcpGateway.DEFAULT_PORT}" })
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .addAction(0, stopLabel, stopPending)

        packageManager.getLaunchIntentForPackage(packageName)?.let { launch ->
            builder.setContentIntent(
                PendingIntent.getActivity(this, NOTIFICATION_ID + 1, launch, PendingIntent.FLAG_IMMUTABLE)
            )
        }

        val notification = builder.build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        return START_STICKY
    }

    companion object {
        private const val CHANNEL_ID = "external_mcp_host"
        private const val NOTIFICATION_ID = 7419

        fun sync(context: Context, active: Boolean) {
            val app = context.applicationContext
            val intent = Intent(app, ExternalMcpHostService::class.java)
            runCatching {
                if (active) ContextCompat.startForegroundService(app, intent)
                else app.stopService(intent)
            }
        }
    }
}
