package com.agclio.data.service

import com.agclio.data.notification.AppNotificationChannels
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.pm.ServiceInfo
import android.content.Intent
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import com.agclio.MainActivity
import com.agclio.core.resources.R
import com.agclio.data.agent.BackgroundChatTurn
import com.agclio.data.agent.BackgroundTurnPhase
import com.agclio.data.local.LocalTerminalManager
import com.agclio.data.local.RuntimeBindingInventory
import com.agclio.data.local.LocalAgentLifecycleSignal
import com.agclio.data.local.LocalServerManager
import com.agclio.data.local.canReleaseForegroundLease
import com.agclio.data.local.privateRuntimeOwnsNativeWork
import com.agclio.data.local.DshLocalRuntime
import com.agclio.data.local.LinuxEnvironmentManager
import com.agclio.data.local.LocalCliJobs
import com.agclio.data.local.OnboardingBootstrapCoordinator
import com.agclio.data.local.RuntimeHostClient
import com.agclio.data.local.SharedTools
import com.agclio.data.preferences.AndroidHostMode
import com.agclio.data.preferences.AndroidHostModePreferences
import com.agclio.data.remote.ExternalMcpGateway
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import com.agclio.data.automation.LocalAutomationScheduler
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf

open class AgclioService : Service(), LifecycleOwner, ViewModelStoreOwner, SavedStateRegistryOwner {

    private val lifecycleRegistry = LifecycleRegistry(this)
    private val store = ViewModelStore()
    private val savedStateRegistryController = SavedStateRegistryController.create(this)

    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val viewModelStore: ViewModelStore get() = store
    override val savedStateRegistry: SavedStateRegistry get() = savedStateRegistryController.savedStateRegistry

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var manualWakeLockRequested: Boolean = false
    private var autoWakeSuppressed = false
    private var retainChatTurn = false
    private var activeAgentWork: Boolean = false
    private var automationActive = false
    private var downloadActive = false
    private var currentSessionCount: Int = 0
    /** Run panel / IDE commands still running (they keep this service, and so the app, alive). */
    private var currentRunCount: Int = 0

    private val shouldHoldWakeLock: Boolean
        get() = manualWakeLockRequested || downloadActive || ((mainProcessAgentWork() || retainChatTurn || automationActive) && !autoWakeSuppressed)

    private fun mainProcessAgentWork() = activeAgentWork && !LocalServerManager.privateRuntimeOwnsNativeWork()

    private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val backgroundScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val hostMode by lazy { AndroidHostModePreferences.mode(applicationContext) }
    private var sleepReview: Job? = null
    private var latestStartId = 0
    // An idle retirement owns no chat lease and must never revoke a newer one.
    private var stoppingForIdle = false
    private var exitJob: Job? = null

    private fun retainedForeground(): Boolean {
        val gateway = ExternalMcpGateway.state.value
        return manualWakeLockRequested || downloadActive || mainProcessAgentWork() || retainChatTurn || automationActive ||
            LocalAutomationScheduler.runningTaskId.value != null ||
            BackgroundChatTurn.receipt.value?.phase == BackgroundTurnPhase.RETAINING ||
            currentSessionCount > 0 || currentRunCount > 0 || gateway.starting || gateway.url != null ||
            com.agclio.data.automation.background.ExperimentalPhoneSession.hasForegroundWork()
    }

    private fun mayReviewSleep(): Boolean = exitJob?.isActive != true && hostMode.value.canSleep(
        activityVisible = LocalAgentLifecycleSignal.window.value.foreground,
        confirmedIdle = true, retained = retainedForeground())

    /** Only the existing native owner can prove idle. Never turn a sleep into user Stop. */
    private fun reviewSleep(newStart: Boolean = false) {
        if (!mayReviewSleep() || newStart) {
            sleepReview?.cancel()
            sleepReview = null
        }
        if (!mayReviewSleep() || sleepReview?.isActive == true) return
        sleepReview = serviceScope.launch {
            // Coalesce lifecycle transitions and give an incoming command its admission window.
            delay(5_000)
            while (isActive && mayReviewSleep()) {
                val capturedStartId = latestStartId
                val confirmed = try {
                    LocalServerManager.canReleaseForegroundLease(applicationContext)
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { false }
                if (isActive && capturedStartId != 0 && latestStartId == capturedStartId &&
                    hostMode.value.canSleep(LocalAgentLifecycleSignal.window.value.foreground,
                        confirmed, retainedForeground()) && stopSelfResult(capturedStartId)) {
                    stoppingForIdle = true
                    _isRunning = false
                    automationForeground.value = false
                    return@launch
                }
                // Only while the foreground service still has uncertain/live native work.
                // No polling job survives idle sleep; new work cancels this idle review.
                delay(30_000)
            }
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun observeSleepMode() {
        serviceScope.launch {
            var previous = hostMode.value
            hostMode.collect { mode ->
                if (previous != mode && mode == AndroidHostMode.CONTINUOUS &&
                    LocalAgentLifecycleSignal.window.value.foreground) {
                    // Refresh START_STICKY through the existing legitimate Activity-visible start.
                    runCatching { start(this@AgclioService) }
                }
                previous = mode
            }
        }
        serviceScope.launch {
            listOf<Flow<*>>(hostMode, LocalAgentLifecycleSignal.window,
                LocalAgentLifecycleSignal.revision, RuntimeBindingInventory.pendingApprovalsActive,
                ExternalMcpGateway.state, LocalServerManager.rustHostStatus, RuntimeHostClient.snapshot,
                com.agclio.data.automation.background.ExperimentalPhoneSession.state,
                com.agclio.data.automation.background.ExperimentalPhoneSession.displayNotice)
                .map { it.map { Unit } }.merge().collect {
                    syncWakeLockState(userInitiated = false)
                    reviewSleep()
                }
        }
    }

    companion object {
        private const val TAG = "AgclioService"
        private const val CHANNEL_ID = "antigem_termux_service_channel"
        private const val NOTIFICATION_ID = 1337
        private const val WAKE_LOCK_TIMEOUT_MS = 60L * 60L * 1000L
        private const val WAKE_LOCK_RENEW_INTERVAL_MS = 45L * 60L * 1000L

        const val ACTION_WAKE_LOCK = "com.agclio.service_wake_lock"
        const val ACTION_WAKE_UNLOCK = "com.agclio.service_wake_unlock"
        const val ACTION_STOP_SERVICE = "com.agclio.service_stop"
        private const val ACTION_AUTOMATION_WAKE = "com.agclio.service_automation_wake"
        // This receipt is published only after Android startForeground succeeds,
        // not upon requesting the service or in onCreate's optimistic state.
        private val automationForeground = MutableStateFlow(false)

        fun startAutomationWake(context: Context) {
            context.startForegroundService(Intent(context, AgclioService::class.java)
                .setAction(ACTION_AUTOMATION_WAKE))
        }

        suspend fun awaitAutomationForeground(context: Context): Boolean {
            // A confirmed work owner can be reused. The task has already claimed
            // runningTaskId, preventing an idle release during admission.
            if (isRunning && automationForeground.value) return true
            if (runCatching { startAutomationWake(context) }.isFailure) return false
            return withTimeoutOrNull(5_000) { automationForeground.first { it } } == true && isRunning
        }

        @Volatile
        private var _isRunning: Boolean = false
        val isRunning: Boolean get() = _isRunning

        fun start(context: Context) {
            val intent = Intent(context, AgclioService::class.java)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, AgclioService::class.java).setAction(ACTION_STOP_SERVICE)
            context.startService(intent)
        }

        fun requestDisableBatteryOptimizations(context: Context) {
            try {
                val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                if (powerManager != null && !powerManager.isIgnoringBatteryOptimizations(context.packageName)) {
                    val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:${context.packageName}")
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                }
            } catch (e: Exception) {
                Log.d(TAG, "Failed requesting battery optimization ignore: ${e.message}")
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        _isRunning = true
        savedStateRegistryController.performRestore(null)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)

        activeAgentWork = RuntimeBindingInventory.activeAgentWork.value
        automationActive = LocalAutomationScheduler.runningTaskId.value != null
        downloadActive = OnboardingBootstrapCoordinator.hasActiveDownloads()
        if (shouldHoldWakeLock) {
            acquireWakeLocksInternal(userInitiated = false)
        }
        runStartForeground()
        observeTerminalSessions()
        observeSleepMode()
        serviceScope.launch {
            LocalAutomationScheduler.runningTaskId.collect { id ->
                val active = id != null
                if (active != automationActive) {
                    automationActive = active
                    if (!active && !activeAgentWork && !retainChatTurn) autoWakeSuppressed = false
                    syncWakeLockState(userInitiated = false)
                    updateNotification()
                    reviewSleep()
                }
            }
        }
        serviceScope.launch {
            listOf<Flow<*>>(
                OnboardingBootstrapCoordinator.state,
                LinuxEnvironmentManager.states,
                SharedTools.states,
                LocalCliJobs.busy,
                DshLocalRuntime.status,
            ).map { it.map { Unit } }.merge().collect {
                val active = OnboardingBootstrapCoordinator.hasActiveDownloads()
                if (active != downloadActive) {
                    downloadActive = active
                    syncWakeLockState(userInitiated = false)
                    updateNotification()
                    reviewSleep()
                }
            }
        }
        serviceScope.launch {
            BackgroundChatTurn.receipt.collect { receipt ->
                val requested = receipt?.phase == BackgroundTurnPhase.RETAINING
                if (retainChatTurn != requested) {
                    retainChatTurn = requested
                    syncWakeLockState(userInitiated = false)
                    updateNotification()
                    reviewSleep()
                }
            }
        }
        backgroundScope.launch {
            com.agclio.data.remote.AndroidLocalBridgeServer.instance.start(applicationContext)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        latestStartId = startId
        stoppingForIdle = false
        sleepReview?.cancel()
        sleepReview = null
        // Android may deliver a new start to this instance after an idle stopSelf request.
        // Mark the new start live before the foreground Activity or caller checks it again.
        if (action != ACTION_STOP_SERVICE && action?.endsWith(".service_stop") != true) {
            _isRunning = true
        }
        when {
            action == ACTION_STOP_SERVICE || action?.endsWith(".service_stop") == true -> {
                Log.d(TAG, "ACTION_STOP_SERVICE intent received")
                actionStopService()
                return START_NOT_STICKY
            }
            action == ACTION_WAKE_LOCK || action?.endsWith(".service_wake_lock") == true -> {
                Log.d(TAG, "ACTION_WAKE_LOCK intent received")
                actionAcquireWakeLock()
            }
            action == ACTION_WAKE_UNLOCK || action?.endsWith(".service_wake_unlock") == true -> {
                Log.d(TAG, "ACTION_WAKE_UNLOCK intent received")
                actionReleaseWakeLock()
            }
            action == ACTION_AUTOMATION_WAKE -> {
                // Only secure Android's real foreground lease. The claimed task
                // is responsible for waking Rust; no bulk CLI prewarm here.
                runStartForeground()
            }
            else -> {
                runStartForeground()
                backgroundScope.launch {
                    com.agclio.data.local.LocalServerManager.initializeRustHost(applicationContext)
                }
            }
        }

        reviewSleep(newStart = true)
        return if (hostMode.value == AndroidHostMode.CONTINUOUS) START_STICKY else START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        _isRunning = false
        automationForeground.value = false
        // A subsequent start may have claimed a new RETAINING turn while the old idle
        // instance was being destroyed. Revocation is only for non-idle teardown.
        if (!stoppingForIdle) BackgroundChatTurn.revoke(this)
        serviceScope.cancel()
        backgroundScope.cancel()
        manualWakeLockRequested = false
        activeAgentWork = false
        releaseWakeLocksInternal(showToast = false)

        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        store.clear()

        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun observeTerminalSessions() {
        serviceScope.launch {
            val activeSessions = LocalTerminalManager.sessions.flatMapLatest { sessions ->
                // The service-owned PTYs are already counted/held by :runtime.
                val mainSessions = sessions.filterNot { it.serviceOwned }
                if (mainSessions.isEmpty()) flowOf(0)
                else combine(mainSessions.map { it.isExited }) { exited -> exited.count { !it } }
            }
            combine(
                activeSessions,
                com.agclio.data.run.RunManager.runs,
                RuntimeBindingInventory.activeAgentWork
            ) { sessions, runs, agentActive ->
                Triple(sessions, runs.count { it.status == com.agclio.data.run.RunStatus.RUNNING }, agentActive)
            }.collect { (sessions, running, agentActive) ->
                val workChanged = activeAgentWork != agentActive
                val countsChanged = currentSessionCount != sessions || currentRunCount != running
                if (!workChanged && !countsChanged) return@collect
                currentSessionCount = sessions
                currentRunCount = running
                if (!agentActive) autoWakeSuppressed = false
                activeAgentWork = agentActive
                if (workChanged) {
                    syncWakeLockState(userInitiated = false)
                }
                updateNotification()
                reviewSleep()
            }
        }
    }

    private fun runStartForeground() {
        setupNotificationChannel()
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        automationForeground.value = true
    }

    private fun setupNotificationChannel() {
        AppNotificationChannels.ensureChannel(
            context = this,
            id = CHANNEL_ID,
            name = getString(R.string.notification_terminal_service),
            importance = NotificationManager.IMPORTANCE_LOW,
            description = getString(R.string.notification_terminal_service_description),
            showBadge = false,
        )
    }

    private fun updateNotification() {
        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        notificationManager?.notify(NOTIFICATION_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val wakeLockHeld = wakeLock?.isHeld == true

        val sessions = resources.getQuantityString(R.plurals.notification_terminal_sessions, currentSessionCount, currentSessionCount)
        val sessionText = if (currentRunCount > 0) getString(R.string.notification_terminal_running, sessions, currentRunCount) else sessions
        val notificationText = when {
            downloadActive -> getString(R.string.notification_background_download)
            wakeLockHeld -> getString(R.string.notification_terminal_wake_lock, sessionText)
            else -> sessionText
        }

        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this, 0, launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // Exit action
        val exitIntent = Intent(this, AgclioService::class.java).setAction(ACTION_STOP_SERVICE)
        val exitPendingIntent = PendingIntent.getService(
            this, 1, exitIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // WakeLock toggle action
        val wakeAction = if (wakeLockHeld) ACTION_WAKE_UNLOCK else ACTION_WAKE_LOCK
        val toggleWakeLockIntent = Intent(this, AgclioService::class.java).setAction(wakeAction)
        val wakePendingIntent = PendingIntent.getService(
            this, 2, toggleWakeLockIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val wakeActionTitle = getString(if (wakeLockHeld) R.string.notification_release_wake_lock else R.string.notification_acquire_wake_lock)
        val wakeActionIcon = if (wakeLockHeld) android.R.drawable.ic_lock_idle_lock else android.R.drawable.ic_lock_lock

        val priority = if (wakeLockHeld) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_LOW

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(notificationText)
            .setSmallIcon(R.drawable.ic_agclio_notification)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setShowWhen(false)
            .setPriority(priority)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.notification_terminal_exit), exitPendingIntent)
            .addAction(wakeActionIcon, wakeActionTitle, wakePendingIntent)
            .build()
    }

    private val wakeLockHandler = Handler(Looper.getMainLooper())
    private val wakeLockRenewalRunnable = object : Runnable {
        @SuppressLint("WakelockTimeout")
        override fun run() {
            if (!shouldHoldWakeLock) {
                Log.d(TAG, "WakeLock no longer needed at renewal checkpoint; releasing locks")
                releaseWakeLocksInternal(showToast = false)
                updateNotification()
                return
            }
            try {
                val existing = wakeLock
                if (existing != null) {
                    existing.acquire(WAKE_LOCK_TIMEOUT_MS)
                } else {
                    acquireWakeLocksInternal(userInitiated = false)
                    return
                }
                if (wifiLock?.isHeld != true) {
                    acquireWifiLockInternal()
                }
                Log.d(TAG, "Renewed partial WakeLock (activeAgentWork=$activeAgentWork, manual=$manualWakeLockRequested)")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to renew WakeLock: ${e.message}")
            }
            wakeLockHandler.removeCallbacks(this)
            wakeLockHandler.postDelayed(this, WAKE_LOCK_RENEW_INTERVAL_MS)
        }
    }

    private fun syncWakeLockState(userInitiated: Boolean) {
        if (shouldHoldWakeLock) {
            acquireWakeLocksInternal(userInitiated = userInitiated)
        } else {
            releaseWakeLocksInternal(showToast = userInitiated)
        }
    }

    private fun acquireWifiLockInternal() {
        if (wifiLock?.isHeld == true) return
        try {
            val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wifiManager.createWifiLock(mode, "agclio:service-wifilock").apply {
                setReferenceCounted(false)
                acquire()
            }
            Log.d(TAG, "Acquired WifiLock (mode=$mode)")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to acquire WifiLock: ${e.message}")
        }
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireWakeLocksInternal(userInitiated: Boolean) {
        val alreadyHeld = wakeLock?.isHeld == true
        if (!alreadyHeld) {
            try {
                val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager
                if (powerManager != null) {
                    wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "agclio:service-wakelock").apply {
                        setReferenceCounted(false)
                        acquire(WAKE_LOCK_TIMEOUT_MS)
                    }
                    Log.d(TAG, "Acquired partial WakeLock (activeAgentWork=$activeAgentWork, manual=$manualWakeLockRequested)")
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to acquire WakeLock: ${e.message}")
            }
        } else {
            // Refresh the safety timeout when transitioning between manual and automatic ownership.
            try {
                wakeLock?.acquire(WAKE_LOCK_TIMEOUT_MS)
            } catch (e: Exception) {
                Log.d(TAG, "Failed to refresh WakeLock timeout: ${e.message}")
            }
        }

        acquireWifiLockInternal()

        wakeLockHandler.removeCallbacks(wakeLockRenewalRunnable)
        wakeLockHandler.postDelayed(wakeLockRenewalRunnable, WAKE_LOCK_RENEW_INTERVAL_MS)

        if (userInitiated) {
            requestDisableBatteryOptimizations(this)
            updateNotification()
            if (!alreadyHeld) {
                wakeLockHandler.post {
                    Toast.makeText(this@AgclioService, R.string.notification_wake_lock_activated, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun releaseWakeLocksInternal(showToast: Boolean) {
        wakeLockHandler.removeCallbacks(wakeLockRenewalRunnable)
        if (wakeLock == null && wifiLock == null) {
            Log.d(TAG, "Ignoring releasing WakeLocks since none are already held")
            return
        }

        try {
            wakeLock?.let {
                if (it.isHeld) it.release()
            }
            wakeLock = null
        } catch (e: Exception) {
            Log.w(TAG, "Error releasing WakeLock: ${e.message}")
        }

        try {
            wifiLock?.let {
                if (it.isHeld) it.release()
            }
            wifiLock = null
        } catch (e: Exception) {
            Log.w(TAG, "Error releasing WifiLock: ${e.message}")
        }

        Log.d(TAG, "WakeLocks released successfully")
        if (showToast) {
            updateNotification()
            wakeLockHandler.post {
                Toast.makeText(this@AgclioService, R.string.notification_wake_lock_released, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun actionAcquireWakeLock() {
        autoWakeSuppressed = false
        manualWakeLockRequested = true
        syncWakeLockState(userInitiated = true)
    }

    private fun actionReleaseWakeLock() {
        // Respect explicit release until this batch of active work has finished.
        autoWakeSuppressed = activeAgentWork || retainChatTurn || automationActive
        retainChatTurn = false
        BackgroundChatTurn.revoke(this)
        manualWakeLockRequested = false
        syncWakeLockState(userInitiated = true)
        updateNotification()
    }

    private fun actionStopService() {
        if (exitJob?.isActive == true) return
        // Exit is an explicit local stop; no asynchronous forceKill/exit before
        // the independent runtime has acknowledged actual native cleanup.
        exitJob = serviceScope.launch {
            try {
                com.agclio.data.local.LocalServerManager.stopForAppExit(applicationContext)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.w(TAG, "Local runtime exit was not confirmed", failure)
                Toast.makeText(this@AgclioService,
                    getString(R.string.notification_terminal_exit_unconfirmed), Toast.LENGTH_LONG).show()
                return@launch
            }
            _isRunning = false
            automationForeground.value = false
            manualWakeLockRequested = false
            activeAgentWork = false
            releaseWakeLocksInternal(showToast = false)
            runCatching { LocalTerminalManager.detachForAppExit() }
                .onFailure { Log.w(TAG, "Error detaching local terminal clients", it) }
            runCatching { com.agclio.data.local.RuntimeEnvironments.onAppExit(this@AgclioService) }
                .onFailure { Log.w(TAG, "Error closing app-side runtime connections", it) }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            android.os.Process.killProcess(android.os.Process.myPid())
            kotlin.system.exitProcess(0)
        }.also { job ->
            job.invokeOnCompletion {
                if (_isRunning) serviceScope.launch { exitJob = null; reviewSleep() }
            }
        }
    }
}
