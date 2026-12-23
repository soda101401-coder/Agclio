package ai.antigem.data.local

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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.io.RandomAccessFile
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.concurrent.ConcurrentHashMap

/** Android supplies the selected environment's launch plan and lease for the Rust owned daemon. */
object RustPaseoRuntime {
    private const val TAG = "RustPaseoRuntime"

    private val startLocks = ConcurrentHashMap<String, Mutex>()

    /** Supply the Android environment only. The authenticated Rust host owns readiness and lifetime. */
    suspend fun ensureStarted(context: Context, runtime: RuntimeEnvironment): Unit = withContext(Dispatchers.IO) {
        startLocks.computeIfAbsent(runtime.id) { Mutex() }.withLock {
            val owned = LocalServerManager.ensureRustHost(context)
            val instances = checkNotNull(owned.serviceInventory().optJSONObject("paseo")?.optJSONArray("instances")) {
                "Paseo native service inventory is unavailable"
            }
            if ((0 until instances.length()).any { index ->
                    val instance = instances.optJSONObject(index)
                    instance != null && instance.optString("runtimeId") == runtime.id && instance.optBoolean("running")
                }) return@withLock

            RuntimeEnvironments.withUse(runtime) {
                check(runtime.isInstalled && runtime.supportsStdio) { "Paseo runtime is unavailable" }
                val distro = RuntimeEnvironments.independentDistro(runtime)
                val managedRoot: File
                val managedGuestRoot: String
                val logLabel: String
                val port: Int
                if (runtime.id == "app:termux") {
                    managedRoot = File(context.filesDir.canonicalFile, "components/services/paseo")
                    managedGuestRoot = managedRoot.path
                    logLabel = "host"
                    port = 6799
                } else {
                    check(distro != null && distro.libc == RuntimeLibc.GLIBC) {
                        "Paseo requires the app runtime or an installed glibc Linux environment"
                    }
                    val name = "paseo-${distro.container}"
                    managedRoot = checkNotNull(LinuxEnvironmentManager.serviceDirectory(context, distro, name)) {
                        "Paseo service directory is unavailable"
                    }
                    managedGuestRoot = "/opt/agclio/services/$name"
                    logLabel = "guest-${distro.container}"
                    port = when (distro) {
                        LinuxTerminalRuntime.UBUNTU -> 6800
                        LinuxTerminalRuntime.DEBIAN -> 6801
                        LinuxTerminalRuntime.ALPINE -> 6802
                        LinuxTerminalRuntime.FEDORA -> 6803
                        LinuxTerminalRuntime.ROCKY -> 6804
                    }
                }
                val managedEntry = installedEntry(managedRoot)
                val (home, guestHome) = if (distro != null) {
                    val profile = AgentPersistentStorage.activeProfile(context)
                    AgentPersistentStorage.hostAgentDir(context, AgentPersistentStorage.AgentScope.PASEO, profile) to
                        AgentPersistentStorage.guestAgentDir(context, runtime, AgentPersistentStorage.AgentScope.PASEO, profile)
                } else {
                    val path = if (managedEntry != null) File(context.filesDir, "service-data/paseo")
                        else File(runtime.homePath, ".paseo")
                    path to path.absolutePath
                }
                require(home.canonicalFile == home.absoluteFile) { "Paseo home is not a direct application path" }
                val launch = if (managedEntry != null) listOf("node", "$managedGuestRoot/$managedEntry") else {
                    val cli = RuntimeEnvironments.resolveManagedCli(runtime, "paseo")
                        ?: runtime.resolveExecutable("paseo", runtime.homePath)
                    GuestNodeLauncher.resolveDirectNodeLaunch(context, runtime, cli, "paseo")
                        ?.let { (node, entry) -> listOf(node, entry) } ?: listOf(cli)
                }
                val log = File(context.cacheDir, "paseo-$logLabel-startup.log")
                // Paseo's PID/credential files are created by the official daemon using its inherited umask.
                val argv = listOf("bash", "-c", "umask 077; exec \"\$@\"", "paseo-daemon") +
                    launch + listOf("daemon", "run", "--home", guestHome)
                start(context, runtime, argv, home, guestHome, log, port) { Unit }
            }
        }
    }

    private fun installedEntry(root: File): String? {
        val selected = File(root, "current")
        if (!Files.exists(selected.toPath(), LinkOption.NOFOLLOW_LINKS)) return null
        val release = selected.canonicalFile
        val entry = File(release, "node_modules/@getpaseo/cli/bin/paseo")
        check(root.canonicalFile == root.absoluteFile && Files.isSymbolicLink(selected.toPath()) &&
            release.parentFile == File(root, "runtimes") &&
            Files.isRegularFile(File(release, ".verified-install").toPath(), LinkOption.NOFOLLOW_LINKS) &&
            entry.isFile && entry.canonicalPath.startsWith(release.path + File.separator)) {
            "The selected Paseo installation is incomplete"
        }
        return entry.relativeTo(root).invariantSeparatorsPath
    }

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
            val launchArgv = GuestNodeLauncher.rewriteArgvForDirectNode(context, runtime, argv, "paseo")
            val builtPlan = runtime.buildLaunchPlan(RuntimeLaunchRequest(
                launchArgv,
                runtime.homePath,
                environment = mapOf(
                    "PASEO_HOME" to guestHome,
                    "NODE_COMPILE_CACHE" to AgentPersistentStorage.guestPaseoNodeCompileCacheDir(context, runtime),
                    "NODE_OPTIONS" to "--max-old-space-size=${GuestNodeLauncher.computeNodeOldSpaceMb(context)}",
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
        var bound = false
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
            bound = true
            val bindMs = SystemClock.elapsedRealtime() - bindStartMs
            Log.i(TAG, "[PaseoTiming] runtime=${runtime.id} prepMs=$prepMs bindMs=$bindMs totalMs=${SystemClock.elapsedRealtime() - startMs}")
            ready()
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                runCatching { host.call("/api/local/paseo/stop", key, timeoutSeconds = 110) }
                    .onFailure(failure::addSuppressed)
            }
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            // Once Rust has confirmed startup, an app-side connection/validation
            // failure is not a daemon startup failure. Do not append unrelated
            // background activity (such as speech model downloads) as its cause.
            if (bound) throw failure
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

}
