package ai.antigem.data.local

import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map

/** Application projection of native component operations for the selected environment. */
object LocalCliJobs {
    private val lock = ComponentTasks.lock
    @Volatile private var app: Context? = null
    private val _states = MutableStateFlow<Map<Pair<String, String>, JobState>>(emptyMap())
    private val jobs get() = _states.value
    private val supportedAgents = setOf("claude", "codex", "opencode", "agy")

    fun observe(context: Context) = combine(RuntimeEnvironments.observeCurrent(context), _states) { runtime, states ->
        states.filterKeys { it.first == runtime.id }.mapKeys { it.key.second }
    }

    fun observeJob(runtimeId: String, agent: String) = _states.map { it[runtimeId to agent] }

    fun currentJob(context: Context, agent: String): JobState? =
        jobs[RuntimeEnvironments.current(context).id to agent]

    /** The application's selected environment, independent of running jobs. */
    fun selectedRuntimeId(): String? = app?.let { RuntimeEnvironments.current(it).id }

    data class JobState(
        val kind: String,
        val running: Boolean = true,
        val exitCode: Int? = null,
        val log: String = "",
        val downloadedBytes: Long? = null,
        val activationPending: Boolean = false,
        val repositoryVersion: String? = null,
        val importedVersion: String? = null,
        val executionVerified: Boolean = false,
        val runtimeId: String? = null,
        val inventoryRevision: Long = 0L,
        val id: String = java.util.UUID.randomUUID().toString()
    )

    data class AgyStatus(val installed: Boolean, val path: String, val version: String,
        val executionVerified: Boolean, val job: JobState?)

    fun initialize(context: Context) { app = context.applicationContext }

    fun available(context: Context): Boolean =
        !AuthPreferences.isRemoteEndpoint() && SharedTools.supported(context)

    /** Returns the version actually installed in the currently selected runtime
     * environment (or "已安装" for user-installed binaries without a version marker).
     * Never reports another environment's or unimported App Repo release as installed. */
    fun installedVersion(context: Context, agent: String): String? {
        if (agent !in supportedAgents || !available(context)) return null
        val envStatus = SharedTools.inspectCurrentEnvironmentCli(context, agent) ?: return null
        if (!envStatus.installed || !envStatus.compatible) return null
        return envStatus.version ?: "已安装"
    }

    /** Only locally retained, publisher-verified releases are listed. No guessed download URLs. */
    suspend fun installedReleases(context: Context, agent: String): SharedToolInventory {
        require(agent in supportedAgents && available(context))
        val runtime = RuntimeEnvironments.current(context)
        val target = SharedTools.installedEnvironment(context, runtime.id)
        val active = target?.let { SharedTools.inspectEnvironmentCli(context, it, agent) }
            ?.takeIf { it.installed && it.compatible }?.version
        return SharedTools.cliInventory(context.applicationContext, agent).copy(active = active)
    }

    /** Import a retained version into the requested environment without rebinding sessions. */
    suspend fun selectInstalledVersion(context: Context, agent: String, version: String,
        origin: RuntimeEnvironmentIdentity) {
        val app = context.applicationContext
        require(agent in supportedAgents && available(app))
        val done = CompletableDeferred<Unit>()
        check(startTask(app, origin, agent, "select", version, done) != null) {
            "已有 CLI 组件任务正在进行"
        }
        done.await()
    }

    fun start(context: Context, agent: String, action: String,
        origin: RuntimeEnvironmentIdentity = RuntimeEnvironments.current(context).identity): JobState? {
        val app = context.applicationContext
        if (!available(app) || agent !in supportedAgents || action !in setOf("install", "update")) return null
        return startTask(app, origin, agent, action)
    }

    // All operations use the same completion path. Different Agents can download
    // concurrently; the native repository and existing environment preparation
    // gate own their respective writes.
    private fun startTask(context: Context, origin: RuntimeEnvironmentIdentity, agent: String,
        action: String, selectedVersion: String? = null, done: CompletableDeferred<Unit>? = null): JobState? {
        val key = origin.id to agent
        val initial = JobState(action, runtimeId = origin.id)
        val started = ComponentTasks.start(
            id = taskId(key),
            onStart = {
                _states.value = jobs + (key to initial.copy(inventoryRevision = jobs[key]?.inventoryRevision ?: 0L))
            },
            onComplete = { failure ->
                val code = when (failure) {
                    null -> 0
                    is CancellationException -> 130
                    else -> 1
                }
                if (failure != null) append(key, if (code == 130) "Cancelled"
                    else failure.message ?: "CLI operation failed")
                finish(key, code, activationPending = agent == "agy" && code == 0)
                if (failure == null) done?.complete(Unit) else done?.completeExceptionally(failure)
            }
        ) { runJob(context, origin, agent, action, selectedVersion) }
        return initial.takeIf { started }
    }

    private fun taskId(key: Pair<String, String>) = "cli:${key.first}:${key.second}"

    fun cancel(runtimeId: String, agent: String): Boolean = synchronized(lock) {
        val key = runtimeId to agent
        if (jobs[key]?.running != true) return@synchronized false
        ComponentTasks.cancel(taskId(key))
    }

    fun startAgy(action: String): JobState? = app?.let { start(it, "agy", action) }

    fun agyStatus(): AgyStatus {
        val context = checkNotNull(app) { "本地组件管理器不可用" }
        val runtime = RuntimeEnvironments.current(context)
        val job = jobs[runtime.id to "agy"]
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
        return AgyStatus(path != null, path.orEmpty(), installedVersion.orEmpty(), verified, job)
    }

    private fun append(key: Pair<String, String>, text: String) = synchronized(lock) {
        val job = jobs.getValue(key)
        val bytes = ComponentTasks.downloadedBytes(text)
        _states.value = jobs + (key to if (bytes != null) job.copy(downloadedBytes = bytes)
            else job.copy(log = (job.log + text + "\n").takeLast(64 * 1024)))
    }

    private fun finish(key: Pair<String, String>, code: Int, activationPending: Boolean = false) = synchronized(lock) {
        val job = jobs.getValue(key)
        _states.value = jobs + (key to job.copy(running = false, exitCode = code,
            activationPending = activationPending, inventoryRevision = job.inventoryRevision + 1))
    }

    fun markAgyActivationApplied(runtimeId: String) = synchronized(lock) {
        val key = runtimeId to "agy"
        jobs[key]?.takeIf { !it.running && it.activationPending }?.let {
            _states.value = jobs + (key to it.copy(activationPending = false))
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
        action: String, selectedVersion: String?) {
        val key = origin.id to agent
        val runtime = requireRuntime(context, origin)
        RuntimeEnvironments.withUse(runtime) {
            val target = requireTarget(context, origin)
            fun repositoryVersion(version: String) = synchronized(lock) {
                _states.value = jobs + (key to jobs.getValue(key).copy(repositoryVersion = version))
            }
            val imported = if (target.distro != null) {
                SharedTools.deployGuestCli(context, agent, target, selectedVersion,
                    reuseInstalled = action == "install", onVersion = ::repositoryVersion,
                    onOutput = { append(key, it) })
            } else {
                // Android owns the installation of its optional glibc loader.
                val release = if (selectedVersion == null) {
                    SharedTools.installPortableCli(context, agent, target, reuseInstalled = action == "install") {
                        append(key, it)
                    }
                } else null
                val version = selectedVersion ?: checkNotNull(release).first.name
                repositoryVersion(version)
                SharedTools.importCliToEnvironment(context, agent, target, requestedVersion = version,
                    force = action != "install", preparedRelease = release)
            }
            append(key, imported.message)
            check(imported.success) { imported.message }
            synchronized(lock) {
                _states.value = jobs + (key to jobs.getValue(key).copy(
                    repositoryVersion = imported.version, importedVersion = imported.version))
            }
            val path = checkNotNull(imported.executablePath) { "CLI 未返回已安装的执行文件" }
            val result = runtime.executeArgv(listOf(path, "--version"), timeoutSeconds = 30)
            check(result.exitCode == 0) { "$agent 实际执行失败：${result.output.takeLast(2048)}" }
            synchronized(lock) {
                _states.value = jobs + (key to jobs.getValue(key).copy(executionVerified = true))
            }
            append(key, "$agent --version executed successfully in ${target.title}.")
        }
    }
}
