package ai.antigem.data.local

import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import android.util.Log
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
        val activationPending: Boolean = false
    ) {
        fun json() = JSONObject().put("kind", kind).put("running", running)
            .put("exit_code", exitCode ?: JSONObject.NULL).put("log", log)
            .put("downloaded_bytes", downloadedBytes ?: JSONObject.NULL)
            .put("activation_pending", activationPending)
    }

    fun initialize(context: Context) { app = context.applicationContext }

    fun available(context: Context): Boolean =
        !AuthPreferences.isRemoteEndpoint() && SharedTools.supported(context)

    fun installedVersion(context: Context, agent: String): String? =
        if (agent in supportedAgents && available(context)) SharedTools.portableCliVersion(context, agent) else null

    /** Only locally retained, publisher-verified releases are listed. No guessed download URLs. */
    suspend fun installedReleases(context: Context, agent: String): SharedToolInventory {
        require(agent in supportedAgents && available(context))
        return SharedTools.cliInventory(context.applicationContext, agent)
    }

    /** Caller owns the Agent's idle-session gate. Serialize with install/update jobs. */
    suspend fun selectInstalledVersion(context: Context, agent: String, version: String) {
        val app = context.applicationContext
        require(agent in supportedAgents && available(app))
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
                SharedTools.selectPortableCli(app, agent, version)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                operationFailure = failure
            }
        }) { "已有 CLI 组件任务正在进行" }
        done.await()
    }

    private fun canRebind(context: Context, runtime: RuntimeEnvironment, agent: String): Boolean {
        if (!runtime.isInstalled) return false
        if (runtime is RuntimeEnvironment.IndependentLinux) {
            return runtime.distro.libc == RuntimeLibc.GLIBC && runtime.supportsStdio
        }
        if (runtime !is RuntimeEnvironment.Termux || agent !in setOf("claude", "opencode")) return false
        val prefs = AuthPreferences.getInstance(context)
        return when (agent) {
            "claude" -> prefs.getClaudeBinaryPathSync().trim().let { it.isEmpty() || it == prefs.getDefaultClaudeBinaryPath() }
            "opencode" -> prefs.getOpenCodeBinaryPathSync().trim().let { it.isEmpty() || it == prefs.getDefaultOpenCodeBinaryPath() }
            else -> false
        }
    }

    /** One app-owned task entry for native UI and the established HTTP compatibility contract. */
    fun start(context: Context, agent: String, action: String, refreshLegacyBinding: Boolean = true): JobState? {
        val app = context.applicationContext
        if (!available(app) || agent !in supportedAgents || action !in setOf("install", "update")) return null
        val origin = RuntimeEnvironments.current(app).identity
        val initial = JobState(action)
        val started = ComponentTasks.start(
            id = agent, exclusiveGroup = "agent-cli",
            onStart = { _states.value = jobs + (agent to initial) },
            onComplete = { failure ->
                if (jobs[agent]?.running == true) {
                    append(agent, if (failure is CancellationException) "Cancelled" else "CLI operation ended unexpectedly")
                    finish(agent, if (failure is CancellationException) 130 else 1)
                }
            }
        ) { runJob(app, origin, agent, action, refreshLegacyBinding) }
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
        if (path.size != 4 || path[0] != "api" || path[2] != "cli" || path[1] !in supportedAgents) return null
        val agent = path[1]
        val action = path[3]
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

    private suspend fun runJob(context: Context, origin: RuntimeEnvironmentIdentity, agent: String, action: String,
        refreshLegacyBinding: Boolean) {
        val previous = try {
            val previous = SharedTools.portableCliVersion(context, agent)
            val version = SharedTools.installPortableCli(context, agent, reuseInstalled = action == "install") { line ->
                append(agent, line)
            }
            append(agent, "CLI $version saved in the app component store.")
            if (agent != "agy") finish(agent, 0)
            previous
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
                    RuntimeBridgeHooks.applyAgyRelease(context, origin)
                    pending = false
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                append(agent, "AGY release saved; apply when idle: " + (failure.message ?: "runtime unavailable"))
            } finally {
                finish(agent, 0, activationPending = pending)
            }
            return
        }

        if (!refreshLegacyBinding) return

        // Installation is already terminal. Refreshing a legacy guest binding
        // is a separate service operation; its outcome must not change the job.
        try {
            val changed = previous != SharedTools.portableCliVersion(context, agent)
            // Native Agent bindings own their restart lifecycle. An unavailable
            // or disabled runtime is not permission to restart a legacy bridge.
            if (agent in setOf("codex", "opencode", "claude")) return
            val runtime = RuntimeEnvironments.current(context)
            if ((changed || action == "install") && !AuthPreferences.isRemoteEndpoint() &&
                runtime.identity == origin && canRebind(context, runtime, agent)) {
                LocalServerManager.rebindManagedCli(context, origin)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Log.w("LocalCliJobs", "CLI installed; runtime binding refresh failed", failure)
        }
    }
}
