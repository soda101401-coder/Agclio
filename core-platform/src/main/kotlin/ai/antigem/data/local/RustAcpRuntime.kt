package ai.antigem.data.local

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Android supplies only an environment launch plan and native execution lease. */
object RustAcpRuntime {
    data class Bound(
        val executionId: String,
        val runtimeId: String,
        val cwd: String,
        val hostGeneration: String,
        val supportsHttpMcp: Boolean = false,
        val supportsSteering: Boolean = false,
        val release: suspend () -> Unit,
    )

    suspend fun bind(
        context: Context,
        runtime: RuntimeEnvironment,
        profile: String,
        providerId: String,
        cwd: String,
        argv: List<String>,
        environment: Map<String, String>,
    ): Bound = withContext(Dispatchers.IO) {
        val host = LocalServerManager.ensureRustHost(context)
        check("acp-owned-connection-v1" in host.capabilities) { "Rust host does not support ACP" }
        val ticket = RuntimeEnvironments.acquireTicket(context, runtime)
        val owner = JSONObject().put("execution_id", ticket.executionId).put("profile", profile)
        fun release() {
            if (host.isAlive) host.call("/api/local/acp/release", owner, timeoutSeconds = 5)
        }
        var armed = false
        try {
            val plan = runtime.buildLaunchPlan(
                RuntimeLaunchRequest(argv, cwd, environment, storageProfile = profile)
            )
            val body = JSONObject(owner.toString())
                .put("runtime_id", runtime.id)
                .put("provider_id", providerId)
                .put("agent_cwd", cwd)
                .put("argv", JSONArray(plan.execArgv))
                .put("cwd", plan.cwd)
                .put("env", JSONObject(plan.envMap))
            ticket.onExecutorSwitch { runCatching { release() } }
            ticket.arm()
            armed = true
            val bound = host.call("/api/local/acp/bind", body, timeoutSeconds = 60)
            check(bound.optString("executionId") == ticket.executionId) { "ACP execution ownership changed" }
            Bound(
                executionId = ticket.executionId,
                runtimeId = runtime.id,
                cwd = cwd,
                hostGeneration = host.generation,
                supportsHttpMcp = bound.optBoolean("supportsHttpMcp", false),
                supportsSteering = bound.optBoolean("supportsSteering", false),
            ) {
                withContext(Dispatchers.IO) { release() }
            }
        } catch (failure: Throwable) {
            if (armed) withContext(NonCancellable) {
                runCatching { release() }.onFailure(failure::addSuppressed)
            }
            throw failure
        } finally {
            if (armed) ticket.watchUntilReaped(host, "acp-native-stdio-lease") else ticket.close()
        }
    }
}
