package com.agclio.data.notification

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build

/**
 * Centralized notification channel registration for Android O+ services and workers.
 * Preserves per-feature channel IDs and importance levels while eliminating repeated
 * SDK checks and NotificationManager boilerplate.
 */
object AppNotificationChannels {
    fun ensureChannel(
        context: Context,
        id: String,
        name: String,
        importance: Int,
        description: String? = null,
        showBadge: Boolean? = null,
        configure: NotificationChannel.() -> Unit = {},
    ): NotificationManager? {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(id, name, importance).apply {
                if (description != null) this.description = description
                if (showBadge != null) setShowBadge(showBadge)
                configure()
            }
            manager.createNotificationChannel(channel)
        }
        return manager
    }
}
