package ai.antigem.data.agent.paseo

import android.content.Context
import android.system.Os
import ai.antigem.data.local.LinuxEnvironmentManager
import ai.antigem.data.local.LinuxExecutorPreference
import ai.antigem.data.local.LinuxTerminalRuntime
import ai.antigem.data.local.RuntimeEnvironment
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.RuntimeExecutionHandle
import ai.antigem.data.local.RuntimeExecutionPhase
import ai.antigem.data.local.RuntimeExecutions
import ai.antigem.data.local.AppRuntimeProcesses
import ai.antigem.data.local.RuntimeLaunchRequest
import ai.antigem.data.local.RuntimeLibc
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE_NEW

/** Each service installation belongs to its own Linux environment. */
internal class PaseoGuestService(private val context: Context) {
    data class Location(val distro: LinuxTerminalRuntime, val directory: File, val guestRoot: String) {
        val home: File get() = File(directory, "state")
        val guestHome: String get() = "$guestRoot/state"
        fun runtime(context: Context): RuntimeEnvironment =
            RuntimeEnvironments.independentLinux(context, distro, LinuxExecutorPreference.AUTO)
    }

    fun locationFor(runtime: RuntimeEnvironment): Location? =
        RuntimeEnvironments.independentDistro(runtime)?.let(::location)

    private fun location(distro: LinuxTerminalRuntime): Location? {
        if (distro.libc != RuntimeLibc.GLIBC) return null
        val name = "paseo-${distro.container}"
        val directory = LinuxEnvironmentManager.serviceDirectory(context, distro, name) ?: return null
        return Location(distro, directory, "/opt/agclio/services/$name")
    }

    // The guest's virtual UID is not the Android kernel UID. Require both
    // the actual guest UID observed by Node in this launch plan and the
    // app-owned process's exact launch identity plus the live Rust stdio lease.
    fun ownsDaemon(location: Location, lockUid: Int, process: AppRuntimeProcesses.Entry): Boolean {
        val launch = ownedLaunches[location.home.absolutePath] ?: return false
        if (lockUid < 0 || lockUid != launch.guestUid) return false
        if (process.environment("AGCLIO_PASEO_LAUNCH_ID") != launch.launchId) return false
        val handle = launch.handle
        val id = handle.persistedId ?: return false
        val live = RuntimeExecutions.inspect(handle.id) ?: return false
        if (!handle.process.isAlive || live.phase != RuntimeExecutionPhase.RUNNING ||
            live.persistedId != id || live.runtimeId != handle.runtimeId) return false
        val native = RuntimeExecutions.inspectPersistedStdio(context, id) ?: return false
        return native.id == id && native.phase == RuntimeExecutionPhase.RUNNING &&
            native.transport == "stdio-v1" && !native.leaseInactive && !native.cleanupConfirmed &&
            AppRuntimeProcesses.registeredStdioAncestor(context, process.pid, id)
    }

    fun release(location: Location): PaseoManagedInstallation.Release? =
        PaseoManagedInstallation.resolve(location.directory)

    fun prerequisitesReady(location: Location): Boolean =
        PaseoManagedInstallation.prerequisitesReady(location.runtime(context))

    suspend fun install(location: Location, requestedVersion: String, onOutput: (String) -> Unit) {
        val runtime = location.runtime(context)
        RuntimeEnvironments.withUse(runtime) {
        prepareDirectory(location.directory)
        prepareDirectory(location.home)
        PaseoManagedInstallation.install(
            context, runtime, location.directory,
            location.guestRoot, location.guestHome,
            location.directory, location.guestRoot, requestedVersion, onOutput,
        )
        }
    }

    suspend fun start(location: Location): RuntimeExecutionHandle {
        val runtime = location.runtime(context)
        return RuntimeEnvironments.withUse(runtime) {
        val installed = release(location) ?: error("Linux Paseo service is not installed.")
        preparePaseoHome(location.home, paseoGuestPort(location.distro))
        val uidProbe = runtime.executeArgv(listOf("node", "-p", "process.getuid()"), timeoutSeconds = 30)
        val guestUid = uidProbe.output.trim().toIntOrNull()?.takeIf { it >= 0 }
        check(uidProbe.exitCode == 0 && guestUid != null) {
            "Could not verify Paseo guest Node UID (exit=${uidProbe.exitCode}): ${uidProbe.output.takeLast(512)}"
        }
        val launchId = UUID.randomUUID().toString()
        val cli = installed.cli.relativeTo(location.directory).invariantSeparatorsPath
        val handle = runtime.start(RuntimeLaunchRequest(
            paseoDaemonArgv("${location.guestRoot}/$cli", location.guestHome),
            workingDirectory = runtime.homePath,
            environment = mapOf("PASEO_HOME" to location.guestHome, "AGCLIO_PASEO_LAUNCH_ID" to launchId),
            redirectErrorStream = true
        ))
        try {
            checkNotNull(handle.persistedId) { "Paseo requires a registered Rust stdio execution" }
            handle.process.outputStream.close()
            capturePaseoStartupOutput(context, handle, "guest-${location.distro.container}", outputScope)
            ownedLaunches[location.home.absolutePath] = OwnedLaunch(guestUid, launchId, handle)
            handle
        } catch (failure: Exception) {
            handle.terminateTree()
            throw failure
        }
        }
    }

    private fun prepareDirectory(directory: File) {
        require(directory.canonicalFile == directory.absoluteFile)
        Files.createDirectories(directory.toPath())
        require(directory.canonicalFile == directory.absoluteFile && directory.isDirectory)
        Os.chmod(directory.absolutePath, 448)
    }

    private data class OwnedLaunch(val guestUid: Int, val launchId: String, val handle: RuntimeExecutionHandle)

    private companion object {
        val ownedLaunches = ConcurrentHashMap<String, OwnedLaunch>()
        val outputScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}

/** The official PID lock is created with open("wx"), so its privacy depends
 * on the launch umask. Apply it before exec, without changing upstream code. */
internal fun paseoDaemonArgv(cli: String, home: String): List<String> =
    listOf("bash", "-c", "umask 077; exec \"\$@\"", "paseo-daemon",
        "node", cli, "daemon", "run", "--home", home)

/** Stable per-environment defaults. All unprivileged guests share Android's loopback. */
internal fun paseoGuestPort(distro: LinuxTerminalRuntime): Int = when (distro) {
    LinuxTerminalRuntime.UBUNTU -> 6800
    LinuxTerminalRuntime.DEBIAN -> 6801
    LinuxTerminalRuntime.ALPINE -> 6802
    LinuxTerminalRuntime.FEDORA -> 6803
    LinuxTerminalRuntime.ROCKY -> 6804
}

/** Create a private config. Migrate only the old managed guest default while stopped. */
internal fun preparePaseoHome(home: File, defaultPort: Int = 6799) {
    require(home.canonicalFile == home.absoluteFile)
    Files.createDirectories(home.toPath())
    require(home.canonicalFile == home.absoluteFile && home.isDirectory)
    Os.chmod(home.absolutePath, 448)
    val config = File(home, "config.json")
    if (!Files.exists(config.toPath(), NOFOLLOW_LINKS)) {
        val initial = JSONObject().put("version", 1)
            .put("daemon", JSONObject().put("listen", "127.0.0.1:$defaultPort")
                .put("relay", JSONObject().put("enabled", false))
                .put("mcp", JSONObject().put("enabled", true).put("injectIntoAgents", true)))
            .put("features", JSONObject().put("webUi", JSONObject().put("enabled", true))
                .put("voiceMode", JSONObject().put("enabled", false)))
        Files.writeString(config.toPath(), initial.toString(2) + "\n", CREATE_NEW)
        Os.chmod(config.absolutePath, 384)
    }
    require(config.canonicalFile == config.absoluteFile && config.isFile)
    if (defaultPort != 6799) {
        val existing = JSONObject(config.readText())
        if (migratePaseoGuestPort(existing, defaultPort)) {
            val lock = File(home, "paseo.pid")
            if (lock.exists()) {
                val pid = runCatching { JSONObject(lock.readText()).optInt("pid", -1) }.getOrDefault(-1)
                check(pid <= 1 || AppRuntimeProcesses.find(pid) == null) {
                    "请先停止旧版 Paseo Daemon，再迁移当前环境监听端口。"
                }
            }
            val stage = Files.createTempFile(home.toPath(), ".config-", ".json")
            try {
                Files.writeString(stage, existing.toString(2) + "\n")
                Os.chmod(stage.toString(), 384)
                Files.move(stage, config.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            } finally { Files.deleteIfExists(stage) }
        }
    }
}

internal fun migratePaseoGuestPort(config: JSONObject, defaultPort: Int): Boolean {
    val daemon = config.optJSONObject("daemon") ?: return false
    if (defaultPort == 6799 || daemon.optString("listen") !in setOf("127.0.0.1:6799", "localhost:6799")) return false
    daemon.put("listen", "127.0.0.1:$defaultPort")
    return true
}
