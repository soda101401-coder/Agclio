package ai.antigem.data.local

import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject

/**
 * Local install/update jobs are app-owned, not tied to a Go Bridge generation
 * or guest HOME. Keep the established job response contract at the app boundary
 * so existing Agent settings can poll while the bridge is being rebound.
 */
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
        val inventoryRevision: Long = 0L
    ) {
        fun json() = JSONObject().put("kind", kind).put("running", running)
            .put("exit_code", exitCode ?: JSONObject.NULL).put("log", log)
            .put("downloaded_bytes", downloadedBytes ?: JSONObject.NULL)
            .put("activation_pending", activationPending)
            .put("repository_version", repositoryVersion ?: JSONObject.NULL)
            .put("imported_version", importedVersion ?: JSONObject.NULL)
            .put("execution_verified", executionVerified)
            .put("runtime_id", runtimeId ?: JSONObject.NULL)
    }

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
        val target = SharedTools.installedEnvironments(context).firstOrNull { it.id == runtime.id }
        val active = target?.let { SharedTools.inspectEnvironmentCli(context, it, agent) }
            ?.takeIf { it.installed && it.compatible }?.version
        return SharedTools.cliInventory(context.applicationContext, agent).copy(active = active)
    }

    /** Caller owns the Agent's idle-session gate. Serialize with install/update jobs. */
    suspend fun selectInstalledVersion(context: Context, agent: String, version: String) {
        val app = context.applicationContext
        require(agent in supportedAgents && available(app))
        val origin = RuntimeEnvironments.current(app).identity
        val key = origin.id to agent
        val done = CompletableDeferred<Unit>()
        var operationFailure: Exception? = null
        check(ComponentTasks.start(
            id = taskId(key), exclusiveGroup = "agent-cli:${origin.id}",
            onStart = {
                _states.value = jobs + (key to JobState("select", runtimeId = origin.id,
                    inventoryRevision = jobs[key]?.inventoryRevision ?: 0L))
            },
            onComplete = { failure ->
                val error = failure ?: operationFailure
                finish(key, if (error == null) 0 else if (error is CancellationException) 130 else 1)
                if (error == null) done.complete(Unit) else done.completeExceptionally(error)
            }
        ) {
            try {
                val envTarget = requireTarget(app, origin)
                val outcome = SharedTools.importCliToEnvironment(app, agent, envTarget, requestedVersion = version, force = true)
                check(outcome.success) { outcome.message }
                verifyExecution(app, origin, agent, version)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                operationFailure = failure
            }
        }) { "已有 CLI 组件任务正在进行" }
        done.await()
    }

    /** One app-owned task entry for native UI and the established HTTP compatibility contract. */
    fun start(context: Context, agent: String, action: String,
        origin: RuntimeEnvironmentIdentity = RuntimeEnvironments.current(context).identity): JobState? {
        val app = context.applicationContext
        if (!available(app) || agent !in supportedAgents || action !in setOf("install", "update")) return null
        val key = origin.id to agent
        val initial = JobState(action, runtimeId = origin.id)
        val started = ComponentTasks.start(
            id = taskId(key), exclusiveGroup = "agent-cli:${origin.id}",
            onStart = { _states.value = jobs + (key to initial.copy(inventoryRevision = jobs[key]?.inventoryRevision ?: 0L)) },
            onComplete = { failure ->
                if (jobs[key]?.running == true) {
                    append(key, if (failure is CancellationException) "Cancelled" else "CLI operation ended unexpectedly")
                    finish(key, if (failure is CancellationException) 130 else 1)
                }
            }
        ) { runJob(app, origin, agent, action) }
        return initial.takeIf { started }
    }

    private fun taskId(key: Pair<String, String>) = "cli:${key.first}:${key.second}"

    fun cancel(runtimeId: String, agent: String): Boolean = synchronized(lock) {
        val key = runtimeId to agent
        if (jobs[key]?.running != true) return@synchronized false
        ComponentTasks.cancel(taskId(key))
    }

    private fun response(request: Request, data: JSONObject): Response = Response.Builder()
        .request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
        .body(data.toString().toResponseBody("application/json".toMediaType())).build()

    /** Only exact local management endpoints. Remote requests keep the server protocol. */
    fun handle(request: Request): Response? {
        val context = app ?: return null
        if (AuthPreferences.isRemoteEndpoint()) return null
        val configured = AuthPreferences.currentBridgeHttpUrl.toHttpUrlOrNull() ?: return null
        if (request.url.scheme != configured.scheme || request.url.host != configured.host ||
            request.url.port != configured.port || request.url.encodedQuery != null) return null
        val path = request.url.pathSegments
        if (path.size !in 3..4 || path[0] != "api" || path[2] != "cli" || path[1] !in supportedAgents) return null
        val agent = path[1]
        val action = path.getOrNull(3)
        if (action == null) {
            if (agent != "agy" || request.method != "GET") return null
            return response(request, agyStatus(context))
        }
        val recognized = (request.method == "GET" && action == "job") ||
            (request.method == "POST" && action in setOf("install", "update", "cancel"))
        if (!recognized) return null
        if (!available(context)) return response(request, JSONObject().put("success", false)
            .put("error", "本地组件管理器不可用，请检查运行环境。"))
        if (request.method == "GET" && action == "job") {
            val job = currentJob(context, agent)
            return response(request, JSONObject().put("success", true).put("job", job?.json() ?: JSONObject.NULL))
        }
        if (request.method == "POST" && action == "cancel") {
            return response(request, JSONObject().put("success", cancel(RuntimeEnvironments.current(context).id, agent)))
        }
        if (request.method != "POST" || action !in setOf("install", "update")) return null

        val initial = start(context, agent, action)
            ?: return response(request, JSONObject().put("success", false).put("error", "CLI install/update already running"))
        return response(request, JSONObject().put("success", true).put("managed_by", "app").put("job", initial.json()))
    }

    private fun agyStatus(context: Context): JSONObject {
        val runtime = RuntimeEnvironments.current(context)
        val repoVersion = SharedTools.portableCliVersion(context, "agy")
        val configured = SharedTools.configuredCliVersion(context, "agy")
        val job = jobs[runtime.id to "agy"]
        val envStatus = SharedTools.installedEnvironments(context).firstOrNull { it.id == runtime.id }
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
        return JSONObject().put("success", true).put("managed_by", "app")
            .put("component_selected", configured ?: JSONObject.NULL)
            .put("component_installed", repoVersion != null)
            .put("installed", path != null)
            .put("deployed", path != null)
            .put("execution_verified", verified)
            .put("runtime_id", runtime.identity.id)
            .put("version", installedVersion.orEmpty()).put("path", path.orEmpty())
            .put("repository_version", repoVersion ?: JSONObject.NULL)
            .put("running_version", hub?.componentVersion ?: JSONObject.NULL)
            .put("job", job?.json() ?: JSONObject.NULL)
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

    private fun requireTarget(context: Context, origin: RuntimeEnvironmentIdentity): SharedTools.EnvironmentTarget {
        val runtime = RuntimeEnvironments.byId(context, origin.id)
        check(runtime != null && runtime.identity == origin && runtime.isInstalled) {
            "目标运行环境不存在：${origin.id}"
        }
        return checkNotNull(SharedTools.installedEnvironments(context).firstOrNull { it.id == origin.id }) {
            "目标运行环境不支持 CLI 导入：${origin.id}"
        }
    }

    private suspend fun verifyExecution(
        context: Context, origin: RuntimeEnvironmentIdentity, agent: String, expectedVersion: String
    ) {
        val bound = checkNotNull(RuntimeEnvironments.byId(context, origin.id)) { "目标运行环境已失效" }
        check(bound.identity == origin && bound.isInstalled) { "目标运行环境已失效" }
        val runtime = bound
        check(runtime.supportsStdio) { "目标运行环境不支持受监管执行" }
        val installed = SharedTools.inspectEnvironmentCli(context, requireTarget(context, origin), agent)
        val path = installed.path
        check(installed.installed && installed.compatible && !path.isNullOrBlank() &&
            installed.version == expectedVersion) { "导入后未找到预期版本的兼容 CLI" }
        val result = runtime.executeArgv(listOf(path, "--version"), timeoutSeconds = 30)
        check(result.exitCode == 0) {
            "$agent 实际执行失败：${result.output.takeLast(2048)}"
        }
        val shell = if (runtime is RuntimeEnvironment.Termux)
            java.io.File(LocalEnvironmentManager.getBinDir(context), "bash").absolutePath else "/bin/sh"
        // Exercise the normal terminal PATH as well as the pinned supervisor executable.
        val expectedAlias = "${runtime.homePath}/.local/bin/$agent"
        val checkAlias = "test \"${'$'}(command -v \"${'$'}1\")\" = \"${'$'}2\" || exit 126; exec \"${'$'}1\" --version"
        val terminal = runtime.executeArgv(listOf(shell, "-c", checkAlias, "sh", agent, expectedAlias),
            timeoutSeconds = 30)
        check(terminal.exitCode == 0) { "$agent 终端执行失败：${terminal.output.takeLast(2048)}" }
    }

    private suspend fun runJob(context: Context, origin: RuntimeEnvironmentIdentity, agent: String, action: String) {
        val key = origin.id to agent
        try {
            val downloadTarget = requireTarget(context, origin)
            val v = SharedTools.installPortableCli(context, agent, downloadTarget, reuseInstalled = action == "install") { line ->
                append(key, line)
            }
            synchronized(lock) {
                _states.value = jobs + (key to jobs.getValue(key).copy(repositoryVersion = v))
            }
            append(key, "CLI $v saved in the app software repository.")
            // Recheck after download: the originating environment may have been removed.
            val envTarget = requireTarget(context, origin)
            val imported = SharedTools.importCliToEnvironment(context, agent, envTarget, requestedVersion = v, force = action == "update")
            append(key, imported.message)
            check(imported.success) { imported.message }
            synchronized(lock) {
                _states.value = jobs + (key to jobs.getValue(key).copy(importedVersion = imported.version ?: v))
            }
            verifyExecution(context, origin, agent, v)
            synchronized(lock) {
                _states.value = jobs + (key to jobs.getValue(key).copy(executionVerified = true))
            }
            append(key, "$agent --version executed successfully in ${envTarget.title}.")
            finish(key, 0, activationPending = agent == "agy")
        } catch (cancelled: CancellationException) {
            append(key, "Cancelled")
            finish(key, 130)
            throw cancelled
        } catch (failure: Exception) {
            append(key, failure.message ?: "CLI operation failed")
            finish(key, 1)
        }
    }
}
