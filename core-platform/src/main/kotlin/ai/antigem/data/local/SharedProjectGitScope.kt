package ai.antigem.data.local

import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import android.system.Os
import android.system.OsConstants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** Pinned local Linux and strict host/guest mapping for explicit review-only Git operations. */
class SharedProjectGitScope private constructor(
    private val app: Context,
    private val runtime: RuntimeEnvironment.IndependentLinux,
    private val profile: String,
    private val generation: String,
    val directory: String,
    private val directoryIdentity: String,
) {
    fun hostPath(guestPath: String): File {
        val host = checkNotNull(RuntimeEnvironments.guestHostFile(app, runtime, guestPath))
        val strict = File(RustPublicServices.projectPath(app, host.absolutePath, allowRoot = false))
        require(RuntimeEnvironments.projectPathForRuntime(app, runtime, strict.path) == guestPath)
        return strict
    }

    fun identity(guestPath: String): String {
        val stat = Os.lstat(hostPath(guestPath).path)
        require(OsConstants.S_ISDIR(stat.st_mode))
        return "${stat.st_dev}:${stat.st_ino}"
    }

    fun verify() {
        check(!AuthPreferences.isRemoteEndpoint() &&
            AgentPersistentStorage.configuredProfile(app) == profile &&
            RuntimeEnvironments.current(app).id == runtime.id &&
            LinuxMaintenanceTransaction.environmentIdentity(app, runtime.distro) == generation &&
            identity(directory) == directoryIdentity)
    }

    suspend fun git(args: List<String>, cwd: String = directory, timeout: Long = 15): LocalCommandResult =
        withContext(Dispatchers.IO) {
            verify()
            identity(cwd)
            val start = System.nanoTime()
            val command = listOf("git", "--no-optional-locks", "--literal-pathspecs",
                "-c", "core.hooksPath=/dev/null", "-c", "core.fsmonitor=false", "-c", "protocol.allow=never",
                "-c", "submodule.recurse=false") + args
            val process = runtime.start(RuntimeLaunchRequest(command, cwd,
                mapOf("GIT_NO_LAZY_FETCH" to "1", "GIT_TERMINAL_PROMPT" to "0")))
            collectRuntimeCommand(process, start, timeoutSeconds = timeout, trimOutput = false,
                maxOutputBytes = 256 * 1024) {}
        }

    companion object {
        fun capture(context: Context, workspace: String): SharedProjectGitScope {
            val app = context.applicationContext
            check(!AuthPreferences.isRemoteEndpoint())
            val runtime = RuntimeEnvironments.current(app) as? RuntimeEnvironment.IndependentLinux ?: error("Linux required")
            val profile = AgentPersistentStorage.configuredProfile(app)
            val generation = checkNotNull(LinuxMaintenanceTransaction.environmentIdentity(app, runtime.distro))
            val host = RustPublicServices.projectPath(app, workspace.removePrefix("file://"), allowRoot = false)
            val stat = Os.lstat(host)
            require(OsConstants.S_ISDIR(stat.st_mode))
            val guest = RuntimeEnvironments.projectPathForRuntime(app, runtime, host)
            return SharedProjectGitScope(app, runtime, profile, generation, guest, "${stat.st_dev}:${stat.st_ino}")
                .also { it.verify() }
        }
    }
}
