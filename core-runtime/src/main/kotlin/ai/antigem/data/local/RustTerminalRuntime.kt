package ai.antigem.data.local

import android.content.Context
import android.system.Os
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.json.JSONObject

internal object RustTerminalRuntime {
    private val idPattern = Regex("[0-9a-f]{32}")
    private const val sessionPrefix = "agclio-"

    fun newId(): String = UUID.randomUUID().toString().replace("-", "")

    private fun records(context: Context) = File(context.filesDir, "runtime-pty")

    private fun tmux(runtime: RuntimeEnvironment.Termux): File? =
        File(LocalEnvironmentManager.getBinDir(runtime.context), "tmux").takeIf(File::canExecute)

    private fun tmuxArgs(runtime: RuntimeEnvironment.Termux): List<String>? = tmux(runtime)?.let {
        listOf(it.absolutePath, "-f", "/dev/null", "-S", File(runtime.temporaryPath, "agclio-pty.sock").absolutePath)
    }

    fun persistentAvailable(runtime: RuntimeEnvironment): Boolean =
        runtime is RuntimeEnvironment.Termux && TermuxStdioBackends.rustSelected(runtime.context) &&
            TermuxStdioBackends.rustPackaged(runtime.context) && tmux(runtime) != null

    fun discover(runtime: RuntimeEnvironment): List<String> {
        if (runtime !is RuntimeEnvironment.Termux || !persistentAvailable(runtime)) return emptyList()
        val args = tmuxArgs(runtime) ?: return emptyList()
        return runTmux(runtime, args + listOf("list-sessions", "-F", "#{session_name}"))
            .lineSequence().filter { it.startsWith(sessionPrefix) }
            .map { it.removePrefix(sessionPrefix) }.filter(idPattern::matches).distinct().sorted().toList()
    }

    fun remove(runtime: RuntimeEnvironment.Termux, id: String) {
        require(idPattern.matches(id))
        val args = tmuxArgs(runtime) ?: return
        runTmux(runtime, args + listOf("kill-session", "-t", "=$sessionPrefix$id"))
    }

    private fun runTmux(runtime: RuntimeEnvironment.Termux, args: List<String>): String {
        val handle = runtime.startStdioProcess(args, runtime.homePath, redirectErrorStream = true)
        val process = handle.process
        try {
            process.outputStream.close()
            if (!process.waitFor(2, TimeUnit.SECONDS)) throw IOException("tmux query timed out")
            return if (process.exitValue() == 0) process.inputStream.readNBytes(64 * 1024).decodeToString() else ""
        } finally {
            if (process.isAlive) handle.terminateTree()
            process.inputStream.close()
            process.errorStream.close()
        }
    }

    fun launch(
        runtime: RuntimeEnvironment.Termux,
        base: LocalPtyLaunch,
        executionId: String,
        persistentId: String?,
        restoring: Boolean
    ): LocalPtyLaunch {
        val context = runtime.context
        val binary = TermuxStdioBackends.rustExecutable(context)
            ?: throw IOException("Rust terminal kernel is unavailable")
        val root = records(context)
        if (!root.mkdirs() && !root.isDirectory) throw IOException("Could not create runtime directory")
        val directory = File(root, executionId)
        Os.mkdir(directory.absolutePath, 448) // 0700

        val argv = if (persistentId == null) {
            listOf(base.executable) + base.args
        } else {
            require(idPattern.matches(persistentId))
            val tmux = tmuxArgs(runtime) ?: throw IOException("Persistent terminal requires tmux")
            val target = "$sessionPrefix$persistentId"
            val programArgs = if (restoring) {
                listOf("attach-session", "-t", "=$target")
            } else {
                listOf("new-session", "-s", target, "-c", base.cwd)
            }
            listOf(tmux.first(), "tmux") + tmux.drop(1) + programArgs
        }
        val environment = if (persistentId != null) {
            val shell = File(LocalEnvironmentManager.getBinDir(context), "bash").takeIf(File::canExecute)
                ?.absolutePath ?: "/system/bin/sh"
            (base.environment.filterNot { it.startsWith("SHELL=") } + "SHELL=$shell").toTypedArray()
        } else base.environment
        return LocalPtyLaunch(
            binary.absolutePath,
            base.cwd,
            (listOf(binary.absolutePath, "terminal-v1", android.os.Process.myPid().toString(),
                directory.absolutePath, if (persistentId == null) "owned" else "group") + argv).toTypedArray(),
            environment
        )
    }

    fun pruneRecords(context: Context) {
        val cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(7)
        records(context).listFiles().orEmpty().asSequence()
            .filter { idPattern.matches(it.name) && it.lastModified() < cutoff }
            .take(32)
            .forEach { directory ->
                val state = runCatching { inspect(context, directory.name) }
                if (state.isSuccess && state.getOrNull()?.phase !in setOf("running", "launching")) {
                    File(directory, "status.json").delete()
                    File(directory, "status.tmp").delete()
                    File(directory, "lease").delete()
                    directory.delete()
                }
            }
    }

    fun recentIds(context: Context): List<String> =
        records(context).listFiles().orEmpty().asSequence()
            .filter { idPattern.matches(it.name) && File(it, "status.json").isFile }
            .sortedByDescending { it.lastModified() }
            .take(64).map { it.name }.toList()

    /** Fresh process status, including a lost lease after an app or supervisor restart. */
    fun inspect(context: Context, id: String): PersistedRuntimeExecution? {
        require(idPattern.matches(id))
        val binary = TermuxStdioBackends.rustExecutable(context) ?: return null
        val directory = File(records(context), id)
        if (!File(directory, "status.json").isFile) return null
        val process = ProcessBuilder(binary.absolutePath, "session-status-v1", directory.absolutePath)
            .redirectErrorStream(true).apply { environment().clear() }.start()
        try {
            if (!process.waitFor(2, TimeUnit.SECONDS)) throw IOException("Execution status query timed out")
            if (process.exitValue() != 0) throw IOException("Execution status query failed")
            val value = JSONObject(process.inputStream.readNBytes(1024).decodeToString())
            return PersistedRuntimeExecution(
                value.getString("id"), value.getString("phase"), value.getInt("revision"),
                if (value.isNull("exit_code")) null else value.getInt("exit_code")
            )
        } finally {
            if (process.isAlive) process.destroy()
            process.inputStream.close()
            process.errorStream.close()
            process.outputStream.close()
        }
    }
}
