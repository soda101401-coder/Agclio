package com.agclio.data.automation.background

import android.app.ActivityOptions
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Display
import androidx.core.content.ContextCompat
import com.agclio.data.adb.DisplayAudioJournal
import com.agclio.data.adb.ShizukuAutomation
import com.agclio.data.adb.ShizukuBackgroundDisplayClient
import com.agclio.data.adb.ShizukuBackgroundDisplayService
import com.agclio.data.automation.AutomationAccessibilityService
import com.agclio.data.automation.AutomationControl
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import rikka.shizuku.Shizuku

/** Explicitly enabled isolated display. A missing or stale scope must never mean the main screen. */
object ExperimentalPhoneSession {
    data class Scope(
        val displayId: Int, val generation: Long, val width: Int, val height: Int,
        val owner: String, val targetPackage: String, val independent: Boolean,
    )
    data class Frame(val scope: Scope, val bitmap: Bitmap, val sequence: Long)
    sealed interface State {
        data object Idle : State
        data object Starting : State
        data class Ready(val scope: Scope) : State
        data class Failed(val message: String) : State
    }

    enum class DisplayNoticePhase { RUNNING, RELEASING, RELEASE_UNCONFIRMED }
    data class DisplayNotice(
        val displayId: Int, val generation: Long, val token: String, val owner: String,
        val phase: DisplayNoticePhase = DisplayNoticePhase.RUNNING,
    ) {
        fun matches(displayId: Int, generation: Long, token: String, owner: String): Boolean =
            this.displayId == displayId && this.generation == generation &&
                this.token == token && this.owner == owner
    }
    private val mutableDisplayNotice = MutableStateFlow<DisplayNotice?>(null)
    val displayNotice: StateFlow<DisplayNotice?> = mutableDisplayNotice.asStateFlow()
    @Volatile var onForegroundRequested: ((Context) -> Unit)? = null

    fun hasForegroundWork(): Boolean = state.value == State.Starting ||
        displayNotice.value?.phase in setOf(DisplayNoticePhase.RUNNING, DisplayNoticePhase.RELEASING)

    private val mutableEnabled = MutableStateFlow(false)
    val enabledState: StateFlow<Boolean> = mutableEnabled.asStateFlow()
    val enabled: Boolean get() = mutableEnabled.value
    private val mutableMuteAudio = MutableStateFlow(false)
    val muteAudioState: StateFlow<Boolean> = mutableMuteAudio.asStateFlow()
    private val mutePrefLoaded = AtomicBoolean(false)
    private val epoch = AtomicLong()
    val modeGeneration: Long get() = epoch.get()
    private val mutableState = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = mutableState.asStateFlow()
    private val mutablePreview = MutableStateFlow<Frame?>(null)
    val preview: StateFlow<Frame?> = mutablePreview.asStateFlow()
    private val lifecycle = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val publication = Any()
    private val releaseFence = Mutex()
    @Volatile private var unconfirmedDisplay: Display? = null
    internal val hasUnconfirmedDisplay: Boolean get() = unconfirmedDisplay?.isValid == true
    @Volatile private var active: Run? = null

    @Volatile internal var agentLease: AgentDisplayLease? = null
        private set

    private class Run(
        val context: Context,
        val generation: Long,
        val spec: DisplaySpec,
        val worker: HandlerThread,
        val reader: ImageReader,
        val bridge: ShizukuBackgroundDisplayClient,
        val manager: DisplayManager,
    ) {
        // A lookup hint only. The service verifies current task and display membership.
        val launched = mutableSetOf<ComponentName>()
        val noticeToken = UUID.randomUUID().toString()
        val closed = AtomicBoolean()
        val frames = BackgroundDisplayFrames()
        val frameReader = BackgroundPhoneFrameReader()
        val displayRemoved = CompletableDeferred<Unit>()
        val released = CompletableDeferred<Unit>()
        @Volatile var scope: Scope? = null
        @Volatile var captureScope: Scope? = null
        @Volatile var display: Display? = null
        var receiver: BroadcastReceiver? = null
        var displayListener: DisplayManager.DisplayListener? = null
        var shizukuDeath: Shizuku.OnBinderDeadListener? = null
        var shizukuPermission: Shizuku.OnRequestPermissionResultListener? = null
        var accessibilityJob: Job? = null
        var previewJob: Job? = null
        val frameHandler = Handler(worker.looper)
    }

    fun current(): Scope? {
        val scope = (state.value as? State.Ready)?.scope ?: return null
        val run = active ?: return null
        if (!enabled || run.scope != scope || run.closed.get()) return null
        if (!authorized(run)) {
            lose(run.generation, "Independent display or its authorization ended.")
            return null
        }
        return scope
    }

    private fun authorized(run: Run) = run.bridge.isAlive() && run.display?.isValid == true &&
        ShizukuBackgroundDisplayService.isUnlocked(run.context) &&
        runCatching { Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED }.getOrDefault(false)

    internal val activeDisplayId: Int
        get() = active?.display?.displayId ?: Display.INVALID_DISPLAY

    fun isCurrent(scope: Scope): Boolean = current() == scope

    /** Fast in-memory check for mid-call guards; lifecycle listeners revoke active immediately on lock/loss. */
    internal fun isStillCurrent(scope: Scope): Boolean {
        val run = active ?: return false
        return enabled && !run.closed.get() && run.scope == scope &&
            (state.value as? State.Ready)?.scope == scope
    }

    internal fun onMainForegroundChanged(packageName: String) {
        val run = active ?: return
        val displayId = run.scope?.displayId ?: return
        if (run.closed.get() || (!mutableMuteAudio.value && !DisplayAudioJournal(run.context).pending())) return
        lifecycle.launch {
            if (active === run) runCatching { run.bridge.foregroundChanged(displayId, packageName) }
        }
    }

    private val recoveryAttached = AtomicBoolean()
    fun attachAudioRecovery(context: Context) {
        if (!recoveryAttached.compareAndSet(false, true)) return
        val app = context.applicationContext
        Shizuku.addBinderReceivedListenerSticky { recoverPendingAudio(app) }
        Shizuku.addRequestPermissionResultListener { _, _ -> recoverPendingAudio(app) }
    }

    private fun recoverPendingAudio(app: Context) {
        lifecycle.launch {
            releaseFence.withLock {
                if (active == null && DisplayAudioJournal(app).pending() && ShizukuAutomation.status() == ShizukuAutomation.Status.READY) {
                    val bridge = ShizukuBackgroundDisplayClient(app) {}
                    try { bridge.recover() } catch (failure: Exception) {
                        Log.w("AndroidPhoneHost", "Independent display audio recovery remains unconfirmed: " + failure.javaClass.simpleName)
                    } finally { bridge.close() }
                }
            }
        }
    }

    fun syncMutePreference(context: Context) {
        if (!mutePrefLoaded.compareAndSet(false, true)) return
        val saved = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_MUTE_AUDIO, false)
        mutableMuteAudio.value = saved
    }

    fun toggleMute(context: Context) {
        val app = context.applicationContext
        syncMutePreference(app)
        val next = !mutableMuteAudio.value
        mutableMuteAudio.value = next
        app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_MUTE_AUDIO, next).apply()
        val run = active ?: return
        val scope = run.scope ?: return
        lifecycle.launch {
            runCatching { run.bridge.setMute(scope.displayId, next && AutomationControl.accessibilityRunning.value, scope.targetPackage) }
        }
    }

    /** The process owns both transitions, even if the settings page leaves composition mid-call. */
    fun toggle(context: Context) {
        val app = context.applicationContext
        lifecycle.launch {
            if (enabled) exit() else start(app)
        }
    }

    // The caller checks ownership and the observed mode on Main before entering. An
    // intervening manual toggle clears the lease, so cleanup cannot close its replacement.
    internal suspend fun startAgent(context: Context, lease: AgentDisplayLease): Result<Scope> {
        check(Looper.myLooper() == Looper.getMainLooper() && !enabled && agentLease == null)
        agentLease = lease
        var ready = false
        try {
            return start(context).also { ready = it.isSuccess }
        } finally {
            if (!ready && agentLease === lease) withContext(NonCancellable) { exit() }
        }
    }

    internal suspend fun stopAgent(lease: AgentDisplayLease) {
        check(Looper.myLooper() == Looper.getMainLooper() && agentLease === lease)
        exit()
    }

    internal suspend fun disconnectAgent(socket: PhoneDisplayTurnBinding) {
        if (agentLease?.socket !== socket) return
        withContext(NonCancellable + Dispatchers.Main.immediate) {
            if (agentLease?.socket === socket) exit()
        }
    }

    /** Creates a real isolated native display. The initial target is deliberately unassigned. */
    private suspend fun start(context: Context): Result<Scope> = withContext(Dispatchers.Main.immediate) {
        current()?.let { return@withContext Result.success(it) }
        if (active != null && state.value == State.Starting) {
            return@withContext Result.failure(IllegalStateException("Independent display is already starting."))
        }
        val id = epoch.incrementAndGet()
        mutableEnabled.value = true
        val old = detach(State.Starting)
        runCatching { onForegroundRequested?.invoke(context.applicationContext) }
        try {
            if (old != null) release(old)
            releaseFence.withLock { }
        } catch (cancelled: CancellationException) {
            if (modeGeneration == id) mutableState.value = State.Idle
            throw cancelled
        }
        if (!enabled || modeGeneration != id) return@withContext interrupted()
        if (unconfirmedDisplay?.isValid == true) {
            val failure = IllegalStateException("Android has not confirmed release of the previous display.")
            mutableState.value = State.Failed(errorMessage(failure))
            return@withContext Result.failure(failure)
        }
        unconfirmedDisplay = null
        val app = context.applicationContext
        val run = try {
            check(ShizukuBackgroundDisplayService.isUnlocked(app)) { "Unlock the phone before opening the independent display." }
            val manager = requireNotNull(app.getSystemService(DisplayManager::class.java)) { "DisplayManager is unavailable." }
            val mainMode = manager.getDisplay(Display.DEFAULT_DISPLAY)?.mode
            val metrics = app.resources.displayMetrics
            val spec = independentDisplaySpec(
                mainMode?.physicalWidth ?: metrics.widthPixels,
                mainMode?.physicalHeight ?: metrics.heightPixels,
                metrics.densityDpi,
            )
            val worker = HandlerThread("Agclio-independent-display").apply { start() }
            try {
                // One pending preview buffer plus two free slots for acquireLatestImage.
                val reader = ImageReader.newInstance(spec.width, spec.height, PixelFormat.RGBA_8888, 3)
                val bridge = ShizukuBackgroundDisplayClient(app) { lose(id, "Independent display service disconnected.") }
                Run(app, id, spec, worker, reader, bridge, manager)
            } catch (failure: Exception) {
                worker.quitSafely()
                throw failure
            }
        } catch (failure: Exception) {
            if (modeGeneration == id) mutableState.value = State.Failed(errorMessage(failure))
            return@withContext Result.failure(failure)
        }
        val spec = run.spec
        synchronized(publication) { active = run }
        try {
            syncMutePreference(app)
            registerLifecycle(run)
            val displayId = run.bridge.create(run.reader.surface, spec.width, spec.height, spec.density, mutableMuteAudio.value && AutomationControl.accessibilityRunning.value)
            ensureActive(run)
            val display = requireNotNull(run.manager.getDisplay(displayId)) { "The created display is not accessible." }
            check(displayId != Display.DEFAULT_DISPLAY && display.isValid &&
                display.mode.physicalWidth == spec.width && display.mode.physicalHeight == spec.height) {
                "Android did not return a valid independent display with the requested frame size."
            }
            val initial = Scope(displayId, id, spec.width, spec.height, app.packageName, "", true)
            run.display = display
            AutomationControl.initialize(app)
            mutableDisplayNotice.value = DisplayNotice(displayId, id, run.noticeToken, app.packageName)
            run.scope = initial
            run.captureScope = initial
            run.reader.setOnImageAvailableListener({ readFrame(run) }, run.frameHandler)
            run.previewJob = lifecycle.launch {
                mutablePreview.subscriptionCount.collect { count ->
                    if (count > 0) requestPreview(run)
                }
            }
            // The shell-owned display is ready once Android has returned its verified lease.
            // A target app may not exist yet: Presentation windows are optional UI, and
            // Android can refuse them on a multi-activity display. A preview frame is
            // never a prerequisite for the first real Agent launch.
            publishReady(run, initial)
            Result.success(initial)
        } catch (cancelled: CancellationException) {
            if (active === run) {
                epoch.incrementAndGet()
                detach(State.Idle)
            }
            release(run)
            throw cancelled
        } catch (failure: Exception) {
            fail(run, failure)
        }
    }

    /** One dispatch per request. Both restored and new tasks require a live target window. */
    internal suspend fun launch(
        scope: Scope, target: ComponentName, page: Intent?,
    ): Result<Scope> = withContext(Dispatchers.Main.immediate) {
        if (!isCurrent(scope)) return@withContext interrupted()
        val run = active ?: return@withContext interrupted()
        try {
            dispatchLaunch(run, scope, target, page)
        } catch (cancelled: CancellationException) {
            // The caller owns the action, not the display. Only reconcile the already dispatched
            // launch; cancellation must never send another intent or return a success to the caller.
            if (active === run && state.value == State.Starting) {
                withContext(NonCancellable) { recoverLaunch(run, scope, cancelled, target.packageName) }
            }
            throw cancelled
        }
    }

    private suspend fun dispatchLaunch(run: Run, scope: Scope, target: ComponentName, page: Intent?): Result<Scope> =
        try {
            ensureActive(run)
            val confirmed = scope.copy(targetPackage = target.packageName)
            synchronized(publication) {
                run.captureScope = confirmed
                mutablePreview.value = null
                mutableState.value = State.Starting
            }
            val start = SystemClock.elapsedRealtime()
            val resumed = page == null && target in run.launched && run.bridge.resumeTask(scope.displayId, target)
            if (!resumed) {
                // Both launcher and page intents must originate from the actual app UID.
                // Revalidate after the suspending task lookup. Never retry a dispatched intent.
                ensureActive(run)
                check(authorized(run) && run.display?.displayId == scope.displayId && scope.displayId != Display.DEFAULT_DISPLAY) {
                    "Independent display changed before launch."
                }
                check(run.context.packageManager.hasSystemFeature(PackageManager.FEATURE_ACTIVITIES_ON_SECONDARY_DISPLAYS)) {
                    "Android cannot target activities to an independent display."
                }
                val intent = page ?: Intent.makeMainActivity(target)
                val options = ActivityOptions.makeBasic().setLaunchDisplayId(scope.displayId)
                if (Build.VERSION.SDK_INT >= 37 &&
                    run.context.checkSelfPermission("android.permission.REPOSITION_SELF_WINDOWS") == PackageManager.PERMISSION_GRANTED) {
                    options.setMovableTaskRequired(true)
                }
                run.context.startActivity(intent.addFlags(ShizukuBackgroundDisplayService.INDEPENDENT_TASK_FLAGS), options.toBundle())
            }
            lifecycle.launch {
                val mute = mutableMuteAudio.value && AutomationControl.accessibilityRunning.value
                runCatching { run.bridge.setMute(scope.displayId, mute, target.packageName) }
            }
            val dispatched = SystemClock.elapsedRealtime()
            val confirmedWindow = withContext(Dispatchers.IO) {
                ExperimentalPhoneWindows.awaitTarget(scope.displayId, target.packageName)
            }
            Log.d("AndroidPhoneHost", "display=${scope.displayId} dispatchMs=${dispatched - start} " +
                "windowMs=${SystemClock.elapsedRealtime() - dispatched} confirmed=$confirmedWindow")
            check(confirmedWindow) { "Android did not confirm the target app on the independent display." }
            if (page == null) run.launched.add(target)
            publishReady(run, confirmed)
            Result.success(confirmed)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            recoverLaunch(run, scope, failure)
        }

    private fun publishReady(run: Run, scope: Scope) {
        synchronized(publication) {
            ensureActive(run)
            run.scope = scope
            run.captureScope = scope
            mutableState.value = State.Ready(scope)
        }
        requestPreview(run)
    }

    private suspend fun recoverLaunch(
        run: Run, previous: Scope, failure: Exception, dispatchedPackage: String? = null,
    ): Result<Scope> {
        fun canRecover() = active === run && authorized(run) && AutomationControl.accessibilityRunning.value
        if (!canRecover()) return fail(run, failure)
        val confirmed = withContext(Dispatchers.IO) {
            val service = AutomationAccessibilityService.instance ?: return@withContext null
            val root = runCatching {
                ExperimentalPhoneWindows.root(service, previous.displayId, prefetch = 0)
            }.getOrNull() ?: return@withContext null
            try {
                root.packageName?.toString()?.takeIf { it == previous.targetPackage || it == dispatchedPackage }
            } finally {
                @Suppress("DEPRECATION")
                root.recycle()
            }
        }
        if (!canRecover()) return fail(run, failure)
        // Keep the display and its tasks. A missing target requires a new explicit launch.
        val restored = previous.copy(targetPackage = confirmed.orEmpty())
        try {
            publishReady(run, restored)
        } catch (lost: Exception) {
            return fail(run, lost)
        }
        return Result.failure(failure)
    }

    suspend fun stop() = withContext(Dispatchers.Main.immediate) {
        if (agentLease != null) return@withContext exit()
        epoch.incrementAndGet()
        detach(State.Idle)?.let { release(it) }
        releaseFence.withLock { }
    }

    /** Notification actions are valid only for the exact still-active native display. */
    suspend fun stopIfCurrent(displayId: Int, generation: Long, token: String, owner: String): Boolean =
        withContext(Dispatchers.Main.immediate) {
            val run = active ?: return@withContext false
            val notice = displayNotice.value ?: return@withContext false
            if (notice.phase != DisplayNoticePhase.RUNNING ||
                !notice.matches(displayId, generation, token, owner) ||
                run.generation != generation || run.noticeToken != token ||
                run.display?.displayId != displayId || run.closed.get()) return@withContext false
            exit()
            true
        }

    private suspend fun exit() = withContext(Dispatchers.Main.immediate) {
        val next = epoch.incrementAndGet()
        agentLease = null
        val old = detach(State.Idle)
        // User selection and system release are separate. Revoke the old scope
        // and return to main-screen mode even if Android cannot confirm cleanup.
        // A subsequent start still waits for release and refuses a duplicate display.
        old?.display?.takeIf { it.isValid }?.let { unconfirmedDisplay = it }
        mutableEnabled.value = false
        old?.let { release(it) }
        releaseFence.withLock { }
        if (modeGeneration == next) {
            if (hasUnconfirmedDisplay) {
                mutableState.value = State.Failed("Android has not confirmed release of the previous display.")
            } else {
                unconfirmedDisplay = null
                mutableState.value = State.Idle
            }
        }
    }

    private fun ensureActive(run: Run) {
        check(active === run && !run.closed.get() && enabled && modeGeneration == run.generation &&
            ShizukuBackgroundDisplayService.isUnlocked(run.context)) { "Independent display authorization changed." }
    }

    private fun detach(next: State): Run? = synchronized(publication) {
        val run = active
        active = null
        // A display selection/lifecycle change invalidates both previous observations and held pointers.
        ExperimentalPhoneAutomation.releaseDisplayState()
        com.agclio.data.automation.AndroidAutomation.forgetElements()
        com.agclio.data.automation.AutomationAccessibilityService.instance?.let { service ->
            service.bumpWindowGeneration()
            service.bumpSecondaryWindowGeneration()
            service.gestureEngine.cancel()
        }
        run?.captureScope = null
        mutablePreview.value = null
        mutableState.value = next
        run
    }

    private suspend fun fail(run: Run, failure: Exception): Result<Scope> {
        if (active === run) {
            epoch.incrementAndGet()
            detach(State.Failed(errorMessage(failure)))
            if (agentLease != null) {
                agentLease = null
                mutableEnabled.value = false
            }
        }
        release(run)
        return Result.failure(failure)
    }

    private fun lose(id: Long, message: String) {
        lifecycle.launch {
            val run = active?.takeIf { it.generation == id } ?: return@launch
            fail(run, IllegalStateException(message))
        }
    }

    private fun registerLifecycle(run: Run) {
        run.receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == Intent.ACTION_SCREEN_OFF) lose(run.generation, "Phone screen locked or turned off.")
            }
        }.also {
            ContextCompat.registerReceiver(run.context, it, IntentFilter(Intent.ACTION_SCREEN_OFF), ContextCompat.RECEIVER_NOT_EXPORTED)
        }
        run.displayListener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit
            override fun onDisplayChanged(displayId: Int) = Unit
            override fun onDisplayRemoved(displayId: Int) {
                if (run.display?.displayId == displayId) {
                    run.displayRemoved.complete(Unit)
                    if (mutableDisplayNotice.value?.token == run.noticeToken) mutableDisplayNotice.value = null
                    if (unconfirmedDisplay === run.display) unconfirmedDisplay = null
                    if (run.closed.get()) {
                        run.displayListener?.let { runCatching { run.manager.unregisterDisplayListener(it) } }
                    }
                    lose(run.generation, "Android removed the independent display.")
                }
            }
        }.also { run.manager.registerDisplayListener(it, Handler(Looper.getMainLooper())) }
        run.shizukuDeath = Shizuku.OnBinderDeadListener { lose(run.generation, "Shizuku disconnected.") }.also {
            Shizuku.addBinderDeadListener(it)
        }
        run.shizukuPermission = Shizuku.OnRequestPermissionResultListener { _, _ ->
            if (ShizukuAutomation.status() != ShizukuAutomation.Status.READY) {
                lose(run.generation, "Shizuku authorization ended.")
            }
        }.also { Shizuku.addRequestPermissionResultListener(it) }
        // A disconnected/paused accessibility service is not allowed to keep a target session alive.
        run.accessibilityJob = lifecycle.launch {
            AutomationControl.accessibilityRunning.collect { running ->
                if (active !== run) return@collect
                if (!running) {
                    run.scope?.displayId?.let { runCatching { run.bridge.setMute(it, false) } }
                }
                if (!running && run.scope?.targetPackage?.isNotEmpty() == true) {
                    lose(run.generation, "Accessibility service disconnected.")
                }
            }
        }
    }

    private fun requestPreview(run: Run) {
        run.frameHandler.post {
            if (!run.closed.get() && mutablePreview.subscriptionCount.value > 0) {
                run.frames.resetThrottle()
                readFrame(run)
            }
        }
    }

    private fun readFrame(run: Run) {
        try {
            if (run.closed.get()) return
            val scope = run.captureScope ?: return
            run.frameReader.drain(run.reader, scope)
            val now = SystemClock.elapsedRealtime()
            val visible = run.scope === scope && mutablePreview.subscriptionCount.value > 0
            if (!run.frames.wantsFrame(now, visible)) return
            run.frameReader.take(scope)?.use { image ->
                if (!ShizukuBackgroundDisplayService.isUnlocked(run.context)) {
                    lose(run.generation, "Phone screen locked or turned off.")
                    return
                }
                val winGen = AutomationAccessibilityService.instance?.currentSecondaryWindowGeneration() ?: -1L
                val bitmap = run.frameReader.copy(image, scope.width, scope.height, scope, winGen) ?: return
                synchronized(publication) {
                    if (active !== run || run.closed.get() || run.captureScope !== scope) {
                        bitmap.recycle()
                        return
                    }
                    val sequence = run.frames.publish(now)
                    if (sequence == null) {
                        bitmap.recycle()
                        return
                    }
                    mutablePreview.value = Frame(scope, bitmap, sequence)
                }
            }
        } catch (failure: Exception) {
            if (!run.closed.get()) lose(run.generation, errorMessage(failure))
        }
    }

    private suspend fun release(run: Run) = withContext(NonCancellable + Dispatchers.Main.immediate) {
        if (!run.closed.compareAndSet(false, true)) {
            run.released.await()
            return@withContext
        }
        try {
            mutableDisplayNotice.value?.takeIf { it.token == run.noticeToken }?.let {
                mutableDisplayNotice.value = it.copy(phase = DisplayNoticePhase.RELEASING)
            }
            // Detached displays can remain alive while native cleanup is pending.
            // Record this before suspending even when lock/loss, not the toggle,
            // triggered the release.
            run.display?.takeIf { it.isValid }?.let { unconfirmedDisplay = it }
            releaseFence.withLock {
                run.frames.close()
                run.previewJob?.cancel()
                run.accessibilityJob?.cancel()
                runCatching { run.reader.setOnImageAvailableListener(null, null) }
                run.receiver?.let { runCatching { run.context.unregisterReceiver(it) } }
                run.shizukuDeath?.let { runCatching { Shizuku.removeBinderDeadListener(it) } }
                run.shizukuPermission?.let { runCatching { Shizuku.removeRequestPermissionResultListener(it) } }
                runCatching { run.bridge.close() }
                val display = run.display
                if (display?.isValid == true) {
                    withTimeoutOrNull(RELEASE_TIMEOUT) { run.displayRemoved.await() }
                    if (display.isValid) {
                        unconfirmedDisplay = display
                        if (active == null) mutableState.value = State.Failed("Android has not confirmed release of the previous display.")
                    }
                }
                if (display?.isValid == true) {
                    // Keep the existing listener until a late real display-removal event.
                    mutableDisplayNotice.value?.takeIf { it.token == run.noticeToken }?.let {
                        mutableDisplayNotice.value = it.copy(phase = DisplayNoticePhase.RELEASE_UNCONFIRMED)
                    }
                } else {
                    if (mutableDisplayNotice.value?.token == run.noticeToken) mutableDisplayNotice.value = null
                    run.displayListener?.let { runCatching { run.manager.unregisterDisplayListener(it) } }
                }
                run.frameReader.closeOnWorker(run.reader, run.worker)
            }
        } finally {
            mutableDisplayNotice.value?.takeIf { it.token == run.noticeToken &&
                it.phase == DisplayNoticePhase.RELEASING }?.let {
                mutableDisplayNotice.value = if (run.display?.isValid == true)
                    it.copy(phase = DisplayNoticePhase.RELEASE_UNCONFIRMED) else null
            }
            run.released.complete(Unit)
            recoverPendingAudio(run.context)
        }
    }

    internal suspend fun sendKey(scope: Scope, keyCode: Int): Boolean {
        val run = active ?: return false
        if (!isCurrent(scope)) return false
        return try {
            run.bridge.key(scope.displayId, keyCode)
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
    }

    internal enum class DirectTouchOutcome { COMPLETED, FALLBACK, FAILED }

    internal suspend fun injectTap(
        scope: Scope, x: Float, y: Float, longPress: Boolean, doubleTap: Boolean,
    ): DirectTouchOutcome {
        val run = active ?: return DirectTouchOutcome.FALLBACK
        if (!isCurrent(scope)) return DirectTouchOutcome.FALLBACK
        return try {
            if (run.bridge.tap(scope.displayId, x, y, longPress, doubleTap)) DirectTouchOutcome.COMPLETED
            else DirectTouchOutcome.FALLBACK
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            DirectTouchOutcome.FAILED
        }
    }

    internal suspend fun injectSwipe(
        scope: Scope, x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long,
    ): DirectTouchOutcome {
        val run = active ?: return DirectTouchOutcome.FALLBACK
        if (!isCurrent(scope)) return DirectTouchOutcome.FALLBACK
        return try {
            if (run.bridge.swipe(scope.displayId, x1, y1, x2, y2, durationMs)) DirectTouchOutcome.COMPLETED
            else DirectTouchOutcome.FALLBACK
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            DirectTouchOutcome.FAILED
        }
    }

    /** Grab a fresh independent-display frame copy directly from the live ImageReader. */
    internal suspend fun captureFrameBitmap(scope: Scope, windowGeneration: Long): Bitmap? {
        val run = active ?: return null
        if (!isCurrent(scope) || run.closed.get()) return null
        val claimed = AtomicBoolean(false)
        val deferred = CompletableDeferred<Bitmap?>()
        val posted = run.frameHandler.post {
            val bitmap = try {
                if (claimed.get() || active !== run || run.closed.get() || run.captureScope !== scope ||
                    !ShizukuBackgroundDisplayService.isUnlocked(run.context)) null
                else run.frameReader.captureLatest(run.reader, scope, windowGeneration)
            } catch (_: Exception) {
                null
            }
            if (claimed.compareAndSet(false, true)) {
                deferred.complete(bitmap)
            } else {
                bitmap?.recycle()
                deferred.complete(null)
            }
        }
        if (!posted) return null
        val result = withTimeoutOrNull(250L) { deferred.await() }
        if (result == null && !claimed.compareAndSet(false, true)) {
            runCatching { deferred.await()?.recycle() }
        }
        return result
    }

    private fun interrupted(): Result<Scope> = Result.failure(IllegalStateException("Independent display changed or stopped."))
    private fun errorMessage(error: Throwable): String = error.message?.takeIf(String::isNotBlank) ?: error.javaClass.simpleName

    private const val PREFS_NAME = "experimental_phone"
    private const val KEY_MUTE_AUDIO = "mute_audio"
    private const val RELEASE_TIMEOUT = 1_500L
}

internal data class DisplaySpec(val width: Int, val height: Int, val density: Int)

/** Match the phone's portrait aspect ratio and logical dp width while capping pixels to keep frame work light. */
internal fun independentDisplaySpec(rawWidth: Int, rawHeight: Int, rawDensity: Int): DisplaySpec {
    if (rawWidth <= 0 || rawHeight <= 0) return DisplaySpec(720, 1560, 320)
    val short = minOf(rawWidth, rawHeight)
    val long = maxOf(rawWidth, rawHeight)
    val width = minOf(short, 720).coerceAtLeast(320) and 1.inv()
    val height = ((long.toLong() * width / short).toInt().coerceAtLeast(320)) and 1.inv()
    val density = if (rawDensity > 0) ((rawDensity.toLong() * width / short).toInt()).coerceIn(160, 480) else 320
    return DisplaySpec(width, height, density)
}
