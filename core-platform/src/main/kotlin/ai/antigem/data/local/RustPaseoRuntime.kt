package ai.antigem.data.local

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Android supplies the selected environment's launch plan and lease for the Rust owned daemon. */
object RustPaseoRuntime {
    suspend fun <T> start(
        context: Context,
        runtime: RuntimeEnvironment,
        argv: List<String>,
        dataHome: File,
        guestHome: String,
        log: File,
        defaultPort: Int = 6799,
        ready: () -> T,
    ): T = withContext(Dispatchers.IO) {
        val host = LocalServerManager.ensureRustHost(context)
        val plan = runtime.buildLaunchPlan(RuntimeLaunchRequest(
            argv, runtime.homePath, environment = mapOf("PASEO_HOME" to guestHome)
        ))
        val ticket = RuntimeEnvironments.acquireTicket(context, runtime)
        val key = JSONObject().put("runtime_id", runtime.id).put("execution_id", ticket.executionId)
        val launch = JSONObject().put("runtime_id", runtime.id).put("execution_id", ticket.executionId)
            .put("argv", JSONArray(listOf(plan.executable) + plan.args.drop(1)))
            .put("cwd", plan.cwd)
            .put("env", JSONObject(plan.environment.associate { it.substringBefore('=') to it.substringAfter('=') }))
            .put("home", dataHome.absolutePath)
            .put("log", log.absolutePath)
            .put("default_port", defaultPort)
        try {
            ticket.arm()
            try {
                host.call("/api/local/paseo/bind", launch, timeoutSeconds = 110)
            } catch (failure: IOException) {
                currentCoroutineContext().ensureActive()
                if (!host.isAlive) throw failure
                // Replay the original execution, rather than stopping a daemon
                // whose successful bind response was lost.
                host.call("/api/local/paseo/bind", launch, timeoutSeconds = 110)
            }
            ready()
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                runCatching { host.call("/api/local/paseo/stop", key, timeoutSeconds = 110) }
                    .onFailure(failure::addSuppressed)
            }
            throw failure
        } finally {
            ticket.watchUntilReaped(host, "paseo-stdio-lease")
        }
    }

    fun owns(runtimeId: String, home: File, pid: Int): Boolean {
        val host = LocalServerManager.activeRustHost() ?: return false
        val result = host.call("/api/local/paseo/owns",
            JSONObject().put("runtime_id", runtimeId).put("home", home.absolutePath).put("pid", pid),
            timeoutSeconds = 3)
        return result.optBoolean("owned")
    }
}
