package ai.antigem.data.agent.paseo

import android.content.Context
import android.system.Os
import ai.antigem.data.local.LinuxEnvironmentManager
import ai.antigem.data.local.LinuxExecutorPreference
import ai.antigem.data.local.LinuxTerminalRuntime
import ai.antigem.data.local.RuntimeEnvironment
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.AppRuntimeProcesses
import ai.antigem.data.local.RuntimeLibc
import ai.antigem.data.local.RustPaseoRuntime
import java.io.File
import java.nio.file.Files

/** Each service installation belongs to its own Linux environment. */
internal class PaseoGuestService(private val context: Context) {
    data class Location(
        val distro: LinuxTerminalRuntime,
        val directory: File,
        val guestRoot: String,
        val home: File,
        val guestHome: String,
    ) {
        fun runtime(context: Context): RuntimeEnvironment =
            RuntimeEnvironments.independentLinux(context, distro, LinuxEnvironmentManager.executorPreference(context, distro))
    }

    fun locationFor(runtime: RuntimeEnvironment): Location? =
        RuntimeEnvironments.independentDistro(runtime)?.let(::location)

    private fun location(distro: LinuxTerminalRuntime): Location? {
        if (distro.libc != RuntimeLibc.GLIBC) return null
        val name = "paseo-${distro.container}"
        val directory = LinuxEnvironmentManager.serviceDirectory(context, distro, name) ?: return null
        val persistentHome = ai.antigem.data.local.AgentPersistentStorage.hostAgentDir(
            context,
            ai.antigem.data.local.AgentPersistentStorage.AgentScope.PASEO,
        )
        val legacyState = File(directory, "state")
        if (legacyState.isDirectory) {
            ai.antigem.data.local.AgentPersistentStorage.migrateDirectoryNonDestructive(
                context = context,
                sourceDir = legacyState,
                targetDir = persistentHome,
                sourceKey = "linux:${distro.container}:paseo-service:${ai.antigem.data.local.AgentPersistentStorage.DEFAULT_PROFILE}",
            )
        }
        val guestHome = "${ai.antigem.data.local.AgentPersistentStorage.GUEST_AGENT_DATA}/profiles/${ai.antigem.data.local.AgentPersistentStorage.DEFAULT_PROFILE}/paseo"
        return Location(distro, directory, "/opt/agclio/services/$name", persistentHome, guestHome)
    }

    // The guest's virtual UID is not the Android kernel UID.
    fun ownsDaemon(location: Location, lockUid: Int, process: AppRuntimeProcesses.Entry): Boolean {
        if (lockUid < 0 || process.environment("AGCLIO_PASEO_GUEST_UID")?.toIntOrNull() != lockUid) return false
        return RustPaseoRuntime.owns(location.runtime(context).id, location.home, process.pid)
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

    suspend fun <T> start(location: Location, ready: () -> T): T {
        val runtime = location.runtime(context)
        return RuntimeEnvironments.withUse(runtime) {
            val installed = release(location) ?: error("Linux Paseo service is not installed.")
            require(location.home.canonicalFile == location.home.absoluteFile)
            val cli = installed.cli.relativeTo(location.directory).invariantSeparatorsPath
            RustPaseoRuntime.start(context, runtime,
                paseoDaemonArgv("${location.guestRoot}/$cli", location.guestHome),
                location.home, location.guestHome, paseoStartupLog(context, "guest-${location.distro.container}"),
                paseoGuestPort(location.distro), ready)
        }
    }

    private fun prepareDirectory(directory: File) {
        require(directory.canonicalFile == directory.absoluteFile)
        Files.createDirectories(directory.toPath())
        require(directory.canonicalFile == directory.absoluteFile && directory.isDirectory)
        Os.chmod(directory.absolutePath, 448)
    }

}

/** The official PID lock is created with open("wx"), so its privacy depends
 * on the launch umask. Apply it before exec, without changing upstream code. */
internal fun paseoDaemonArgv(cli: String, home: String): List<String> =
    listOf("bash", "-c", "umask 077; export AGCLIO_PASEO_GUEST_UID=\"\$UID\"; exec \"\$@\"", "paseo-daemon",
        "node", cli, "daemon", "run", "--home", home)

/** Stable per-environment defaults. All unprivileged guests share Android's loopback. */
internal fun paseoGuestPort(distro: LinuxTerminalRuntime): Int = when (distro) {
    LinuxTerminalRuntime.UBUNTU -> 6800
    LinuxTerminalRuntime.DEBIAN -> 6801
    LinuxTerminalRuntime.ALPINE -> 6802
    LinuxTerminalRuntime.FEDORA -> 6803
    LinuxTerminalRuntime.ROCKY -> 6804
}
