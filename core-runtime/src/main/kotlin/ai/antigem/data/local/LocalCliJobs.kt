package ai.antigem.data.local

import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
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
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    @Volatile private var app: Context? = null
    private val jobs = mutableMapOf<String, JobState>()
    private val supportedAgents = setOf("claude", "codex", "opencode", "agy")

    private data class JobState(
        val kind: String,
        val running: Boolean = true,
        val exitCode: Int? = null,
        val log: String = ""
    ) {
        fun json() = JSONObject().put("kind", kind).put("running", running)
            .put("exit_code", exitCode ?: JSONObject.NULL).put("log", log)
    }

    fun initialize(context: Context) { app = context.applicationContext }

    private fun supported(context: Context, runtime: RuntimeEnvironment, agent: String): Boolean {
        if (!SharedTools.supported(context) || !runtime.isInstalled) return false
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

    private fun response(request: Request, data: JSONObject): Response = Response.Builder()
        .request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
        .body(data.toString().toResponseBody("application/json".toMediaType())).build()

    /** Only exact local management endpoints. Remote/unsupported requests continue to Go. */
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
        val runtime = RuntimeEnvironments.current(context)
        if (request.method == "GET" && action == "job") {
            val job = synchronized(lock) { jobs[agent] }
            if (job?.running != true && !supported(context, runtime, agent)) return null
            return response(request, JSONObject().put("success", true).put("job", job?.json() ?: JSONObject.NULL))
        }
        if (!supported(context, runtime, agent)) return null
        if (request.method != "POST" || action !in setOf("install", "update")) return null

        val initial = synchronized(lock) {
            if (jobs.values.any { it.running }) null
            else JobState(action).also { jobs[agent] = it }
        } ?: return response(request, JSONObject().put("success", false).put("error", "CLI install/update already running"))
        scope.launch { runJob(context, runtime.identity, agent, action) }
        return response(request, JSONObject().put("success", true).put("managed_by", "app").put("job", initial.json()))
    }

    private fun append(agent: String, text: String) = synchronized(lock) {
        val job = jobs.getValue(agent)
        jobs[agent] = job.copy(log = (job.log + text + "\n").takeLast(64 * 1024))
    }

    private fun finish(agent: String, code: Int) = synchronized(lock) {
        jobs[agent] = jobs.getValue(agent).copy(running = false, exitCode = code)
    }

    private suspend fun runJob(context: Context, origin: RuntimeEnvironmentIdentity, agent: String, action: String) {
        var code = 1
        try {
            val previous = SharedTools.portableCliVersion(context, agent)
            if (action == "install" && previous != null) {
                append(agent, "Reusing the app's existing compatible CLI release.")
            } else {
                val binary = TermuxBridgeAssets.componentCommandBinary(context)
                val handle = AndroidHostRuntime.startStdio(context,
                    listOf(binary.absolutePath, "component-tool", SharedTools.root(context).absolutePath, agent),
                    redirectErrorStream = true)
                val result = collectRuntimeCommand(handle, System.nanoTime(), 3600, false) { line ->
                    append(agent, line)
                }
                if (result.exitCode != 0 || !SharedTools.hasPortableCli(context, agent)) {
                    error(result.output.takeLast(2048).ifBlank { "CLI installation failed" })
                }
            }
            // A Crest mount is a per-launch snapshot. Rebind only the same
            // local runtime; never restart a remote or newly selected runtime.
            val changed = previous != SharedTools.portableCliVersion(context, agent)
            if ((changed || action == "install") && !AuthPreferences.isRemoteEndpoint() && RuntimeEnvironments.current(context).identity == origin) {
                append(agent, "Refreshing local bridge binding.")
                val rebound = LocalServerManager.rebindManagedCli(context, origin)
                if (rebound) {
                    val state = withTimeoutOrNull(60_000L) {
                        LocalServerManager.status.first {
                            it is LocalServerStatus.Running || it is LocalServerStatus.Error || it is LocalServerStatus.Stopped
                        }
                    }
                    if (state !is LocalServerStatus.Running &&
                        !AuthPreferences.isRemoteEndpoint() && RuntimeEnvironments.current(context).identity == origin) {
                        error("CLI saved in app component store; local bridge could not be rebound")
                    }
                } else append(agent, "Release saved; the next local bridge launch will bind it.")
            }
            code = 0
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            append(agent, failure.message ?: "CLI operation failed")
        } finally {
            finish(agent, code)
        }
    }
}
