package com.agclio.ui.team

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.agclio.core.resources.R
import com.agclio.data.agent.ChatRunNotification
import com.agclio.data.local.LocalAgentLifecycleSignal
import com.agclio.data.notification.AppNotificationChannels
import com.agclio.domain.util.sha256Hex
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicReference

/** One Android message channel, not a second history or execution-notification pipeline. */
object DotMessageNotifications {
    private const val CHANNEL = "dot_messages"
    private const val NOTIFICATION_ID = 7352
    private val publisher = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private data class VisibleRoom(val owner: Any, val id: String)
    private val visibleRoom = AtomicReference<VisibleRoom?>(null)
    // Accessed only on the serial notification publisher; no synchronous disk reads on the UI.
    private var receipts: DotMessageReceiptLedger? = null
    private val _pendingRoom = MutableStateFlow<String?>(null)
    val pendingRoom = _pendingRoom.asStateFlow()

    fun requestOpen(roomId: String) { _pendingRoom.value = roomId }
    internal fun consumeOpen(roomId: String) = _pendingRoom.compareAndSet(roomId, null)

    internal fun showRoom(owner: Any, roomId: String, context: Context) {
        visibleRoom.set(VisibleRoom(owner, roomId))
        publisher.launch {
            if (!isViewing(roomId)) return@launch
            // Reading a room clears only that room's message notifications, not developer/task channels.
            runCatching {
                val manager = context.applicationContext.getSystemService(NotificationManager::class.java) ?: return@runCatching
                val prefix = dotRoomNotificationPrefix(roomId)
                manager.activeNotifications.filter { it.id == NOTIFICATION_ID && it.tag?.startsWith(prefix) == true }
                    .forEach { manager.cancel(it.tag, it.id) }
            }
        }
    }

    internal fun hideRoom(owner: Any) {
        visibleRoom.updateAndGet { if (it?.owner === owner) null else it }
    }

    private fun isViewing(roomId: String): Boolean =
        isViewingDotRoom(roomId, visibleRoom.get()?.id, LocalAgentLifecycleSignal.window.value.foreground)

    /** Only live public assistant publication sites call this; history replay never does. */
    internal fun publish(
        context: Context,
        room: TeamDotThreadMeta?,
        item: TeamDotThreadItem.DotBubble,
        alreadyPublished: Boolean = false,
    ) {
        room ?: return
        val message = dotMessageNotificationText(item) ?: return
        val viewedAtArrival = isViewing(room.id)
        publisher.launch {
            runCatching {
                val app = context.applicationContext
                val ledger = receipts ?: app.getSharedPreferences("chat_alerts", Context.MODE_PRIVATE).let { prefs ->
                    DotMessageReceiptLedger(
                        load = { prefs.getString("dot_message_receipts", "").orEmpty().lineSequence().filter(String::isNotBlank).toList() },
                        persist = { hashes ->
                            prefs.edit().putString("dot_message_receipts", hashes.joinToString("\n")).commit().also { saved ->
                                if (!saved) android.util.Log.w("DotMessages", "Unable to persist message alert receipt")
                            }
                        },
                    ).also { receipts = it }
                }
                val identity = sha256Hex(dotMessageNotificationTag(room.id, item.id))
                if (ledger.claimForDelivery(identity, alreadyPublished, viewedAtArrival, isViewing(room.id))) {
                    post(app, room, item, message)
                }
            }.onFailure { android.util.Log.w("DotMessages", "Unable to publish message alert", it) }
        }
    }

    @SuppressLint("MissingPermission")
    private fun post(context: Context, room: TeamDotThreadMeta, item: TeamDotThreadItem.DotBubble, message: String) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (!manager.areNotificationsEnabled()) return
        runCatching {
            AppNotificationChannels.ensureChannel(
                context, CHANNEL, context.getString(R.string.team_dot_message_notification_channel),
                NotificationManager.IMPORTANCE_DEFAULT,
            )
            if (manager.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE) return
            val intent = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return
            ChatRunNotification.bindDotRoom(intent, room.id)
            intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            val pending = PendingIntent.getActivity(context, 0, intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val sender = item.senderName?.takeIf { it.isNotBlank() }
            val text = if (sender == null || sender == room.title) message else "$sender: $message"
            val notification = NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_agclio_notification)
                .setContentTitle(room.title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setContentIntent(pending)
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .build()
            // Stable message identity makes repeated native publication replace, rather than duplicate, the notification.
            manager.notify(dotMessageNotificationTag(room.id, item.id), NOTIFICATION_ID, notification)
        }.onFailure { android.util.Log.w("DotMessages", "System notification was not posted", it) }
    }
}

internal fun isViewingDotRoom(messageRoomId: String, visibleRoomId: String?, foreground: Boolean): Boolean =
    foreground && messageRoomId == visibleRoomId

internal fun dotMessageNotificationText(item: TeamDotThreadItem.DotBubble): String? =
    item.text.trim().take(360).trimEnd { it.isHighSurrogate() }.takeIf {
        it.isNotBlank() && item.groupStatus == GroupBubbleStatus.COMPLETED && !item.failed && !item.isAck && !item.isCallSummary
    }

internal fun dotRoomNotificationPrefix(roomId: String) = "dot-message:${roomId.length}:$roomId:"
internal fun dotMessageNotificationTag(roomId: String, messageId: String) = dotRoomNotificationPrefix(roomId) + messageId

internal fun completedDotMessageIds(items: List<TeamDotThreadItem>): Set<String> =
    items.asSequence().filterIsInstance<TeamDotThreadItem.DotBubble>()
        .filter { it.groupStatus == GroupBubbleStatus.COMPLETED && !it.failed && it.text.isNotBlank() }
        .map { it.id }.toSet()
