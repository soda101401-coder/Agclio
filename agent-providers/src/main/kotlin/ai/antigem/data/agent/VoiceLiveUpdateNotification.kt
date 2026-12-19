package ai.antigem.data.agent

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.LocaleList
import android.os.PowerManager
import android.util.Log
import androidx.core.content.ContextCompat
import ai.antigem.core.resources.R
import ai.antigem.core.voice.VoiceModeEngine
import ai.antigem.core.voice.VoiceSessionPhase
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class VoiceLiveSessionSnapshot(
    val active: Boolean = false,
    val phase: VoiceSessionPhase = VoiceSessionPhase.IDLE,
    val engine: VoiceModeEngine = VoiceModeEngine.AUTO,
    val isMuted: Boolean = false,
    val isReconnecting: Boolean = false,
    val voiceName: String = "",
    val conversationId: String? = null,
    val statusDetail: String? = null,
    val liveIslandEnabled: Boolean = true,
    val startedAtMs: Long = 0L
)

object VoiceLiveSessionBridge {
    private const val TAG = "VoiceLiveSession"
    internal const val CHANNEL_ID = "voice_live_updates"
    internal const val NOTIFICATION_ID = 1342
    internal const val ACTION_TOGGLE_MUTE = "ai.antigem.action.VOICE_LIVE_TOGGLE_MUTE"
    internal const val ACTION_END = "ai.antigem.action.VOICE_LIVE_END"
    internal const val ACTION_REOPEN = "ai.antigem.action.VOICE_LIVE_REOPEN"
    internal const val EXTRA_CONVERSATION_ID = "voice_live_conversation_id"

    private val _reopenOverlayRequests = MutableStateFlow(0L)
    val reopenOverlayRequests: StateFlow<Long> = _reopenOverlayRequests.asStateFlow()

    private val _snapshot = MutableStateFlow(VoiceLiveSessionSnapshot())
    internal val snapshot: StateFlow<VoiceLiveSessionSnapshot> = _snapshot.asStateFlow()

    @Volatile
    private var toggleMuteCallback: (() -> Unit)? = null

    @Volatile
    private var endCallback: (() -> Unit)? = null

    fun requestReopenOverlay() {
        _reopenOverlayRequests.value = _reopenOverlayRequests.value + 1L
    }

    fun bindControls(onToggleMute: () -> Unit, onEnd: () -> Unit) {
        toggleMuteCallback = onToggleMute
        endCallback = onEnd
    }

    fun unbindControls() {
        toggleMuteCallback = null
        endCallback = null
    }

    fun dispatchToggleMute() {
        runCatching { toggleMuteCallback?.invoke() }
            .onFailure { Log.w(TAG, "Failed to dispatch toggle mute action", it) }
    }

    fun dispatchEnd() {
        runCatching { endCallback?.invoke() }
            .onFailure { Log.w(TAG, "Failed to dispatch end call action", it) }
    }

    fun updateSession(
        context: Context,
        active: Boolean,
        phase: VoiceSessionPhase,
        engine: VoiceModeEngine,
        isMuted: Boolean,
        isReconnecting: Boolean,
        voiceName: String,
        conversationId: String?,
        statusDetail: String?,
        liveIslandEnabled: Boolean = true
    ) {
        val appContext = context.applicationContext
        if (!active) {
            _snapshot.value = VoiceLiveSessionSnapshot(active = false)
            runCatching {
                appContext.stopService(Intent(appContext, VoiceLiveSessionService::class.java))
            }.onFailure { Log.w(TAG, "Could not stop VoiceLiveSessionService", it) }
            runCatching {
                appContext.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
            }.onFailure { Log.w(TAG, "Could not cancel voice live notification", it) }
            return
        }

        val current = _snapshot.value
        val startedAt = if (current.active && current.startedAtMs > 0L) {
            current.startedAtMs
        } else {
            System.currentTimeMillis()
        }
        val next = VoiceLiveSessionSnapshot(
            active = true,
            phase = phase,
            engine = engine,
            isMuted = isMuted,
            isReconnecting = isReconnecting,
            voiceName = voiceName.trim(),
            conversationId = conversationId?.takeIf { it.isNotBlank() },
            statusDetail = statusDetail?.trim()?.takeIf { it.isNotEmpty() },
            liveIslandEnabled = liveIslandEnabled,
            startedAtMs = startedAt
        )
        _snapshot.value = next

        if (!hasRecordAudioPermission(appContext)) {
            Log.w(TAG, "Skipping VoiceLiveSessionService start: RECORD_AUDIO permission missing")
            return
        }

        val intent = Intent(appContext, VoiceLiveSessionService::class.java).apply {
            next.conversationId?.let { putExtra(EXTRA_CONVERSATION_ID, it) }
        }
        runCatching {
            ContextCompat.startForegroundService(appContext, intent)
        }.onFailure {
            Log.w(TAG, "Could not start VoiceLiveSessionService", it)
        }
    }

    internal fun hasRecordAudioPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
}

class VoiceLiveSessionService : Service() {
    companion object {
        private const val TAG = "VoiceLiveService"
        private const val WAKE_LOCK_TAG = "Agclio:VoiceLiveSession"
        private const val WAKE_LOCK_TIMEOUT_MS = 2L * 60L * 60L * 1000L
        private const val REQUEST_CODE_REOPEN = 13420
        private const val REQUEST_CODE_MUTE = 13421
        private const val REQUEST_CODE_END = 13422
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var channelLocales: LocaleList? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val snap = VoiceLiveSessionBridge.snapshot.value
        if (!snap.active) {
            stopForegroundAndClear()
            stopSelf()
            return START_NOT_STICKY
        }

        if (!VoiceLiveSessionBridge.hasRecordAudioPermission(this)) {
            Log.w(TAG, "Stopping service: RECORD_AUDIO permission not granted")
            stopForegroundAndClear()
            stopSelf()
            return START_NOT_STICKY
        }

        acquireWakeLock()
        val locales = resources.configuration.locales
        if (channelLocales != locales) {
            ensureChannel()
        }

        val notification = buildNotification(snap)
        val started = runCatching {
            startForeground(
                VoiceLiveSessionBridge.NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
            true
        }.onFailure {
            Log.w(TAG, "Failed to enter microphone foreground service", it)
        }.getOrDefault(false)

        if (!started) {
            releaseWakeLock()
            stopSelf()
            return START_NOT_STICKY
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        releaseWakeLock()
        runCatching {
            getSystemService(NotificationManager::class.java)
                ?.cancel(VoiceLiveSessionBridge.NOTIFICATION_ID)
        }
        super.onDestroy()
    }

    private fun stopForegroundAndClear() {
        releaseWakeLock()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        runCatching {
            getSystemService(NotificationManager::class.java)
                ?.cancel(VoiceLiveSessionBridge.NOTIFICATION_ID)
        }
    }

    private fun ensureChannel() {
        runCatching {
            val manager = getSystemService(NotificationManager::class.java) ?: return
            manager.createNotificationChannel(
                NotificationChannel(
                    VoiceLiveSessionBridge.CHANNEL_ID,
                    getString(R.string.voice_live_island_channel),
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = getString(R.string.voice_live_island_channel_description)
                    setShowBadge(false)
                }
            )
            channelLocales = resources.configuration.locales
        }.onFailure {
            Log.w(TAG, "Could not create voice live notification channel", it)
        }
    }

    private fun acquireWakeLock() {
        val current = wakeLock
        if (current != null && current.isHeld) return
        runCatching {
            val pm = getSystemService(PowerManager::class.java) ?: return
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_TIMEOUT_MS)
            }
        }.onFailure {
            Log.w(TAG, "Could not acquire voice session wake lock", it)
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            wakeLock?.let { lock ->
                if (lock.isHeld) lock.release()
            }
        }.onFailure {
            Log.w(TAG, "Could not release voice session wake lock", it)
        }
        wakeLock = null
    }

    private fun buildNotification(snap: VoiceLiveSessionSnapshot): Notification {
        val prefix = getString(R.string.voice_live_island_title_prefix)
        val phaseLabel = resolvePhaseLabel(snap)
        val title = getString(R.string.voice_live_island_title_format, prefix, phaseLabel)
        val chipText = resolveChipText(snap)
        val engineLabel = resolveEngineLabel(snap.engine)
        val contentText = buildList {
            if (snap.voiceName.isNotBlank()) add(snap.voiceName)
            add(snap.statusDetail ?: engineLabel)
        }.joinToString(" · ")

        val reopenIntent = Intent(this, VoiceLiveActionReceiver::class.java).apply {
            action = VoiceLiveSessionBridge.ACTION_REOPEN
            snap.conversationId?.let { putExtra(VoiceLiveSessionBridge.EXTRA_CONVERSATION_ID, it) }
        }
        val reopenPi = PendingIntent.getBroadcast(
            this,
            REQUEST_CODE_REOPEN,
            reopenIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val muteIntent = Intent(this, VoiceLiveActionReceiver::class.java).apply {
            action = VoiceLiveSessionBridge.ACTION_TOGGLE_MUTE
        }
        val mutePi = PendingIntent.getBroadcast(
            this,
            REQUEST_CODE_MUTE,
            muteIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val endIntent = Intent(this, VoiceLiveActionReceiver::class.java).apply {
            action = VoiceLiveSessionBridge.ACTION_END
        }
        val endPi = PendingIntent.getBroadcast(
            this,
            REQUEST_CODE_END,
            endIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val muteLabel = getString(
            if (snap.isMuted) R.string.voice_live_island_action_unmute
            else R.string.voice_live_island_action_mute
        )
        val endLabel = getString(R.string.voice_live_island_action_end)
        val startedAt = snap.startedAtMs.takeIf { it > 0L } ?: System.currentTimeMillis()

        val builder = Notification.Builder(this, VoiceLiveSessionBridge.CHANNEL_ID)
            .setSmallIcon(resolveSmallIcon(snap))
            .setContentTitle(title)
            .setContentText(contentText)
            .setContentIntent(reopenPi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setUsesChronometer(true)
            .setShowWhen(true)
            .setWhen(startedAt)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setCategory(Notification.CATEGORY_CALL)
            .addAction(Notification.Action.Builder(null, muteLabel, mutePi).build())
            .addAction(Notification.Action.Builder(null, endLabel, endPi).build())

        if (snap.liveIslandEnabled && Build.VERSION.SDK_INT >= 36) {
            runCatching {
                builder.setShortCriticalText(chipText)
                builder.setRequestPromotedOngoing(true)
            }.onFailure {
                Log.w(TAG, "Promoted live update API unavailable", it)
            }
        }

        return builder.build()
    }

    private fun resolveSmallIcon(snap: VoiceLiveSessionSnapshot): Int = when {
        snap.isReconnecting -> R.drawable.ic_live_update_waiting
        snap.phase == VoiceSessionPhase.CONNECTING -> R.drawable.ic_live_update_waiting
        snap.phase == VoiceSessionPhase.THINKING -> R.drawable.ic_live_update_thinking
        snap.phase == VoiceSessionPhase.ERROR -> R.drawable.ic_live_update_stopped
        else -> R.drawable.ic_agclio_notification
    }

    private fun resolvePhaseLabel(snap: VoiceLiveSessionSnapshot): String = getString(
        when {
            snap.isReconnecting -> R.string.voice_live_island_phase_reconnecting
            snap.isMuted -> R.string.voice_live_island_phase_muted
            snap.phase == VoiceSessionPhase.CONNECTING -> R.string.voice_live_island_phase_connecting
            snap.phase == VoiceSessionPhase.THINKING -> R.string.voice_live_island_phase_thinking
            snap.phase == VoiceSessionPhase.SPEAKING -> R.string.voice_live_island_phase_speaking
            snap.phase == VoiceSessionPhase.INTERRUPTED -> R.string.voice_live_island_phase_interrupted
            snap.phase == VoiceSessionPhase.ERROR -> R.string.voice_live_island_phase_error
            else -> R.string.voice_live_island_phase_listening
        }
    )

    private fun resolveChipText(snap: VoiceLiveSessionSnapshot): String = when {
        snap.isReconnecting -> getString(R.string.voice_live_island_phase_reconnecting)
        snap.isMuted -> getString(R.string.voice_live_island_phase_muted)
        snap.phase == VoiceSessionPhase.SPEAKING -> getString(R.string.voice_live_island_chip_speaking)
        else -> resolvePhaseLabel(snap)
    }

    private fun resolveEngineLabel(engine: VoiceModeEngine): String = getString(
        when (engine) {
            VoiceModeEngine.AUTO -> R.string.voice_live_island_engine_auto
            VoiceModeEngine.AGENT_CASCADED -> R.string.voice_live_island_engine_cascaded
            VoiceModeEngine.AGY_NATIVE -> R.string.voice_live_island_engine_agy_native
            VoiceModeEngine.CODEX_NATIVE -> R.string.voice_live_island_engine_codex_native
            VoiceModeEngine.OPENAI_REALTIME -> R.string.voice_live_island_engine_openai_realtime
            VoiceModeEngine.GEMINI_LIVE -> R.string.voice_live_island_engine_gemini_live
        }
    )
}

class VoiceLiveActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            VoiceLiveSessionBridge.ACTION_TOGGLE_MUTE -> {
                VoiceLiveSessionBridge.dispatchToggleMute()
            }
            VoiceLiveSessionBridge.ACTION_END -> {
                VoiceLiveSessionBridge.dispatchEnd()
            }
            VoiceLiveSessionBridge.ACTION_REOPEN -> {
                VoiceLiveSessionBridge.requestReopenOverlay()
                val conversationId = intent.getStringExtra(VoiceLiveSessionBridge.EXTRA_CONVERSATION_ID)
                val launch = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return
                val activityIntent = Intent(launch).apply {
                    if (!conversationId.isNullOrBlank()) {
                        putExtra(ChatRunNotification.EXTRA_CONVERSATION, conversationId)
                    }
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP
                    )
                }
                runCatching { context.startActivity(activityIntent) }
            }
        }
    }
}
