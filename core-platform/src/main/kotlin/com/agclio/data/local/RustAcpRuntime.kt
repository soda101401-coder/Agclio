package com.agclio.data.local

import android.content.Context
import kotlinx.coroutines.Dispatchers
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
        val plan = runtime.buildLaunchPlan(
            RuntimeLaunchRequest(argv, cwd, environment, storageProfile = profile)
        )
        fun releaseFor(executionId: String) {
            if (host.isAlive) {
                host.call(
                    "/api/local/acp/release",
                    JSONObject().put("execution_id", executionId).put("profile", profile),
                    timeoutSeconds = 5,
                )
            }
        }
        val lease = RustHostProcessLease.bindWithLease(
            context = context,
            runtime = runtime,
            host = host,
            leaseThreadName = "acp-native-stdio-lease",
            replayOnIoError = false,
            onExecutorSwitch = { executionId -> runCatching { releaseFor(executionId) } },
            onFailureCleanup = { executionId, _ -> releaseFor(executionId) },
        ) { executionId ->
            val body = JSONObject()
                .put("execution_id", executionId)
                .put("profile", profile)
                .put("runtime_id", runtime.id)
                .put("provider_id", providerId)
                .put("agent_cwd", cwd)
                .put("argv", JSONArray(plan.execArgv))
                .put("cwd", plan.cwd)
                .put("env", JSONObject(plan.envMap))
            host.call("/api/local/acp/bind", body, timeoutSeconds = 60).also { bound ->
                check(bound.optString("executionId") == executionId) { "ACP execution ownership changed" }
            }
        }
        Bound(
            executionId = lease.executionId,
            runtimeId = runtime.id,
            cwd = cwd,
            hostGeneration = host.generation,
            supportsHttpMcp = lease.result.optBoolean("supportsHttpMcp", false),
            supportsSteering = lease.result.optBoolean("supportsSteering", false),
        ) {
            withContext(Dispatchers.IO) { releaseFor(lease.executionId) }
        }
    }
}
