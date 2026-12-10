package ai.antigem.data.local

import android.content.Context
import android.os.FileObserver
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import android.system.Os
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.json.JSONObject

internal object RustTerminalRuntime {
    private val idPattern = Regex("[0-9a-f]{32}")
    private const val sessionPrefix = "agclio-"

    fun newId(): String = UUID.randomUUID().toString().replace("-", "")

    private fun records(context: Context) = File(context.filesDir, "runtime-pty")
    private fun stdioRecords(context: Context) = File(context.filesDir, "runtime-stdio")

    /** Watch native receipt publication, including atomic status.json replacement.
     * Subscribe before the first read so a concurrent publication cannot be missed. */
    internal suspend fun <T> withReceiptChanges(context: Context, id: String, stdio: Boolean,
        block: suspend (suspend (Long) -> Unit) -> T): T {
        val directory = File(if (stdio) stdioRecords(context) else records(context), id)
        val changes = Channel<Unit>(Channel.CONFLATED)
        val observer = object : FileObserver(directory,
            MOVED_TO or CLOSE_WRITE or DELETE or DELETE_SELF or MOVE_SELF) {
            override fun onEvent(event: Int, path: String?) {
                if (path == "status.json" || path == null) changes.trySend(Unit)
            }
        }
        try {
            observer.startWatching()
            return block { timeout ->
                withTimeoutOrNull(timeout) { changes.receive() }
                Unit
            }
        } finally {
            observer.stopWatching()
            changes.close()
        }
    }

    /** Persist only an app-private lock path, not a guest path or user data. */
    private fun bindEnvironment(context: Context, record: File, environmentLock: File?) {
        if (environmentLock == null) return
        val app = checkNotNull(context.filesDir.canonicalFile.parentFile)
        val leaseRoot = File(app, "no_backup/linux-environment-leases-v1")
        require(leaseRoot == File(context.noBackupFilesDir.canonicalFile, "linux-environment-leases-v1"))
        require(environmentLock.name == "use.lock" && environmentLock.canonicalFile == environmentLock &&
            environmentLock.parentFile?.parentFile == leaseRoot &&
            Files.isRegularFile(environmentLock.toPath(), NOFOLLOW_LINKS))
        val marker = File(record, "environment-use")
        java.nio.channels.FileChannel.open(marker.toPath(), setOf(
            java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE, NOFOLLOW_LINKS
        )).use { channel ->
            val bytes = java.nio.ByteBuffer.wrap(environmentLock.absolutePath.toByteArray(Charsets.UTF_8))
            while (bytes.hasRemaining()) channel.write(bytes)
            channel.force(true)
        }
    }

    fun createStdioRecord(context: Context, id: String, environmentLock: File? = null): File {
        require(idPattern.matches(id))
        val root = stdioRecords(context)
        if (!root.mkdirs() && !Files.isDirectory(root.toPath(), NOFOLLOW_LINKS))
            throw IOException("Could not create stdio record directory")
        require(root.canonicalFile == File(context.filesDir.canonicalFile, root.name))
        return File(root, id).also { Os.mkdir(it.absolutePath, 448); bindEnvironment(context, it, environmentLock) }
    }

    fun createPtyRecord(context: Context, id: String, environmentLock: File? = null): File {
        require(idPattern.matches(id))
        val root = records(context)
        if (!root.mkdirs() && !Files.isDirectory(root.toPath(), NOFOLLOW_LINKS))
            throw IOException("Could not create PTY record directory")
        require(root.canonicalFile == File(context.filesDir.canonicalFile, root.name))
        return File(root, id).also { Os.mkdir(it.absolutePath, 448); bindEnvironment(context, it, environmentLock) }
    }

    // A terminal label (especially LOST) is not a cleanup receipt. Retain
    // evidence until the outer supervisor attests cleanup and its lease is inactive.
    internal fun canPrune(snapshot: PersistedRuntimeExecution?, id: String): Boolean =
        snapshot != null && snapshot.id == id &&
            snapshot.cleanupConfirmed && snapshot.leaseInactive && snapshot.revision >= 3 &&
            snapshot.transport?.let { it in setOf("stdio-v1", "pty-v1", "terminal-v1") } == true &&
            snapshot.confirmsCleanup(id, snapshot.exitCode, snapshot.transport == "stdio-v1")

    internal fun validRecord(directory: File): Boolean =
        idPattern.matches(directory.name) &&
            Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS) &&
            Files.isRegularFile(File(directory, "status.json").toPath(), NOFOLLOW_LINKS)

    private fun recordDirectories(context: Context): List<File> {
        val root = records(context)
        if (!Files.isDirectory(root.toPath(), NOFOLLOW_LINKS)) return emptyList()
        return root.listFiles()?.filter(::validRecord).orEmpty()
    }

    private fun tmux(runtime: RuntimeEnvironment.Termux): File? =
        File(LocalEnvironmentManager.getBinDir(runtime.context), "tmux").takeIf(File::canExecute)

    private fun tmuxSocket(runtime: RuntimeEnvironment.Termux): File =
        File(runtime.temporaryPath, "agclio-pty.sock")

    private fun tmuxArgs(runtime: RuntimeEnvironment.Termux): List<String>? = tmux(runtime)?.let {
        // A client may reconnect to an old server, but may never spawn a new
        // detached server outside Runtime Core's process-tree ownership.
        listOf(it.absolutePath, "-N", "-f", "/dev/null", "-S", tmuxSocket(runtime).absolutePath)
    }

    internal fun foregroundServerPlan(runtime: RuntimeEnvironment.Termux): LocalPtyLaunch {
        val binary = tmux(runtime) ?: throw IOException("Persistent terminal requires tmux")
        val socket = tmuxSocket(runtime)
        check(Files.notExists(socket.toPath(), NOFOLLOW_LINKS)) {
            "Existing tmux socket must be reconnected or explicitly recovered"
        }
        val shell = File(LocalEnvironmentManager.getBinDir(runtime.context), "bash").takeIf(File::canExecute)
            ?.absolutePath ?: "/system/bin/sh"
        val defaults = runtime.processEnvironmentDefaults()
        val env = TermuxProcessEnvironment.variables(runtime.context) +
            TermuxProcessEnvironment.networkEnvironment(runtime.context, defaults) + defaults +
            mapOf("SHELL" to shell)
        return LocalPtyLaunch(binary.absolutePath, runtime.homePath,
            arrayOf(binary.absolutePath, "-D", "-f", "/dev/null", "-S", socket.absolutePath),
            env.map { "${it.key}=${it.value}" }.toTypedArray())
    }

    /** Called by the visible terminal creation path while its creation mutex is held.
     * Reconnect old sessions without starting a replacement daemon. */
    suspend fun ensurePersistentServer(runtime: RuntimeEnvironment.Termux) {
        val args = tmuxArgs(runtime) ?: throw IOException("Persistent terminal requires tmux")
        val socket = tmuxSocket(runtime)
        suspend fun responds(): Boolean {
            val handle = runtime.startStdioProcess(args + listOf("show-options", "-s", "-v", "exit-empty"),
                runtime.homePath, redirectErrorStream = true)
            val result = collectRuntimeCommand(handle, System.nanoTime(), timeoutSeconds = 2, trimOutput = true) {}
            return result.exitCode == 0 && result.output.trim() in setOf("on", "off")
        }
        if (!Files.notExists(socket.toPath(), NOFOLLOW_LINKS)) {
            if (responds()) return
            // Recover only a genuinely stale socket with exclusive admission.
            // Preserve active or unknown legacy sessions and all user files.
            LinuxEnvironmentLease.recoverTermuxTickets(runtime.context)
            LinuxEnvironmentLease.maintenanceDirectory(
                LinuxEnvironmentLease.prepareTermuxPersistenceLease(runtime.context)).use {
                recoverStaleTmuxSocket(runtime.context)
            }
        }
        val request = RuntimeHostClient.startTermuxTmux(runtime.context)
        val ready = kotlinx.coroutines.withTimeoutOrNull(10_000) {
            while (true) {
                val state = RuntimeHostClient.inspect(runtime.context, request)
                if (state != null && !state.phase.active) error(state.detail ?: "tmux server failed to start")
                if (state?.phase == RuntimeHostPhase.RUNNING && Files.exists(socket.toPath(), NOFOLLOW_LINKS)
                    && responds()) return@withTimeoutOrNull true
                kotlinx.coroutines.delay(100)
            }
            @Suppress("UNREACHABLE_CODE")
            false
        }
        check(ready == true) { "tmux startup is unconfirmed; inspect the runtime task before retrying" }
    }

    private fun recoverStaleTmuxSocket(context: Context) {
        val binary = RustProcessRuntime.executable(context)?.takeIf(File::canExecute)
            ?: throw IOException("Rust terminal kernel is unavailable")
        val process = ProcessBuilder(binary.absolutePath, "tmux-recover-socket-v1",
            context.filesDir.canonicalPath).redirectErrorStream(true).apply { environment().clear() }.start()
        try {
            if (!process.waitFor(3, TimeUnit.SECONDS))
                throw IOException("Persistent terminal socket recovery timed out")
            if (process.exitValue() != 0)
                throw IOException("Existing persistent terminal server could not be safely recovered: " +
                    process.inputStream.readNBytes(512).decodeToString().trim())
        } finally {
            if (process.isAlive) process.destroy()
            process.inputStream.close()
            process.errorStream.close()
            process.outputStream.close()
        }
    }

    fun persistentAvailable(runtime: RuntimeEnvironment): Boolean =
        runtime is RuntimeEnvironment.Termux && runtime.isInstalled && RustProcessRuntime.packaged(runtime.context) && tmux(runtime) != null

    suspend fun discover(runtime: RuntimeEnvironment): List<String> {
        if (runtime !is RuntimeEnvironment.Termux || !persistentAvailable(runtime)) return emptyList()
        val args = tmuxArgs(runtime) ?: return emptyList()
        return runTmux(runtime, args + listOf("list-sessions", "-F", "#{session_name}"))
            .lineSequence().filter { it.startsWith(sessionPrefix) }
            .map { it.removePrefix(sessionPrefix) }.filter(idPattern::matches).distinct().sorted().toList()
    }

    suspend fun remove(runtime: RuntimeEnvironment.Termux, id: String) {
        require(idPattern.matches(id))
        val args = tmuxArgs(runtime) ?: return
        runTmux(runtime, args + listOf("kill-session", "-t", "=$sessionPrefix$id"))
    }

    private suspend fun runTmux(runtime: RuntimeEnvironment.Termux, args: List<String>): String {
        val handle = runtime.startStdioProcess(args, runtime.homePath, redirectErrorStream = true)
        val result = collectRuntimeCommand(handle, System.nanoTime(), timeoutSeconds = 2, trimOutput = true) {}
        if (result.exitCode == 124) throw IOException("tmux query timed out")
        return if (result.exitCode == 0) result.output else ""
    }

    fun launch(
        runtime: RuntimeEnvironment.Termux,
        base: LocalPtyLaunch,
        executionId: String,
        persistentId: String?,
        restoring: Boolean,
        environmentLock: File? = null
    ): LocalPtyLaunch {
        require(persistentId == null || environmentLock == null) {
            "A detached tmux session needs its own lifetime ownership"
        }
        val context = runtime.context
        val argv = if (persistentId == null) {
            listOf(base.executable) + base.args
        } else {
            require(idPattern.matches(persistentId))
            val tmux = tmuxArgs(runtime) ?: throw IOException("Persistent terminal requires tmux")
            val target = "$sessionPrefix$persistentId"
            val programArgs = if (restoring) {
                listOf("attach-session", "-t", "=$target")
            } else {
                val shell = base.interactiveShell
                val explicitShell = if (shell == null) emptyList() else
                    listOf("-e", "SHELL=$shell", shell) + base.args.drop(1)
                listOf("new-session", "-d", "-s", target, "-c", base.cwd) + explicitShell +
                    listOf(";", "set-option", "-s", "exit-empty", "on",
                        ";", "attach-session", "-t", "=$target")
            }
            listOf(tmux.first(), "tmux") + tmux.drop(1) + programArgs
        }
        val environment = if (persistentId != null) {
            val shell = File(LocalEnvironmentManager.getBinDir(context), "bash").takeIf(File::canExecute)
                ?.absolutePath ?: "/system/bin/sh"
            (base.environment.filterNot { it.startsWith("SHELL=") } + "SHELL=$shell").toTypedArray()
        } else base.environment
        return wrap(context, base, executionId, argv, environment, persistentId == null, environmentLock)
    }

    fun launchOwned(context: Context, base: LocalPtyLaunch, executionId: String,
        environmentLock: File? = null): LocalPtyLaunch =
        wrap(context, base, executionId, listOf(base.executable) + base.args, base.environment, true, environmentLock)

    private fun wrap(context: Context, base: LocalPtyLaunch, executionId: String, argv: List<String>,
        environment: Array<String>, owned: Boolean, environmentLock: File? = null): LocalPtyLaunch {
        require(idPattern.matches(executionId))
        val binary = RustProcessRuntime.executable(context)?.takeIf(File::canExecute)
            ?: throw IOException("Rust terminal kernel is unavailable")
        val directory = createPtyRecord(context, executionId, environmentLock)
        return LocalPtyLaunch(
            binary.absolutePath, base.cwd,
            (listOf(binary.absolutePath, "terminal-v1", android.os.Process.myPid().toString(),
                directory.absolutePath, if (owned) "owned" else "group") + argv).toTypedArray(),
            environment
        )
    }

    fun pruneRecords(context: Context) {
        val cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(7)
        recordDirectories(context).asSequence()
            .filter { it.lastModified() < cutoff }
            .take(32)
            .forEach { directory ->
                val state = runCatching { inspect(context, directory.name) }
                if (canPrune(state.getOrNull(), directory.name) && validRecord(directory) &&
                    !LinuxEnvironmentLease.hasExecutionTicket(context, directory.name)) {
                    File(directory, "status.json").delete()
                    File(directory, "status.tmp").delete()
                    File(directory, "lease").delete()
                    File(directory, "environment-use").delete()
                    directory.delete()
                }
            }
    }

    fun recentIds(context: Context): List<String> =
        recordDirectories(context).asSequence()
            .sortedByDescending { it.lastModified() }
            .take(64).map { it.name }.toList()

    /** Fresh process status, including a lost lease after an app or supervisor restart. */
    fun inspect(context: Context, id: String): PersistedRuntimeExecution? = inspectIn(context, records(context), id)
    fun inspectStdio(context: Context, id: String): PersistedRuntimeExecution? = inspectIn(context, stdioRecords(context), id)

    /** Only the exclusive environment recovery owner may call this.
     * Native sealing shares the same registration lock as the supervisor. */
    internal fun sealUnstarted(context: Context, id: String, stdio: Boolean): Boolean {
        require(idPattern.matches(id))
        val root = if (stdio) stdioRecords(context) else records(context)
        val directory = File(root, id)
        val expectedRoot = File(context.filesDir.canonicalFile, root.name)
        val canonicalRoot = runCatching { root.canonicalFile }.getOrNull() ?: return false
        if (!Files.isDirectory(root.toPath(), NOFOLLOW_LINKS) || canonicalRoot != expectedRoot ||
            !Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS)) return false
        // Canonicalize the record itself instead of rejecting an otherwise
        // valid app-private path alias (for example /data/data vs /data/user/0).
        val canonicalDirectory = runCatching { directory.canonicalFile }.getOrNull() ?: return false
        if (canonicalDirectory.parentFile != canonicalRoot) return false
        val binary = RustProcessRuntime.executable(context)?.takeIf(File::canExecute) ?: return false
        val process = ProcessBuilder(binary.absolutePath, "session-seal-unstarted-v1",
            canonicalDirectory.absolutePath, if (stdio) "stdio-v1" else "pty-v1")
            .redirectErrorStream(true).apply { environment().clear() }.start()
        try {
            if (!process.waitFor(2, TimeUnit.SECONDS) || process.exitValue() != 0) return false
            val receipt = inspectIn(context, root, id)
            return receipt?.confirmsCleanup(id, 143, stdio) == true
        } finally {
            if (process.isAlive) process.destroy()
            process.inputStream.close()
            process.errorStream.close()
            process.outputStream.close()
        }
    }

    /** Retire a historical ID under the native registration lock without
     * forging a cleanup receipt. Called only by explicit idle recovery. */
    internal fun retireInactive(context: Context, id: String, stdio: Boolean): Boolean {
        require(idPattern.matches(id))
        val root = File(context.filesDir.canonicalFile, if (stdio) "runtime-stdio" else "runtime-pty")
        val directory = File(root, id)
        if (Files.notExists(directory.toPath(), NOFOLLOW_LINKS)) return true
        if (root.canonicalFile != root || directory.canonicalFile != directory ||
            !Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS)) return false
        val binary = RustProcessRuntime.executable(context)?.takeIf(File::canExecute) ?: return false
        val process = ProcessBuilder(binary.absolutePath, "session-retire-inactive-v1", directory.absolutePath)
            .redirectErrorStream(true).apply { environment().clear() }.start()
        try {
            return process.waitFor(2, TimeUnit.SECONDS) && process.exitValue() == 0
        } finally {
            if (process.isAlive) process.destroy()
            process.inputStream.close()
            process.errorStream.close()
            process.outputStream.close()
        }
    }

    private fun inspectIn(context: Context, root: File, id: String): PersistedRuntimeExecution? {
        require(idPattern.matches(id))
        val binary = RustProcessRuntime.executable(context)?.takeIf(File::canExecute) ?: return null
        val directory = File(root, id)
        if (!Files.isDirectory(root.toPath(), NOFOLLOW_LINKS) || !validRecord(directory)) return null
        val process = ProcessBuilder(binary.absolutePath, "session-status-v1", directory.absolutePath)
            .redirectErrorStream(true).apply { environment().clear() }.start()
        try {
            if (!process.waitFor(2, TimeUnit.SECONDS)) throw IOException("Execution status query timed out")
            if (process.exitValue() != 0) throw IOException("Execution status query failed")
            val value = JSONObject(process.inputStream.readNBytes(1024).decodeToString())
            if (value.getString("id") != id) throw IOException("Execution ID mismatch")
            return PersistedRuntimeExecution(
                value.getString("id"),
                RuntimeExecutionPhase.valueOf(value.getString("phase").uppercase(java.util.Locale.ROOT)),
                value.getInt("revision"),
                if (value.isNull("exit_code")) null else value.getInt("exit_code"),
                value.optString("transport").takeIf { it.isNotBlank() },
                value.optBoolean("cleanup_confirmed", false),
                value.optBoolean("lease_inactive", false),
                value.optLong("registered_at_ms").takeIf { it > 0 },
                value.optLong("terminal_at_ms").takeIf { it > 0 }
            )
        } finally {
            if (process.isAlive) process.destroy()
            process.inputStream.close()
            process.errorStream.close()
            process.outputStream.close()
        }
    }
}
