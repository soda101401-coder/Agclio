package ai.antigem.data.local

import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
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
    private val _states = MutableStateFlow<Map<String, JobState>>(emptyMap())
    val states = _states.asStateFlow()
    private val jobs get() = _states.value
    private val supportedAgents = setOf("claude", "codex", "opencode", "agy")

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
        val runtimeId: String? = null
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
        return SharedTools.cliInventory(context.applicationContext, agent)
    }

    /** Caller owns the Agent's idle-session gate. Serialize with install/update jobs. */
    suspend fun selectInstalledVersion(context: Context, agent: String, version: String) {
        val app = context.applicationContext
        require(agent in supportedAgents && available(app))
        val origin = RuntimeEnvironments.current(app).identity
        val done = CompletableDeferred<Unit>()
        var operationFailure: Exception? = null
        check(ComponentTasks.start(
            id = agent, exclusiveGroup = "agent-cli", onStart = {},
            onComplete = { failure ->
                val error = failure ?: operationFailure
                if (error == null) done.complete(Unit) else done.completeExceptionally(error)
            }
        ) {
            try {
                val envTarget = requireTarget(app, origin)
                SharedTools.selectPortableCli(app, agent, version)
                val outcome = SharedTools.importCliToEnvironment(app, agent, envTarget, requestedVersion = version, force = true)
                check(outcome.success) { outcome.message }
                verifyExecution(app, origin, envTarget, agent, version)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                operationFailure = failure
            }
        }) { "已有 CLI 组件任务正在进行" }
        done.await()
    }

    /** One app-owned task entry for native UI and the established HTTP compatibility contract. */
    fun start(context: Context, agent: String, action: String): JobState? {
        val app = context.applicationContext
        if (!available(app) || agent !in supportedAgents || action !in setOf("install", "update")) return null
        val origin = RuntimeEnvironments.current(app).identity
        val initial = JobState(action, runtimeId = origin.id)
        val started = ComponentTasks.start(
            id = agent, exclusiveGroup = "agent-cli",
            onStart = { _states.value = jobs + (agent to initial) },
            onComplete = { failure ->
                if (jobs[agent]?.running == true) {
                    append(agent, if (failure is CancellationException) "Cancelled" else "CLI operation ended unexpectedly")
                    finish(agent, if (failure is CancellationException) 130 else 1)
                }
            }
        ) { runJob(app, origin, agent, action) }
        return initial.takeIf { started }
    }

    fun cancel(agent: String): Boolean = synchronized(lock) {
        if (jobs[agent]?.running != true) return@synchronized false
        ComponentTasks.cancel(agent)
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
            val job = synchronized(lock) { jobs[agent] }
            return response(request, JSONObject().put("success", true).put("job", job?.json() ?: JSONObject.NULL))
        }
        if (request.method == "POST" && action == "cancel") {
            return response(request, JSONObject().put("success", cancel(agent)))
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
        val job = synchronized(lock) { jobs["agy"] }
        val envStatus = SharedTools.inspectCurrentEnvironmentCli(context, "agy")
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
        val hub = LocalServerManager.agyHubPreviewStatus.value
        val verified = hub.phase == LocalServerManager.AgyHubPreviewPhase.READY &&
            LocalServerManager.currentAgyHubRpcBinding() != null &&
            hub.runtimeId == runtime.identity.id &&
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
            .put("running_version", hub.componentVersion ?: JSONObject.NULL)
            .put("job", job?.json() ?: JSONObject.NULL)
    }

    private fun append(agent: String, text: String) = synchronized(lock) {
        val job = jobs.getValue(agent)
        val bytes = ComponentTasks.downloadedBytes(text)
        _states.value = jobs + (agent to if (bytes != null) job.copy(downloadedBytes = bytes)
            else job.copy(log = (job.log + text + "\n").takeLast(64 * 1024)))
    }

    private fun finish(agent: String, code: Int, activationPending: Boolean = false) = synchronized(lock) {
        _states.value = jobs + (agent to jobs.getValue(agent).copy(running = false, exitCode = code,
            activationPending = activationPending))
    }

    fun markAgyActivationApplied() = synchronized(lock) {
        jobs["agy"]?.takeIf { !it.running && it.activationPending }?.let {
            _states.value = jobs + ("agy" to it.copy(activationPending = false))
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
        context: Context, origin: RuntimeEnvironmentIdentity, target: SharedTools.EnvironmentTarget, agent: String,
        expectedVersion: String
    ) {
        val bound = checkNotNull(RuntimeEnvironments.byId(context, origin.id)) { "目标运行环境已失效" }
        check(bound.identity == origin && bound.isInstalled) { "目标运行环境已失效" }
        val runtime = RuntimeEnvironments.requireRustStdio(bound)
        check(runtime.supportsStdio) { "目标运行环境不支持受监管执行" }
        val installed = SharedTools.inspectEnvironmentCli(context, target, agent)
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
        try {
            requireTarget(context, origin)
            val v = SharedTools.installPortableCli(context, agent, reuseInstalled = action == "install") { line ->
                append(agent, line)
            }
            synchronized(lock) {
                _states.value = jobs + (agent to jobs.getValue(agent).copy(repositoryVersion = v))
            }
            append(agent, "CLI $v saved in the app software repository.")
            // Recheck after download: the originating environment may have been removed.
            val envTarget = requireTarget(context, origin)
            val imported = SharedTools.importCliToEnvironment(context, agent, envTarget, requestedVersion = v, force = action == "update")
            append(agent, imported.message)
            check(imported.success) { imported.message }
            synchronized(lock) {
                _states.value = jobs + (agent to jobs.getValue(agent).copy(importedVersion = imported.version ?: v))
            }
            verifyExecution(context, origin, envTarget, agent, v)
            synchronized(lock) {
                _states.value = jobs + (agent to jobs.getValue(agent).copy(executionVerified = true))
            }
            append(agent, "$agent --version executed successfully in ${envTarget.title}.")
            if (agent != "agy") finish(agent, 0)
        } catch (cancelled: CancellationException) {
            append(agent, "Cancelled")
            finish(agent, 130)
            throw cancelled
        } catch (failure: Exception) {
            append(agent, failure.message ?: "CLI operation failed")
            finish(agent, 1)
            return
        }

        if (agent == "agy") {
            // Keep the job active until the activation attempt ends so the
            // settings observer cannot reconnect an old session mid-switch.
            var pending = true
            try {
                if (!AuthPreferences.isRemoteEndpoint() && RuntimeEnvironments.current(context).identity == origin &&
                    RuntimeEnvironments.supportsManagedAgy(context, RuntimeEnvironments.current(context))) {
                    RuntimeBridgeHooks.applyAgyRelease(context, origin, action == "install")
                    pending = false
                }
            } catch (cancelled: CancellationException) {
                append(agent, "Cancelled")
                finish(agent, 130, activationPending = true)
                throw cancelled
            } catch (failure: Exception) {
                append(agent, "AGY release saved; apply when idle: " + (failure.message ?: "runtime unavailable"))
            }
            finish(agent, 0, activationPending = pending)
            return
        }

    }
}
}(command -v \"${'
            timeoutSeconds = 30)
        check(terminal.exitCode == 0) { "$agent 终端执行失败：${terminal.output.takeLast(2048)}" }}1\" --version", "sh", agent),
            timeoutSeconds = 30)
        check(terminal.exitCode == 0) { "$agent 终端执行失败：${terminal.output.takeLast(2048)}" }
    }

    private suspend fun runJob(context: Context, origin: RuntimeEnvironmentIdentity, agent: String, action: String) {
        try {
            requireTarget(context, origin)
            val v = SharedTools.installPortableCli(context, agent, reuseInstalled = action == "install") { line ->
                append(agent, line)
            }
            synchronized(lock) {
                _states.value = jobs + (agent to jobs.getValue(agent).copy(repositoryVersion = v))
            }
            append(agent, "CLI $v saved in the app software repository.")
            // Recheck after download: the originating environment may have been removed.
            val envTarget = requireTarget(context, origin)
            val imported = SharedTools.importCliToEnvironment(context, agent, envTarget, requestedVersion = v, force = action == "update")
            append(agent, imported.message)
            check(imported.success) { imported.message }
            synchronized(lock) {
                _states.value = jobs + (agent to jobs.getValue(agent).copy(importedVersion = imported.version ?: v))
            }
            verifyExecution(context, origin, envTarget, agent)
            synchronized(lock) {
                _states.value = jobs + (agent to jobs.getValue(agent).copy(executionVerified = true))
            }
            append(agent, "$agent --version executed successfully in ${envTarget.title}.")
            if (agent != "agy") finish(agent, 0)
        } catch (cancelled: CancellationException) {
            append(agent, "Cancelled")
            finish(agent, 130)
            throw cancelled
        } catch (failure: Exception) {
            append(agent, failure.message ?: "CLI operation failed")
            finish(agent, 1)
            return
        }

        if (agent == "agy") {
            // Keep the job active until the activation attempt ends so the
            // settings observer cannot reconnect an old session mid-switch.
            var pending = true
            try {
                if (!AuthPreferences.isRemoteEndpoint() && RuntimeEnvironments.current(context).identity == origin &&
                    RuntimeEnvironments.supportsManagedAgy(context, RuntimeEnvironments.current(context))) {
                    RuntimeBridgeHooks.applyAgyRelease(context, origin, action == "install")
                    pending = false
                }
            } catch (cancelled: CancellationException) {
                append(agent, "Cancelled")
                finish(agent, 130, activationPending = true)
                throw cancelled
            } catch (failure: Exception) {
                append(agent, "AGY release saved; apply when idle: " + (failure.message ?: "runtime unavailable"))
            }
            finish(agent, 0, activationPending = pending)
            return
        }

    }
}
}1\")\" = \"${'
            timeoutSeconds = 30)
        check(terminal.exitCode == 0) { "$agent 终端执行失败：${terminal.output.takeLast(2048)}" }}1\" --version", "sh", agent),
            timeoutSeconds = 30)
        check(terminal.exitCode == 0) { "$agent 终端执行失败：${terminal.output.takeLast(2048)}" }
    }

    private suspend fun runJob(context: Context, origin: RuntimeEnvironmentIdentity, agent: String, action: String) {
        try {
            requireTarget(context, origin)
            val v = SharedTools.installPortableCli(context, agent, reuseInstalled = action == "install") { line ->
                append(agent, line)
            }
            synchronized(lock) {
                _states.value = jobs + (agent to jobs.getValue(agent).copy(repositoryVersion = v))
            }
            append(agent, "CLI $v saved in the app software repository.")
            // Recheck after download: the originating environment may have been removed.
            val envTarget = requireTarget(context, origin)
            val imported = SharedTools.importCliToEnvironment(context, agent, envTarget, requestedVersion = v, force = action == "update")
            append(agent, imported.message)
            check(imported.success) { imported.message }
            synchronized(lock) {
                _states.value = jobs + (agent to jobs.getValue(agent).copy(importedVersion = imported.version ?: v))
            }
            verifyExecution(context, origin, envTarget, agent)
            synchronized(lock) {
                _states.value = jobs + (agent to jobs.getValue(agent).copy(executionVerified = true))
            }
            append(agent, "$agent --version executed successfully in ${envTarget.title}.")
            if (agent != "agy") finish(agent, 0)
        } catch (cancelled: CancellationException) {
            append(agent, "Cancelled")
            finish(agent, 130)
            throw cancelled
        } catch (failure: Exception) {
            append(agent, failure.message ?: "CLI operation failed")
            finish(agent, 1)
            return
        }

        if (agent == "agy") {
            // Keep the job active until the activation attempt ends so the
            // settings observer cannot reconnect an old session mid-switch.
            var pending = true
            try {
                if (!AuthPreferences.isRemoteEndpoint() && RuntimeEnvironments.current(context).identity == origin &&
                    RuntimeEnvironments.supportsManagedAgy(context, RuntimeEnvironments.current(context))) {
                    RuntimeBridgeHooks.applyAgyRelease(context, origin, action == "install")
                    pending = false
                }
            } catch (cancelled: CancellationException) {
                append(agent, "Cancelled")
                finish(agent, 130, activationPending = true)
                throw cancelled
            } catch (failure: Exception) {
                append(agent, "AGY release saved; apply when idle: " + (failure.message ?: "runtime unavailable"))
            }
            finish(agent, 0, activationPending = pending)
            return
        }

    }
}
}2\" || exit 126; exec \"${'
            timeoutSeconds = 30)
        check(terminal.exitCode == 0) { "$agent 终端执行失败：${terminal.output.takeLast(2048)}" }}1\" --version", "sh", agent),
            timeoutSeconds = 30)
        check(terminal.exitCode == 0) { "$agent 终端执行失败：${terminal.output.takeLast(2048)}" }
    }

    private suspend fun runJob(context: Context, origin: RuntimeEnvironmentIdentity, agent: String, action: String) {
        try {
            requireTarget(context, origin)
            val v = SharedTools.installPortableCli(context, agent, reuseInstalled = action == "install") { line ->
                append(agent, line)
            }
            synchronized(lock) {
                _states.value = jobs + (agent to jobs.getValue(agent).copy(repositoryVersion = v))
            }
            append(agent, "CLI $v saved in the app software repository.")
            // Recheck after download: the originating environment may have been removed.
            val envTarget = requireTarget(context, origin)
            val imported = SharedTools.importCliToEnvironment(context, agent, envTarget, requestedVersion = v, force = action == "update")
            append(agent, imported.message)
            check(imported.success) { imported.message }
            synchronized(lock) {
                _states.value = jobs + (agent to jobs.getValue(agent).copy(importedVersion = imported.version ?: v))
            }
            verifyExecution(context, origin, envTarget, agent)
            synchronized(lock) {
                _states.value = jobs + (agent to jobs.getValue(agent).copy(executionVerified = true))
            }
            append(agent, "$agent --version executed successfully in ${envTarget.title}.")
            if (agent != "agy") finish(agent, 0)
        } catch (cancelled: CancellationException) {
            append(agent, "Cancelled")
            finish(agent, 130)
            throw cancelled
        } catch (failure: Exception) {
            append(agent, failure.message ?: "CLI operation failed")
            finish(agent, 1)
            return
        }

        if (agent == "agy") {
            // Keep the job active until the activation attempt ends so the
            // settings observer cannot reconnect an old session mid-switch.
            var pending = true
            try {
                if (!AuthPreferences.isRemoteEndpoint() && RuntimeEnvironments.current(context).identity == origin &&
                    RuntimeEnvironments.supportsManagedAgy(context, RuntimeEnvironments.current(context))) {
                    RuntimeBridgeHooks.applyAgyRelease(context, origin, action == "install")
                    pending = false
                }
            } catch (cancelled: CancellationException) {
                append(agent, "Cancelled")
                finish(agent, 130, activationPending = true)
                throw cancelled
            } catch (failure: Exception) {
                append(agent, "AGY release saved; apply when idle: " + (failure.message ?: "runtime unavailable"))
            }
            finish(agent, 0, activationPending = pending)
            return
        }

    }
}
}1\" --version"
        val terminal = runtime.executeArgv(listOf(shell, "-c", checkAlias, "sh", agent, expectedAlias),
            timeoutSeconds = 30)
        check(terminal.exitCode == 0) { "$agent 终端执行失败：${terminal.output.takeLast(2048)}" }}1\" --version", "sh", agent),
            timeoutSeconds = 30)
        check(terminal.exitCode == 0) { "$agent 终端执行失败：${terminal.output.takeLast(2048)}" }
    }

    private suspend fun runJob(context: Context, origin: RuntimeEnvironmentIdentity, agent: String, action: String) {
        try {
            requireTarget(context, origin)
            val v = SharedTools.installPortableCli(context, agent, reuseInstalled = action == "install") { line ->
                append(agent, line)
            }
            synchronized(lock) {
                _states.value = jobs + (agent to jobs.getValue(agent).copy(repositoryVersion = v))
            }
            append(agent, "CLI $v saved in the app software repository.")
            // Recheck after download: the originating environment may have been removed.
            val envTarget = requireTarget(context, origin)
            val imported = SharedTools.importCliToEnvironment(context, agent, envTarget, requestedVersion = v, force = action == "update")
            append(agent, imported.message)
            check(imported.success) { imported.message }
            synchronized(lock) {
                _states.value = jobs + (agent to jobs.getValue(agent).copy(importedVersion = imported.version ?: v))
            }
            verifyExecution(context, origin, envTarget, agent)
            synchronized(lock) {
                _states.value = jobs + (agent to jobs.getValue(agent).copy(executionVerified = true))
            }
            append(agent, "$agent --version executed successfully in ${envTarget.title}.")
            if (agent != "agy") finish(agent, 0)
        } catch (cancelled: CancellationException) {
            append(agent, "Cancelled")
            finish(agent, 130)
            throw cancelled
        } catch (failure: Exception) {
            append(agent, failure.message ?: "CLI operation failed")
            finish(agent, 1)
            return
        }

        if (agent == "agy") {
            // Keep the job active until the activation attempt ends so the
            // settings observer cannot reconnect an old session mid-switch.
            var pending = true
            try {
                if (!AuthPreferences.isRemoteEndpoint() && RuntimeEnvironments.current(context).identity == origin &&
                    RuntimeEnvironments.supportsManagedAgy(context, RuntimeEnvironments.current(context))) {
                    RuntimeBridgeHooks.applyAgyRelease(context, origin, action == "install")
                    pending = false
                }
            } catch (cancelled: CancellationException) {
                append(agent, "Cancelled")
                finish(agent, 130, activationPending = true)
                throw cancelled
            } catch (failure: Exception) {
                append(agent, "AGY release saved; apply when idle: " + (failure.message ?: "runtime unavailable"))
            }
            finish(agent, 0, activationPending = pending)
            return
        }

    }
}
