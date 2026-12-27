package ai.antigem.data.automation.skydive

import ai.antigem.data.automation.AutomationAccessibilityService
import ai.antigem.data.automation.AutomationEditor
import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Rect
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import android.widget.Toast

/**
 * Foreground service driving a live GPT Skydive screen-control session on top of
 * Agclio's unified [AutomationAccessibilityService] control kernel.
 */
class SkydiveLiveService : Service() {

    private val main = Handler(Looper.getMainLooper())
    private val handshakeTimeout = Runnable { stopSession("连接超时，请检查网络或账号权限") }
    private val maxCallTimeout = Runnable { stopSession("本次实时控屏已达单次时长上限") }

    private var svc: AutomationAccessibilityService? = null
    private var peer: SkydivePeer? = null
    private var screenBounds: Rect = Rect(0, 0, 1080, 2400)
    private var currentTarget: AutomationAccessibilityService.WindowTarget? = null
    private var serial = 0L
    private var startedAtMs = 0L
    private var frameCount = 0

    @Volatile
    private var generation: Long = -1L

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            stopSession("屏幕已锁定，实时控屏已停止")
        }
    }

    private val accessibilityObserver = object : AutomationAccessibilityService.SessionObserver {
        override fun onHumanTouchInterrupt() {
            main.post { interruptActiveInput() }
        }

        override fun onWindowOrInputChanged() {
            main.post { observeWindowState() }
        }

        override fun onServiceDisconnected() {
            main.post { stopSession("无障碍服务已断开") }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSession(null)
            return START_NOT_STICKY
        }
        if (activeInstance != null) return START_NOT_STICKY

        val projection = intent?.getParcelableExtra(EXTRA_PROJECTION, Intent::class.java)
        val taskPrompt = intent?.getStringExtra(EXTRA_TASK).orEmpty()
        val access = AutomationAccessibilityService.instance
        if (projection == null || access == null) {
            SkydiveController.updateState(
                SkydiveSessionState(
                    phase = SkydivePhase.ERROR,
                    statusMessage = "请先开启 Agclio 无障碍服务并授予录屏权限。",
                ),
            )
            stopSelf()
            return START_NOT_STICKY
        }

        svc = access
        activeInstance = this
        startedAtMs = SystemClock.elapsedRealtime()
        val voiceMode = taskPrompt.isBlank()

        val nm = getSystemService(NotificationManager::class.java)
        nm?.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "实时控屏 (Skydive)", NotificationManager.IMPORTANCE_LOW),
        )
        val stopPending = PendingIntent.getService(
            this,
            NOTIFICATION_ID,
            Intent(this, javaClass).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("Agclio 实时控屏运行中")
            .setContentText("点击停止屏幕共享与操控")
            .setContentIntent(stopPending)
            .setOngoing(true)
            .build()

        val fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
            (if (voiceMode) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0)
        startForeground(NOTIFICATION_ID, notification, fgsType)

        registerReceiver(screenOffReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF), RECEIVER_NOT_EXPORTED)
        access.addObserver(accessibilityObserver)

        screenBounds = access.getSystemService(WindowManager::class.java)?.maximumWindowMetrics?.bounds
            ?: Rect(0, 0, 1080, 2400)
        SkydiveController.updateState(
            SkydiveSessionState(
                phase = SkydivePhase.CONNECTING,
                voiceMode = voiceMode,
                statusMessage = "正在连接 GPT Skydive…",
            ),
        )

        // Move to Home so the model starts from a clean screen rather than Agclio settings
        access.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)

        val captureSize = SkydiveVideoEncoderFactory.captureSize(screenBounds.width(), screenBounds.height())
        peer = SkydivePeer(
            context = this,
            taskPrompt = taskPrompt,
            projectionData = projection,
            initialCaptureSize = captureSize,
            currentGeneration = { generation },
            onEncodedFrame = { gen, _, w, h -> acceptEncodedFrame(gen, w, h) },
            onConnected = { voice ->
                main.removeCallbacks(handshakeTimeout)
                observeWindowState()
                SkydiveController.updateState(
                    SkydiveSessionState(
                        phase = SkydivePhase.ACTIVE,
                        voiceMode = voice,
                        muted = false,
                        statusMessage = if (voice) "语音实时控屏已连接" else "任务执行中…",
                    ),
                )
                access.overlay.announce(if (voice) "Skydive 已连接，可直接说话操控" else "Skydive 正在执行任务")
            },
            onAction = { action, targetGen, done ->
                main.post { dispatchAction(action, targetGen, done) }
            },
            onEnded = { reason, _ ->
                stopSession(reason)
            },
            onCaptureResized = { observeWindowState() },
        ).also { it.start() }

        main.postDelayed(handshakeTimeout, HANDSHAKE_TIMEOUT_MS)
        main.postDelayed(maxCallTimeout, MAX_SESSION_MS)
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        observeWindowState()
    }

    internal fun setMuted(muted: Boolean) {
        peer?.setRecording(!muted)
        SkydiveController.updateState(
            SkydiveController.state.value.copy(muted = muted),
        )
    }

    private fun observeWindowState() {
        val access = svc ?: return
        val bounds = access.getSystemService(WindowManager::class.java)?.maximumWindowMetrics?.bounds ?: return
        val resized = bounds != screenBounds
        val next = runCatching { access.resolveSafeTarget(allowSelfPackage = false) }.getOrNull()
        if (!resized && next == currentTarget) return
        if (resized) {
            screenBounds = Rect(bounds)
            peer?.resize(SkydiveVideoEncoderFactory.captureSize(bounds.width(), bounds.height()))
        }
        currentTarget = next
        interruptActiveInput()
    }

    private fun interruptActiveInput() {
        generation = if (currentTarget == null) -1L else ++serial
        svc?.gestureEngine?.cancel()
        peer?.interrupt()
    }

    private fun acceptEncodedFrame(epoch: Long, width: Int, height: Int): Boolean {
        if (activeInstance !== this || epoch != generation || epoch < 0L) return false
        if ((width > height) != (screenBounds.width() > screenBounds.height())) return false
        frameCount++
        return true
    }

    private fun dispatchAction(
        action: SkydiveCommandTranslator.Action,
        targetGeneration: Long,
        done: (ok: Boolean, interrupted: Boolean) -> Unit,
    ) {
        val access = svc ?: return done(false, true)
        if (action is SkydiveCommandTranslator.Action.DragPhase && action.phase == "cancel") {
            access.gestureEngine.cancel(action.gestureId)
            return done(true, false)
        }
        observeWindowState()
        val window = currentTarget ?: return done(false, true)
        if (targetGeneration >= 0L && targetGeneration != generation) {
            return done(false, true)
        }

        fun scaleX(px: Int, pw: Int): Float = px.toFloat() / pw.coerceAtLeast(1) * screenBounds.width()
        fun scaleY(py: Int, ph: Int): Float = py.toFloat() / ph.coerceAtLeast(1) * screenBounds.height()

        when (action) {
            is SkydiveCommandTranslator.Action.MoveCursor -> {
                access.gestureEngine.movePointer(
                    scaleX(action.x, action.pictureWidth),
                    scaleY(action.y, action.pictureHeight),
                ) { ok -> done(ok, false) }
            }
            is SkydiveCommandTranslator.Action.Click -> {
                access.gestureEngine.tap(
                    scaleX(action.x, action.pictureWidth),
                    scaleY(action.y, action.pictureHeight),
                    longPress = action.longPress,
                ) { ok -> done(ok, false) }
            }
            is SkydiveCommandTranslator.Action.DragPhase -> {
                access.gestureEngine.dragPhase(
                    gestureId = action.gestureId,
                    phase = action.phase,
                    x = scaleX(action.x, action.pictureWidth),
                    y = scaleY(action.y, action.pictureHeight),
                ) { ok -> done(ok, false) }
            }
            is SkydiveCommandTranslator.Action.ScrollSwipe -> {
                access.gestureEngine.swipe(
                    fromX = scaleX(action.fromX, action.pictureWidth),
                    fromY = scaleY(action.fromY, action.pictureHeight),
                    toX = scaleX(action.toX, action.pictureWidth),
                    toY = scaleY(action.toY, action.pictureHeight),
                    durationMs = 200L,
                ) { ok -> done(ok, false) }
            }
            is SkydiveCommandTranslator.Action.TypeText -> {
                val ok = AutomationEditor.commitText(
                    svc = access,
                    text = action.text,
                    target = window,
                    replaceExisting = false,
                    requireSelection = action.requireSelection,
                    afterDelete = action.afterDelete,
                )
                done(ok, false)
            }
            is SkydiveCommandTranslator.Action.PressKey -> {
                val ok = when (action.key.lowercase()) {
                    "back", "esc", "escape", "browser_back", "browserback", "alt+left" ->
                        access.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                    "spotlight" -> {
                        val home = packageManager.resolveActivity(
                            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
                            0,
                        )
                        val launcherPkg = home?.activityInfo?.packageName
                        if (launcherPkg != null) {
                            runCatching {
                                access.startActivity(
                                    Intent(Intent.ACTION_ALL_APPS)
                                        .setPackage(launcherPkg)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                )
                            }.isSuccess
                        } else false
                    }
                    else -> AutomationEditor.sendKeyChord(
                        svc = access,
                        chord = action.key,
                        target = window,
                        requireSelection = action.requireSelection,
                        afterDelete = action.afterDelete,
                    )
                }
                done(ok, false)
            }
            is SkydiveCommandTranslator.Action.InkDraw -> {
                val ok = access.overlay.drawInk(
                    xy = action.xy,
                    pictureWidth = action.pictureWidth,
                    pictureHeight = action.pictureHeight,
                    colorName = action.color,
                    size = action.size,
                    text = action.text,
                )
                done(ok, false)
            }
            SkydiveCommandTranslator.Action.ClearInk -> {
                access.overlay.clearInk()
                done(true, false)
            }
            is SkydiveCommandTranslator.Action.AnnounceLabel -> {
                access.overlay.announce(action.text)
                done(true, false)
            }
            else -> done(true, false)
        }
    }

    private fun stopSession(reason: String?) {
        if (activeInstance !== this) return
        activeInstance = null
        generation = -1L
        main.removeCallbacksAndMessages(null)
        runCatching { unregisterReceiver(screenOffReceiver) }
        svc?.removeObserver(accessibilityObserver)
        svc?.clearEditorBinding()
        svc?.gestureEngine?.cancel()
        svc?.overlay?.clearInk()
        svc?.overlay?.hidePointer()
        peer?.close()
        peer = null

        val elapsedSec = ((SystemClock.elapsedRealtime() - startedAtMs) / 1000L).coerceAtLeast(0L)
        Log.i(TAG, "Skydive ended (${reason ?: "normal"}), frames=$frameCount, duration=${elapsedSec}s")

        SkydiveController.updateState(
            SkydiveSessionState(
                phase = if (reason != null) SkydivePhase.ERROR else SkydivePhase.IDLE,
                statusMessage = reason.orEmpty(),
            ),
        )
        if (!reason.isNullOrBlank()) {
            Toast.makeText(this, reason, Toast.LENGTH_SHORT).show()
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        stopSession(null)
        super.onDestroy()
    }

    companion object {
        private const val TAG = "SkydiveLiveService"
        private const val CHANNEL_ID = "agclio_skydive_live"
        private const val NOTIFICATION_ID = 7388
        private const val HANDSHAKE_TIMEOUT_MS = 25_000L
        private const val MAX_SESSION_MS = 30 * 60_000L

        const val ACTION_START = "ai.antigem.skydive.START"
        const val ACTION_STOP = "ai.antigem.skydive.STOP"
        const val EXTRA_PROJECTION = "projection"
        const val EXTRA_TASK = "task"

        @Volatile
        internal var activeInstance: SkydiveLiveService? = null
            private set
    }
}
