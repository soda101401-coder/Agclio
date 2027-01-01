package com.agclio.data.local

import com.agclio.data.preferences.AuthPreferences
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/** Application projection of native component operations for the selected environment. */
object LocalCliJobs {
    private val lock = ComponentTasks.lock
    @Volatile private var app: Context? = null
    private val _states = MutableStateFlow<Map<Pair<String, String>, JobState>>(emptyMap())
    private val jobs get() = _states.value
    fun hasActiveOperations(): Boolean = hasRunningCliOperations(jobs.values)
    val busy = _states.map { states -> hasRunningCliOperations(states.values) }.distinctUntilChanged()

    fun observe(context: Context) = combine(RuntimeEnvironments.observeCurrent(context), _states) { runtime, states ->
        states.filterKeys { it.first == runtime.id }.mapKeys { it.key.second }
    }

    fun observeJob(runtimeId: String, agent: String) = _states.map { it[runtimeId to agent] }.distinctUntilChanged()

    /** The application's selected environment, independent of running jobs. */
    fun selectedRuntimeId(): String? = app?.let { RuntimeEnvironments.current(it).id }

    data class JobState(
        val kind: String,
        val running: Boolean = true,
        val exitCode: Int? = null,
        val log: String = "",
        val downloadedBytes: Long? = null,
        val totalBytes: Long? = null,
        val extracting: Boolean = false,
        val activationPending: Boolean = false,
        val repositoryVersion: String? = null,
        val importedVersion: String? = null,
        val executionVerified: Boolean = false,
        val runtimeId: String? = null,
        val inventoryRevision: Long = 0L,
        val id: String = RustTerminalRuntime.newId()
    )

    data class AgyStatus(val installed: Boolean, val path: String, val version: String,
        val executionVerified: Boolean)

    fun initialize(context: Context) {
        val application=context.applicationContext;app=application
        if(!available(application))return
        LinuxTerminalRuntime.entries.forEach { ManagedCliStorage.schedulePending(application, it) }
        ComponentTasks.start("restore-cli-deployment-receipts", onStart = {}, onComplete = {}) {
            val before = synchronized(lock) { jobs }
            val result = ComponentTasks.execute(application, listOf("--deployment-jobs"), 15, trimOutput = true)
            check(result.exitCode == 0) { result.output }
            val rows = org.json.JSONObject(result.output).getJSONArray("jobs")
            synchronized(lock) {
                val current = jobs
                val restored = current.toMutableMap()
                for (i in 0 until rows.length()) {
                    val r = rows.getJSONObject(i)
                    val runtime = r.getString("runtimeId")
                    val tool = r.getString("tool")
                    val key = runtime to tool
                    if (tool !in SharedTools.cliToolIds) continue
                    val existing = current[key]
                    if (!canRestoreCliJob(before[key], existing, r.getString("id"), r.optBoolean("running"))) continue
                    fun text(k: String) = r.optString(k).takeUnless { r.isNull(k) || it.isBlank() }
                    val imported = r.optJSONObject("imported")
                    restored[key] = JobState(
                        kind = r.getString("action"),
                        running = r.optBoolean("running"),
                        exitCode = r.takeUnless { it.isNull("exitCode") }?.getInt("exitCode"),
                        log = r.optString("log"),
                        downloadedBytes = r.takeUnless { it.isNull("downloadedBytes") }?.getLong("downloadedBytes"),
                        totalBytes = r.takeUnless { it.isNull("totalBytes") }?.getLong("totalBytes"),
                        extracting = r.optBoolean("extracting"),
                        activationPending = r.optBoolean("activationPending"),
                        repositoryVersion = text("version"),
                        importedVersion = imported?.optString("version")?.takeIf { it.isNotBlank() },
                        executionVerified = r.optBoolean("executionVerified"),
                        runtimeId = runtime,
                        inventoryRevision = (existing?.inventoryRevision ?: 0) + 1,
                        id = r.getString("id"),
                    )
                }
                _states.value = restored
            }
        }
    }

    fun available(context: Context): Boolean =
        !AuthPreferences.isRemoteEndpoint() && SharedTools.supported(context)

    /** Returns the version actually installed in the currently selected runtime
     * environment (or "已安装" for user-installed binaries without a version marker).
     * Never reports another environment's or unimported App Repo release as installed. */
    fun installedVersion(context: Context, agent: String,
        runtimeId: String = RuntimeEnvironments.current(context).id): String? {
        if (agent !in SharedTools.cliToolIds || !available(context)) return null
        val target = SharedTools.installedEnvironment(context, runtimeId) ?: return null
        val envStatus = SharedTools.inspectEnvironmentCli(context, target, agent)
        if (!envStatus.installed || !envStatus.compatible) return null
        return envStatus.version ?: "已安装"
    }

    /** Only locally retained, publisher-verified releases are listed. No guessed download URLs. */
    suspend fun installedReleases(context: Context, agent: String): SharedToolInventory = withContext(Dispatchers.IO) {
        require(agent in SharedTools.cliToolIds && available(context))
        val runtime = RuntimeEnvironments.current(context)
        val target = SharedTools.installedEnvironment(context, runtime.id)
        val active = target?.let { SharedTools.inspectEnvironmentCli(context, it, agent) }
            ?.takeIf { it.installed && it.compatible }?.version
        SharedTools.cliInventory(context.applicationContext, agent).copy(active = active)
    }

    /** Import a retained version into the requested environment without rebinding sessions. */
    suspend fun selectInstalledVersion(context: Context, agent: String, version: String,
        origin: RuntimeEnvironmentIdentity) {
        val app = context.applicationContext
        require(agent in SharedTools.cliToolIds && available(app))
        val done = CompletableDeferred<Unit>()
        check(startTask(app, origin, agent, "select", version, done) != null) {
            "已有 CLI 组件任务正在进行"
        }
        done.await()
    }

    fun start(context: Context, agent: String, action: String,
        origin: RuntimeEnvironmentIdentity = RuntimeEnvironments.current(context).identity): JobState? {
        val app = context.applicationContext
        if (!available(app) || agent !in SharedTools.cliToolIds || action !in setOf("install", "update")) return null
        return startTask(app, origin, agent, action)
    }

    // All operations use the same completion path. Different Agents can download
    // concurrently; the native repository and existing environment preparation
    // gate own their respective writes.
    private fun startTask(context: Context, origin: RuntimeEnvironmentIdentity, agent: String,
        action: String, selectedVersion: String? = null, done: CompletableDeferred<Unit>? = null): JobState? {
        val key = origin.id to agent
        var initial = JobState(action, runtimeId = origin.id)
        val started = ComponentTasks.start(
            id = taskId(key),
            onStart = {
                val previous = jobs[key]
                initial = initial.copy(
                    inventoryRevision = previous?.inventoryRevision ?: 0L,
                    activationPending = previous?.activationPending == true)
                _states.value = jobs + (key to initial)
            },
            onComplete = { failure ->
                val code = when (failure) {
                    null -> 0
                    is CancellationException -> 130
                    is ComponentTasks.CommandFailed -> failure.exitCode
                    else -> 1
                }
                if (failure != null) append(key, if (failure is CancellationException) "Cancelled"
                    else failure.message ?: "CLI operation failed")
                finish(key, code)
                if (failure == null) done?.complete(Unit) else done?.completeExceptionally(failure)
            }
        ) { runJob(context, origin, agent, action, selectedVersion, initial.id) }
        return initial.takeIf { started }
    }

    private fun taskId(key: Pair<String, String>) = ComponentTasks.cliTaskId(key.first, key.second)

    fun cancel(runtimeId: String, agent: String): Boolean =
        ComponentTasks.cancel(taskId(runtimeId to agent))

    fun start(agent: String, action: String): JobState? = app?.let { start(it, agent, action) }

    fun agyStatus(): AgyStatus {
        val context = checkNotNull(app) { "本地组件管理器不可用" }
        val runtime = RuntimeEnvironments.current(context)
        val envStatus = SharedTools.installedEnvironment(context, runtime.id)
            ?.let { SharedTools.inspectEnvironmentCli(context, it, "agy") }
        val path = envStatus?.takeIf { it.installed && it.compatible }?.path ?: if (runtime.isInstalled) runCatching {
            when (runtime) {
                is RuntimeEnvironment.Termux -> RustAgyHubRuntime.executable(
                    runtime, RustAgyHubRuntime.cliName(context, runtime)).absolutePath
                is RuntimeEnvironment.IndependentLinux ->
                    runtime.resolveExecutable(RustAgyHubRuntime.cliName(context, runtime), runtime.homePath)
                else -> null
            }
        }.getOrNull() else null
        val installedVersion = envStatus?.takeIf { it.installed && it.compatible }?.version
        val hub = LocalServerManager.agyHubPreviewStatus.value.takeIf { it.runtimeId == runtime.id }
        val verified = hub != null && hub.phase == LocalServerManager.AgyHubPreviewPhase.READY &&
            LocalServerManager.currentAgyHubRpcBinding() != null &&
            hub.cliPath == path && hub.componentVersion == installedVersion
        return AgyStatus(path != null, path.orEmpty(), installedVersion.orEmpty(), verified)
    }

    private fun append(key: Pair<String, String>, text: String) = synchronized(lock) {
        val job = jobs.getValue(key)
        val dl = ComponentTasks.downloadProgress(text)
        _states.value = jobs + (key to when {
            dl != null -> job.copy(
                downloadedBytes = dl.downloadedBytes,
                totalBytes = dl.totalBytes,
                extracting = false
            )
            text.contains("extracting", ignoreCase = true) -> job.copy(
                extracting = true,
                log = (job.log + text + "\n").takeLast(64 * 1024)
            )
            else -> job.copy(log = (job.log + text + "\n").takeLast(64 * 1024))
        })
    }

    private fun finish(key: Pair<String, String>, code: Int) = synchronized(lock) {
        val job = jobs.getValue(key)
        _states.value = jobs + (key to job.copy(running = false, exitCode = code,
            inventoryRevision = job.inventoryRevision + 1))
    }

    fun markAgyActivationApplied(runtimeId:String){
        val key=runtimeId to "agy";val state=synchronized(lock){jobs[key]?.takeIf{!it.running&&it.activationPending}}?:return
        val context=app?:return;val request=org.json.JSONObject().put("runtimeId",runtimeId).put("tool","agy").put("operationId",state.id).put("activationApplied",true)
        ComponentTasks.start("agy-activation-receipt:${state.id}",onStart={},onComplete={}){
            val result=ComponentTasks.execute(context,listOf("--deployment-attest-json=$request"),15,trimOutput=true)
            check(result.exitCode==0){result.output}
            synchronized(lock){jobs[key]?.takeIf{it.id==state.id}?.let{_states.value=jobs+(key to it.copy(activationPending=false))}}
            if (state.kind == "update" && state.executionVerified) {
                val target = SharedTools.installedEnvironment(context, runtimeId)
                val runtime = RuntimeEnvironments.byId(context, runtimeId)
                if (target?.distro != null && runtime?.isInstalled == true) {
                    RuntimeEnvironments.withUse(runtime) {
                        val tool = SharedTools.inspectEnvironmentCli(context, target, "agy")
                        if (tool.version == state.importedVersion && tool.path != null) {
                            ManagedCliStorage.queueVerifiedUpdate(context, target.distro, "agy", tool.path)
                        }
                    }
                }
            }
        }
    }

    private fun requireRuntime(context: Context, origin: RuntimeEnvironmentIdentity): RuntimeEnvironment {
        val runtime = RuntimeEnvironments.byId(context, origin.id)
        check(runtime != null && runtime.identity == origin && runtime.isInstalled) {
            "目标运行环境不存在：${origin.id}"
        }
        return runtime
    }

    private fun requireTarget(context: Context, origin: RuntimeEnvironmentIdentity): SharedTools.EnvironmentTarget {
        return checkNotNull(SharedTools.installedEnvironment(context, origin.id)) {
            "目标运行环境不支持 CLI 导入：${origin.id}"
        }
    }

    private suspend fun runJob(context: Context, origin: RuntimeEnvironmentIdentity, agent: String,
        action: String, selectedVersion: String?, executionId: String) {
        val key = origin.id to agent
        val runtime = requireRuntime(context, origin)
        RuntimeEnvironments.withUse(runtime) {
            val target = requireTarget(context, origin)
            fun repositoryVersion(version: String) = synchronized(lock) {
                _states.value = jobs + (key to jobs.getValue(key).copy(repositoryVersion = version))
            }
            val imported = SharedTools.deployCli(context, agent, target, selectedVersion,
                action = action, targetRuntime = runtime, verifyExecution = true,
                executionId = executionId,
                onVersion = ::repositoryVersion, onOutput = { append(key, it) },
                onImported = { outcome ->
                    append(key, outcome.message)
                    synchronized(lock) {
                        val job = jobs.getValue(key)
                        _states.value = jobs + (key to job.copy(
                            repositoryVersion = outcome.version, importedVersion = outcome.version,
                            activationPending = job.activationPending || (agent == "agy" && outcome.activated)))
                    }
                })
            check(imported.success) { imported.message }
            synchronized(lock) {
                _states.value = jobs + (key to jobs.getValue(key).copy(executionVerified = imported.executionVerified))
            }
            if (imported.executionVerified) append(key, "$agent --version executed successfully in ${target.title}.")
        }
    }
}


/** A restore may fill an empty slot or refresh its unchanged, terminal owner.
 * It must never replace a newer operation or move a completed task back to running. */
internal fun canRestoreCliJob(before: LocalCliJobs.JobState?, current: LocalCliJobs.JobState?,
    receiptId: String, receiptRunning: Boolean): Boolean =
    before == current && (current == null ||
        (!current.running && !receiptRunning && current.id == receiptId))

// Pending activation is a persisted user choice, not ongoing I/O or process work.
// Actual activation is accounted for independently by ComponentTasks.
internal fun hasRunningCliOperations(states: Collection<LocalCliJobs.JobState>): Boolean =
    states.any { it.running }
