package ai.antigem.data.agent.paseo

import android.content.Context
import android.system.Os
import ai.antigem.data.local.LinuxEnvironmentManager
import ai.antigem.data.local.LinuxExecPolicy
import ai.antigem.data.local.LinuxTerminalRuntime
import ai.antigem.data.local.RuntimeEnvironment
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.RuntimeExecutionHandle
import ai.antigem.data.local.RuntimeLaunchRequest
import ai.antigem.data.local.RuntimeLibc
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE_NEW

/**
 * The selected service environment is pinned on installation, independent of
 * later Agent runtime selections. Android and Linux native npm trees must
 * never be reused across ABI boundaries.
 */
internal class PaseoGuestService(private val context: Context) {
    private val preferences = context.getSharedPreferences("paseo_service_runtime", Context.MODE_PRIVATE)

    data class Location(val distro: LinuxTerminalRuntime, val directory: File, val guestRoot: String) {
        val home: File get() = File(directory, "state")
        val guestHome: String get() = "$guestRoot/state"
        fun runtime(context: Context): RuntimeEnvironment =
            RuntimeEnvironments.independentLinux(context, distro, LinuxExecPolicy.KERNEL_EXEC)
    }

    val pinned: Boolean get() = preferences.contains("linux")
    fun pinnedLocation(): Location? =
        preferences.getString("linux", null)?.let(RuntimeEnvironments::independentDistro)?.let(::location)

    fun selectedLocation(): Location? =
        RuntimeEnvironments.independentDistro(RuntimeEnvironments.current(context))?.let(::location)

    private fun location(distro: LinuxTerminalRuntime): Location? {
        if (distro.libc != RuntimeLibc.GLIBC) return null
        val name = "paseo-${distro.container}"
        val directory = LinuxEnvironmentManager.serviceDirectory(context, distro, name) ?: return null
        return Location(distro, directory, "/opt/agclio/services/$name")
    }

    fun release(location: Location): PaseoManagedInstallation.Release? =
        PaseoManagedInstallation.resolve(location.directory)

    fun prerequisitesReady(location: Location): Boolean =
        PaseoManagedInstallation.prerequisitesReady(location.runtime(context))

    suspend fun install(location: Location, onOutput: (String) -> Unit) =
        RuntimeEnvironments.withUse(location.runtime(context)) {
        prepareDirectory(location.directory)
        prepareDirectory(location.home)
        PaseoManagedInstallation.install(
            context, location.runtime(context), location.directory,
            location.guestRoot, location.guestHome,
            location.directory, location.guestRoot, onOutput,
        )
        check(preferences.edit().putString("linux", RuntimeEnvironments.independentSelection(location.distro)).commit()) {
            "Unable to save the Paseo service environment."
        }
    }

    suspend fun start(location: Location): RuntimeExecutionHandle {
        val runtime = location.runtime(context)
        return RuntimeEnvironments.withUse(runtime) {
        val installed = release(location) ?: error("Linux Paseo service is not installed.")
        prepareDirectory(location.home)
        val config = File(location.home, "config.json")
        if (!Files.exists(config.toPath(), NOFOLLOW_LINKS)) {
            val initial = JSONObject().put("version", 1)
                .put("daemon", JSONObject().put("listen", "127.0.0.1:6799")
                    .put("relay", JSONObject().put("enabled", false))
                    .put("mcp", JSONObject().put("enabled", true).put("injectIntoAgents", true)))
                .put("features", JSONObject().put("webUi", JSONObject().put("enabled", true))
                    .put("voiceMode", JSONObject().put("enabled", false)))
            Files.writeString(config.toPath(), initial.toString(2) + "\n", CREATE_NEW)
            Os.chmod(config.absolutePath, 384)
        }
        require(config.canonicalFile == config.absoluteFile && config.isFile)
        val cli = installed.cli.relativeTo(location.directory).invariantSeparatorsPath
        val handle = runtime.start(RuntimeLaunchRequest(
            listOf("node", "${location.guestRoot}/$cli", "daemon", "run", "--home", location.guestHome),
            workingDirectory = runtime.homePath,
            environment = mapOf("PASEO_HOME" to location.guestHome),
            redirectErrorStream = true
        ))
        handle.process.outputStream.close()
        // The Rust process owner retains the handle. Drain logs without unbounded
        // memory accumulation; Paseo writes its own persistent daemon log.
        outputScope.launch {
            runCatching { handle.process.inputStream.use { stream ->
                val buffer = ByteArray(8192)
                while (stream.read(buffer) >= 0) Unit
            } }
        }
        handle
        }
    }

    private fun prepareDirectory(directory: File) {
        require(directory.canonicalFile == directory.absoluteFile)
        Files.createDirectories(directory.toPath())
        require(directory.canonicalFile == directory.absoluteFile && directory.isDirectory)
        Os.chmod(directory.absolutePath, 448)
    }

    private companion object {
        val outputScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
