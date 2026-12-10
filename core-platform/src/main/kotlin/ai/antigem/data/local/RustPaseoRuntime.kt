package ai.antigem.data.local

import android.app.ActivityManager
import android.content.Context
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import java.io.IOException
import java.io.RandomAccessFile
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Android supplies the selected environment's launch plan and lease for the Rust owned daemon. */
object RustPaseoRuntime {
    private const val TAG = "RustPaseoRuntime"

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
        val startMs = SystemClock.elapsedRealtime()
        val (host, plan, ticket) = coroutineScope {
            val pendingHost = async { LocalServerManager.ensureRustHost(context) }
            val builtPlan = runtime.buildLaunchPlan(RuntimeLaunchRequest(
                argv,
                runtime.homePath,
                environment = mapOf(
                    "PASEO_HOME" to guestHome,
                    "NODE_COMPILE_CACHE" to AgentPersistentStorage.guestPaseoNodeCompileCacheDir(context, runtime),
                    "NODE_OPTIONS" to "--max-old-space-size=${computeNodeOldSpaceMb(context)}",
                    "UV_THREADPOOL_SIZE" to "2",
                )
            ))
            val acquiredTicket = RuntimeEnvironments.acquireTicket(context, runtime)
            Triple(pendingHost.await(), builtPlan, acquiredTicket)
        }
        val prepMs = SystemClock.elapsedRealtime() - startMs
        val key = JSONObject().put("runtime_id", runtime.id).put("execution_id", ticket.executionId)
        val launch = JSONObject().put("runtime_id", runtime.id).put("execution_id", ticket.executionId)
            .put("argv", JSONArray(plan.execArgv))
            .put("cwd", plan.cwd)
            .put("env", JSONObject(plan.envMap))
            .put("home", dataHome.absolutePath)
            .put("log", log.absolutePath)
            .put("default_port", defaultPort)
        try {
            ticket.arm()
            val bindStartMs = SystemClock.elapsedRealtime()
            try {
                host.call("/api/local/paseo/bind", launch, timeoutSeconds = 110)
            } catch (failure: IOException) {
                currentCoroutineContext().ensureActive()
                if (!host.isAlive) throw failure
                // Replay the original execution, rather than stopping a daemon
                // whose successful bind response was lost.
                host.call("/api/local/paseo/bind", launch, timeoutSeconds = 110)
            }
            val bindMs = SystemClock.elapsedRealtime() - bindStartMs
            Log.i(TAG, "[PaseoTiming] runtime=${runtime.id} prepMs=$prepMs bindMs=$bindMs totalMs=${SystemClock.elapsedRealtime() - startMs}")
            ready()
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                runCatching { host.call("/api/local/paseo/stop", key, timeoutSeconds = 110) }
                    .onFailure(failure::addSuppressed)
            }
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            throw enrichStartupFailure(failure, log)
        } finally {
            ticket.watchUntilReaped(host, "paseo-stdio-lease")
        }
    }

    internal suspend fun stopForRuntime(runtimeId: String) = withContext(Dispatchers.IO) {
        LocalServerManager.localHostForCleanup()?.call("/api/local/paseo/stop",
            JSONObject().put("runtime_id", runtimeId), timeoutSeconds = 65)
        Unit
    }

    fun owns(runtimeId: String, home: File, pid: Int): Boolean {
        val host = LocalServerManager.activeRustHost() ?: return false
        val result = host.call("/api/local/paseo/owns",
            JSONObject().put("runtime_id", runtimeId).put("home", home.absolutePath).put("pid", pid),
            timeoutSeconds = 10)
        return result.optBoolean("owned")
    }

    private suspend fun enrichStartupFailure(failure: Throwable, log: File): Throwable {
        val raw = failure.message.orEmpty()
        if (raw.isBlank()) return failure
        // Give the Rust log pipe a brief moment to flush if the process just exited.
        if (!log.isFile || log.length() == 0L) {
            runCatching { delay(120L) }
        }
        val base = raw.replace(Regex("""\.?\s*Startup log:\s*\S+"""), "").trim().trimEnd('.')
        val excerpt = readStartupLogTail(log)
        val enriched = when {
            excerpt != null -> "$base\n$excerpt"
            raw.contains("Startup log:") -> "$base（启动日志为空，可能是残留进程冲突或进程提前退出）"
            else -> return failure
        }
        return IOException(enriched, failure)
    }

    private fun readStartupLogTail(log: File): String? = runCatching {
        if (!log.isFile || log.length() <= 0L) return@runCatching null
        val text = RandomAccessFile(log, "r").use { file ->
            val maxRead = 8L * 1024L
            val start = (file.length() - maxRead).coerceAtLeast(0L)
            file.seek(start)
            val bytes = ByteArray((file.length() - start).toInt())
            file.readFully(bytes)
            String(bytes, Charsets.UTF_8)
        }
        val redacted = text
            .replace(Regex("""(?i)(Bearer\s+)[A-Za-z0-9._~+/-]+=*"""), "$1[REDACTED]")
            .replace(Regex("""(?i)((?:token|secret|password|credential)\s*[:=]\s*)\S+"""), "$1[REDACTED]")
        val lines = redacted.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toList()
            .takeLast(6)
        if (lines.isEmpty()) null else lines.joinToString("\n").takeLast(500)
    }.getOrNull()

    private fun computeNodeOldSpaceMb(context: Context): Int {
        val totalBytes = runCatching {
            val am = context.applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val info = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(info)
            info.totalMem
        }.getOrDefault(0L)
        if (totalBytes <= 0L) return 768
        val quarterMb = totalBytes / (1024L * 1024L) / 4L
        return ((quarterMb / 128L) * 128L).coerceIn(512L, 1536L).toInt()
    }
}
