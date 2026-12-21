package ai.antigem.data.automation

import ai.antigem.data.local.RuntimeEnvironments
import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.DshLocalRuntime
import ai.antigem.data.local.RuntimeEnvironment
import ai.antigem.data.local.RuntimeLaunchRequest
import ai.antigem.data.local.RuntimeExecutionOwner
import ai.antigem.data.local.RuntimeExecutionRole
import ai.antigem.data.local.collectRuntimeCommand
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.UUID


/** WorkManager belongs to app; this module only owns the durable task queue. */
object LocalAutomationHooks {
    @Volatile var wake: ((Context, () -> Unit) -> Unit)? = null
}

/**
 * Checks and opens the Android / OEM background wake-up permissions required for reliable
 * local scheduled execution (Exact Alarms, Battery Optimization exemption, Xiaomi/OEM AutoStart).
 */
object LocalAutomationPermissions {
    data class Status(
        val canScheduleExactAlarms: Boolean,
        val ignoringBatteryOptimizations: Boolean,
        val notificationsEnabled: Boolean,
        val isXiaomiFamily: Boolean
    )

    fun check(context: Context): Status {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        val canExact = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            alarmManager?.canScheduleExactAlarms() == true
        } else {
            true
        }
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val ignoringBattery = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            pm?.isIgnoringBatteryOptimizations(context.packageName) == true
        } else {
            true
        }
        val notificationsOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED &&
                NotificationManagerCompat.from(context).areNotificationsEnabled()
        } else {
            NotificationManagerCompat.from(context).areNotificationsEnabled()
        }
        val manufacturer = Build.MANUFACTURER.orEmpty().lowercase()
        val brand = Build.BRAND.orEmpty().lowercase()
        val isXiaomi = manufacturer.contains("xiaomi") ||
            brand.contains("xiaomi") ||
            brand.contains("redmi") ||
            brand.contains("poco")
        return Status(
            canScheduleExactAlarms = canExact,
            ignoringBatteryOptimizations = ignoringBattery,
            notificationsEnabled = notificationsOk,
            isXiaomiFamily = isXiaomi
        )
    }

    fun openExactAlarmSettings(context: Context) {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
                data = Uri.parse("package:${context.packageName}")
            }
        } else {
            appDetailsIntent(context)
        }
        launchWithFallback(context, listOf(intent, appDetailsIntent(context)))
    }

    @SuppressLint("BatteryLife")
    fun openBatteryOptimizationSettings(context: Context) {
        val intents = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                add(
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:${context.packageName}")
                    }
                )
                add(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
            add(appDetailsIntent(context))
        }
        launchWithFallback(context, intents)
    }

    fun openAutoStartSettings(context: Context) {
        val oemCandidates = listOf(
            // Xiaomi / Redmi / POCO (MIUI & HyperOS)
            ComponentName(
                "com.miui.securitycenter",
                "com.miui.permcenter.autostart.AutoStartManagementActivity"
            ),
            // Huawei / Honor
            ComponentName(
                "com.huawei.systemmanager",
                "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"
            ),
            // OPPO / Realme / OnePlus (ColorOS)
            ComponentName(
                "com.coloros.safecenter",
                "com.coloros.safecenter.permission.startup.StartupAppListActivity"
            ),
            ComponentName(
                "com.oplus.safecenter",
                "com.oplus.safecenter.permission.startup.StartupAppListActivity"
            ),
            // vivo / iQOO (OriginOS)
            ComponentName(
                "com.iqoo.secure",
                "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"
            )
        ).map { cn -> Intent().setComponent(cn) }
        launchWithFallback(context, oemCandidates + appDetailsIntent(context))
    }

    fun openNotificationSettings(context: Context) {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        }
        launchWithFallback(context, listOf(intent, appDetailsIntent(context)))
    }

    private fun appDetailsIntent(context: Context): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:${context.packageName}")
        }

    private fun launchWithFallback(context: Context, candidates: List<Intent>) {
        for (intent in candidates) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val resolved = runCatching {
                context.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY) != null
            }.getOrDefault(false)
            if (resolved) {
                val ok = runCatching { context.startActivity(intent); true }.getOrDefault(false)
                if (ok) return
            }
        }
        runCatching {
            context.startActivity(appDetailsIntent(context).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}

/** One process owns the ledger. All reads/mutations and alarm replacements use one lock.
 * No lock is held while a command runs. A wake-up is a hint, never authority to run a task.
 */
object LocalAutomationScheduler {
    private const val TAG = "LocalAutomation"
    const val ACTION_ALARM_TRIGGER = "ai.antigem.action.LOCAL_AUTOMATION_TRIGGER"
    private const val ALARM_REQUEST_CODE = 48102
    private const val NOTIFICATION_CHANNEL_ID = "agclio_local_automations"
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val lock = Any()
    private val executionMutex = Mutex()
    private var recovered = false
    private var active: Pair<String, Job>? = null
    private val _tasks = MutableStateFlow<List<LocalAutomationTask>>(emptyList())
    val tasks = _tasks.asStateFlow()
    private val _runs = MutableStateFlow<List<LocalAutomationRun>>(emptyList())
    val runs = _runs.asStateFlow()
    private val _runningTaskId = MutableStateFlow<String?>(null)
    val runningTaskId = _runningTaskId.asStateFlow()
    private val _error = MutableStateFlow(false)
    val error = _error.asStateFlow()

    private fun edit(context: Context, transform: (AutomationLedger) -> AutomationLedger) = synchronized(lock) {
        val store = LocalAutomationStore(File(context.filesDir, "local_automations"))
        val before = store.load()
        val current = if (recovered) before else before.recover(System.currentTimeMillis())
        val state = transform(current)
        if (state != before) store.save(state)
        recovered = true
        _tasks.value = state.tasks
        _runs.value = state.runs
        arm(context, state.tasks)
    }

    private fun update(
        context: Context,
        done: () -> Unit = {},
        transform: (AutomationLedger) -> AutomationLedger
    ) {
        val app = context.applicationContext
        io.launch {
            try {
                _error.value = false
                edit(app, transform)
            } catch (e: Exception) {
                _error.value = true
                Log.w(TAG, "Schedule update failed: " + e.javaClass.simpleName)
            } finally { done() }
        }
    }

    fun wake(context: Context, done: () -> Unit) {
        val app = context.applicationContext
        try {
            checkNotNull(LocalAutomationHooks.wake).invoke(app, done)
        } catch (_: Exception) {
            initialize(app, done = done)
        }
    }

    fun initialize(context: Context, clockChanged: Boolean = false, done: () -> Unit = {}) {
        update(context, done) { state ->
            val now = System.currentTimeMillis()
            state.copy(tasks = state.tasks.map { task ->
                if (task.enabled && task.scheduleType == AutomationScheduleType.DAILY &&
                    (clockChanged || task.nextRunAtMs <= 0L)) {
                    task.copy(nextRunAtMs = computeNextRunAtMs(task, now))
                } else task
            })
        }
    }

    /** Only a freshly selected project can create a local inspection. Zero means manual only. */
    fun requestInspection(context: Context, scope: InspectionDraftScope, name: String, minutes: Int) {
        val app = context.applicationContext
        update(app, done = { if (minutes == 0) wake(app) {} }) { state ->
            require(scope == captureInspectionDraftScope(app, scope.guestProjectRoot, LOCAL_REVIEW))
            val previous = state.tasks.singleOrNull { it.matchesInspection(scope) }
            val saved = inspectionTask(scope, name, minutes, previous, System.currentTimeMillis())
            if (previous == null) state.copy(tasks = listOf(saved) + state.tasks) else state.replace(saved)
        }
    }

    fun upsertTask(context: Context, task: LocalAutomationTask, keepBinding: Boolean = false) {
        val app = context.applicationContext
        update(app) { state -> saveTask(app, state, task, keepBinding) }
    }

    /** Commits one reviewed task and returns its saved schedule before reporting success. */
    suspend fun createTask(
        context: Context,
        task: LocalAutomationTask,
        runtimeId: String,
        profile: String,
        runImmediately: Boolean
    ): LocalAutomationTask = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        require(task.revision == 0L && task.enabled)
        require(!runImmediately || task.scheduleType != AutomationScheduleType.ONCE)
        var saved: LocalAutomationTask? = null
        edit(app) { state ->
            val runtime = RuntimeEnvironments.current(app)
            require(runtime.id == runtimeId && AgentPersistentStorage.activeProfile(app) == profile)
            require(state.tasks.none { it.id == task.id })
            saveTask(
                app, state, task, keepBinding = false,
                runtime = runtime, profile = profile, runImmediately = runImmediately
            ).also { updated ->
                saved = updated.tasks.single { it.id == task.id }
            }
        }
        if (runImmediately) wake(app) {}
        checkNotNull(saved)
    }

    private fun saveTask(
        app: Context,
        state: AutomationLedger,
        task: LocalAutomationTask,
        keepBinding: Boolean,
        runtime: RuntimeEnvironment = RuntimeEnvironments.current(app),
        profile: String = AgentPersistentStorage.activeProfile(app),
        runImmediately: Boolean = false
    ): AutomationLedger {
        val old = state.tasks.singleOrNull { it.id == task.id }
        require(task.engine != AutomationEngine.INSPECTION && old?.engine != AutomationEngine.INSPECTION)
        require((old?.revision ?: 0L) == task.revision && old?.activeRun.orEmpty().isEmpty())
        val base = task.copy(
            revision = task.revision + 1,
            name = task.name.trim().ifEmpty { task.engine.displayName },
            prompt = task.prompt.trim().also { require(it.isNotEmpty()) },
            workingDir = task.workingDir.trim().ifEmpty { runtime.homePath },
            manualPending = runImmediately, consecutiveFailures = 0, pausedByCircuitBreaker = false
        )
        val binding = checkNotNull(binding(app, runtime, base, profile))
        // A timing-only edit must not silently adopt a different account or environment.
        require(!keepBinding || old?.binding == binding)
        val next = computeNextRunAtMs(base, System.currentTimeMillis())
        require(!base.enabled || next > 0L)
        val saved = base.copy(binding = binding, nextRunAtMs = next)
        return if (old == null) state.copy(tasks = listOf(saved) + state.tasks) else state.replace(saved)
    }

    fun toggleTask(context: Context, taskId: String, enabled: Boolean) {
        update(context) { state ->
            val task = state.tasks.single { it.id == taskId }
            require(task.activeRun.isEmpty())
            val base = task.copy(enabled = enabled, revision = task.revision + 1,
                manualPending = false, pausedByCircuitBreaker = false, consecutiveFailures = 0)
            val next = computeNextRunAtMs(base, System.currentTimeMillis())
            require(!enabled || next > 0L)
            state.replace(base.copy(nextRunAtMs = next))
        }
    }

    fun deleteTask(context: Context, taskId: String) {
        update(context) { state ->
            require(state.tasks.none { it.id == taskId && it.activeRun.isNotEmpty() })
            state.copy(tasks = state.tasks.filterNot { it.id == taskId })
        }
    }

    fun clearRuns(context: Context) = update(context) { it.copy(runs = emptyList()) }

    fun runNow(context: Context, taskId: String) {
        val app = context.applicationContext
        update(app, done = { wake(app) {} }) { state ->
            val task = state.tasks.single { it.id == taskId }
            require(task.activeRun.isEmpty())
            state.replace(task.copy(manualPending = true))
        }
    }

    fun stop(context: Context, taskId: String) {
        synchronized(lock) {
            active?.takeIf { it.first == taskId }?.let { it.second.cancel(); return }
        }
        update(context) { state ->
            val task = state.tasks.single { it.id == taskId }
            if (task.activeRun.isEmpty()) state.replace(task.copy(manualPending = false))
            else {
                active?.takeIf { it.first == taskId }?.second?.cancel()
                state
            }
        }
    }

    private fun arm(context: Context, tasks: List<LocalAutomationTask>) {
        val alarms = context.getSystemService(AlarmManager::class.java) ?: return
        val intent = Intent(context, LocalAutomationReceiver::class.java).setAction(ACTION_ALARM_TRIGGER)
        val mode = if (tasks.isEmpty()) PendingIntent.FLAG_NO_CREATE else PendingIntent.FLAG_UPDATE_CURRENT
        val pi = PendingIntent.getBroadcast(context, ALARM_REQUEST_CODE, intent,
            mode or PendingIntent.FLAG_IMMUTABLE) ?: return
        val now = System.currentTimeMillis()
        val first = tasks.asSequence().filter { it.activeRun.isEmpty() }
            .mapNotNull { if (it.manualPending) now else it.nextRunAtMs.takeIf { t -> it.enabled && t > 0L } }
            .minOrNull()
        try {
            if (first == null) return alarms.cancel(pi)
            val whenMs = maxOf(now + 1000L, first)
            if (alarms.canScheduleExactAlarms()) {
                try {
                    alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, whenMs, pi)
                    return
                } catch (_: SecurityException) { /* permission changed */ }
            }
            alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, whenMs, pi)
        } catch (e: RuntimeException) {
            Log.w(TAG, "Could not arm alarm: " + e.javaClass.simpleName)
            _error.value = true
        }
    }

    /** One invocation owns at most one bounded CLI. Android may stop a Worker at any time. */
    suspend fun drainOne(context: Context) = executionMutex.withLock {
        supervisorScope {
            val app = context.applicationContext
            val id = UUID.randomUUID().toString()
            val now = System.currentTimeMillis()
            var manual = false
            var claimed: LocalAutomationTask? = null
            val command = async(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                execute(app, checkNotNull(claimed), id, now, manual)
            }
            try {
                synchronized(lock) {
                    edit(app) { state ->
                        val task = state.tasks.filter { it.activeRun.isEmpty() && (it.manualPending ||
                            (it.enabled && it.nextRunAtMs in 1L..now)) }
                            .minByOrNull { if (it.manualPending) 0L else it.nextRunAtMs } ?: return@edit state
                        manual = task.manualPending && !(task.enabled && task.nextRunAtMs in 1L..now)
                        val next = state.claim(task, now, id)
                        claimed = next.tasks.singleOrNull { it.activeRun == id }
                        next
                    }
                    claimed?.let { active = it.id to command; _runningTaskId.value = it.id }
                }
                val task = claimed ?: return@supervisorScope
                val run = try {
                    command.await()
                } catch (e: CancellationException) {
                    val status = if (currentCoroutineContext()[Job]?.isActive == true)
                        AutomationRunStatus.CANCELLED else AutomationRunStatus.UNKNOWN
                    result(task, id, now, manual, status)
                } catch (_: Exception) {
                    result(task, id, now, manual, AutomationRunStatus.UNKNOWN)
                }
                try {
                    edit(app) { it.finish(run) }
                } catch (e: Exception) {
                    synchronized(lock) { recovered = false }
                    throw e
                }
                if (run.status != AutomationRunStatus.DEFERRED &&
                    (!task.notifyOnlyOnIssue || run.status != AutomationRunStatus.SUCCESS ||
                        (manual && task.engine == AutomationEngine.INSPECTION))) {
                    runCatching { notify(app, run) }
                }
            } finally {
                command.cancel()
                synchronized(lock) {
                    active = null
                    _runningTaskId.value = null
                }
            }
        }
    }

    private fun result(task: LocalAutomationTask, id: String, now: Long, manual: Boolean,
        status: AutomationRunStatus, exit: Int = -1, summary: String = ""): LocalAutomationRun {
        val end = System.currentTimeMillis()
        return LocalAutomationRun(id, task.id, task.name, task.engine, now, end,
            (end - now).coerceAtLeast(0), status, exit, summary.take(LocalAutomationStore.MAX_SUMMARY_CHARS), manual)
    }

    private suspend fun execute(app: Context, task: LocalAutomationTask, id: String, now: Long,
        manual: Boolean): LocalAutomationRun {
        if (!manual && ((task.requireWifi && !isOnWifi(app)) || (task.requireCharging && !isCharging(app)))) {
            return result(task, id, now, false, AutomationRunStatus.DEFERRED)
        }
        if (task.engine == AutomationEngine.INSPECTION) {
            val outcome = inspectProject(app, task)
            return result(task, id, now, manual, outcome.status, summary = outcome.summary)
        }
        val runtime = RuntimeEnvironments.current(app)
        val profile = AgentPersistentStorage.activeProfile(app)
        if (task.binding.isBlank() || task.binding != binding(app, runtime, task, profile)) {
            return result(task, id, now, manual, AutomationRunStatus.BLOCKED)
        }
        currentCoroutineContext().ensureActive()
        val started = System.nanoTime()
        val env = AgentPersistentStorage.guestAgentEnvironment(app, runtime, profile)
        val args = buildAutomationArgv(task.engine, task.prompt)
        // Scheduled dsh -p bypasses both the managed web daemon and ACP.
        val argv = if (task.engine == AutomationEngine.DSH) {
            val binary = RuntimeEnvironments.resolveManagedCli(runtime, "dsh")
                ?: runtime.resolveExecutable("dsh", task.workingDir, env)
            DshLocalRuntime.requireSupportedBinary(runtime, binary)
            listOf(binary) + args.drop(1)
        } else args
        val request = RuntimeLaunchRequest(
            argv, task.workingDir, env,
            redirectErrorStream = true, owner = RuntimeExecutionOwner(RuntimeExecutionRole.COMMAND)
        )
        val job = currentCoroutineContext()[Job]
        val handle = runtime.startOwned(app, request, beforeLaunch = {
            job?.ensureActive()
            check(AgentPersistentStorage.activeProfile(app) == profile &&
                task.binding == binding(app, runtime, task, profile))
        })
        val output = collectRuntimeCommand(handle, started, task.timeoutSeconds, trimOutput = true,
            maxOutputBytes = 2 * 1024 * 1024, outputTailChars = LocalAutomationStore.MAX_SUMMARY_CHARS) {}
        val status = when (output.exitCode) {
            0 -> AutomationRunStatus.SUCCESS
            124 -> AutomationRunStatus.TIMEOUT
            else -> AutomationRunStatus.FAILED
        }
        return result(task, id, now, manual, status, output.exitCode, output.output)
    }

    /** Fail closed on a missing or rotated credential file. Never store raw auth material. */
    private fun binding(app: Context, runtime: RuntimeEnvironment, task: LocalAutomationTask, profile: String): String? = runCatching {
        require(runtime.isInstalled && RuntimeEnvironments.independentDistro(runtime) != null)
        require(task.workingDir.startsWith("/") && java.nio.file.Paths.get(task.workingDir).normalize().toString() == task.workingDir)
        val dir = checkNotNull(RuntimeEnvironments.guestHostFile(app, runtime, task.workingDir)).canonicalFile
        require(dir.isDirectory)
        val stat = android.system.Os.stat(dir.path)
        require(!task.prompt.trimStart().startsWith("-"))
        val root = AgentPersistentStorage.hostProfileRoot(app, profile)
        val auth = when (task.engine) {
            AutomationEngine.INSPECTION -> error("Inspections have no CLI credentials")
            AutomationEngine.CODEX -> "codex/auth.json"
            AutomationEngine.CLAUDE -> "claude/.credentials.json"
            AutomationEngine.DSH -> "dsh/.credentials.yaml"
            AutomationEngine.OPENCODE -> "xdg/data/opencode/auth.json"
        }
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(listOf(runtime.id, profile, task.engine.id, task.workingDir, dir.path,
            stat.st_dev, stat.st_ino).joinToString("\u0000").toByteArray())
        run {
            val file = File(root, auth)
            require(file.isFile && file.canonicalFile == file && file.length() in 1L..1_048_576L)
            file.inputStream().use { input ->
                val buffer = ByteArray(8192)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    }.getOrNull()

    private fun isOnWifi(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    private fun isCharging(context: Context): Boolean {
        val batteryIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?: return false
        val status = batteryIntent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        return status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
    }


    @SuppressLint("MissingPermission")
    private fun notify(context: Context, run: LocalAutomationRun) {
        if (!LocalAutomationPermissions.check(context).notificationsEnabled) return
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val zh = context.resources.configuration.locales[0].language == "zh"
        val label = if (zh) "本机定时任务" else "Local automations"
        nm.createNotificationChannel(NotificationChannel(NOTIFICATION_CHANNEL_ID, label, NotificationManager.IMPORTANCE_DEFAULT))
        val status = when (run.status) {
            AutomationRunStatus.SUCCESS -> if (zh) "已完成" else "Completed"
            else -> if (zh) "请打开应用检查结果" else "Open the app to review the result"
        }
        val note = NotificationCompat.Builder(context, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_popup_sync)
            .setContentTitle(label).setContentText(status)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setAutoCancel(true).build()
        nm.notify("local-automation", run.taskId.hashCode(), note)
    }
}
