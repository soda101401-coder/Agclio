package ai.antigem.data.local

import ai.antigem.data.local.LocalEnvironmentManager.GLIBC_LOADER
import ai.antigem.data.local.LocalEnvironmentManager.GLIBC_SIGSYS_SHIM
import ai.antigem.data.local.LocalEnvironmentManager.getBinDir
import ai.antigem.data.local.LocalEnvironmentManager.getHomeDir
import ai.antigem.data.local.LocalEnvironmentManager.getPrefixDir
import ai.antigem.data.local.LocalEnvironmentManager.getTmpDir
import android.content.Context
import android.system.Os
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

private class TermuxStdioProcess(override val process: Process, private val groupFile: File) : RuntimeStdioProcess {
    private val terminated = java.util.concurrent.atomic.AtomicBoolean()
    override fun terminateTree() {
        if (!terminated.compareAndSet(false, true)) return
        val group = runCatching { groupFile.readText().trim().toIntOrNull() }.getOrNull()
        try {
            if (group != null && group > 1) Os.kill(-group, android.system.OsConstants.SIGKILL)
        } catch (failure: android.system.ErrnoException) {
            if (failure.errno != android.system.OsConstants.ESRCH) Log.w("StdioProcess", "Could not stop process group", failure)
        } finally {
            if (process.isAlive) process.destroyForcibly()
            groupFile.delete()
        }
    }
}

internal object TermuxProcessEnvironment {
    private const val TAG = "TermuxProcessEnvironment"

    fun variables(context: Context): Map<String, String> = buildMap {
        put("PREFIX", getPrefixDir(context).absolutePath)
        put("HOME", getHomeDir(context).absolutePath)
        put("PATH", stdioPath(context))
        put("TMPDIR", getTmpDir(context).absolutePath)
        put("TERM", "xterm-256color")
        put("COLORTERM", "truecolor")
        put("TERMUX_VERSION", "0.118.0")
        put("TERMUX_MAIN_PACKAGE_NAME", context.packageName)
        put("TERMUX_APK_RELEASE", "GITHUB")
        put("TERMUX_APP_PID", android.os.Process.myPid().toString())
        put("ANDROID_DATA", "/data")
        put("ANDROID_ROOT", "/system")
        put("LANG", "en_US.UTF-8")
        put("LC_ALL", "en_US.UTF-8")
    }

    private fun stdioPath(context: Context): String {
        val home = getHomeDir(context).absolutePath
        val bin = getBinDir(context).absolutePath
        return "$home/.local/bin:$bin:$bin/applets:/system/bin:/system/xbin"
    }

    fun resolveStdioExecutable(context: Context, name: String, workingDir: File, overrides: Map<String, String>): File {
        require(name.isNotBlank())
        require(workingDir.isDirectory) { "Workspace does not exist: $workingDir" }
        val path = overrides["PATH"] ?: stdioPath(context)
        val executable = if ('/' in name) {
            File(name).let { if (it.isAbsolute) it else File(workingDir, name) }
        } else {
            path.split(':').asSequence()
                .map { File(if (File(it).isAbsolute) File(it) else File(workingDir, it), name) }
                .firstOrNull { it.isFile && it.canExecute() }
                ?: throw java.io.IOException("Executable not found: $name")
        }
        require(executable.isFile && executable.canExecute()) { "Executable not accessible: $executable" }
        return executable.absoluteFile
    }

    /**
     * The bundled glibc loader is a launch detail, not a separate supervisor.
     * Keep the same validated argv and libc-specific environment in both backends.
     */
    internal data class GlibcStdioPlan(val argv: List<String>, val audit: String?) {
        fun sanitize(environment: MutableMap<String, String>) {
            // Apply after caller overrides so Bionic termux-exec cannot leak back in.
            environment.remove("LD_PRELOAD")
            environment.remove("LD_AUDIT")
            audit?.let { environment["LD_AUDIT"] = it }
        }
    }

    internal fun glibcStdioPlan(context: Context, executable: File, arguments: List<String>): GlibcStdioPlan? {
        val elf = runCatching { RuntimeElf.read(executable) }.getOrNull()
        if (elf?.libc != RuntimeLibc.GLIBC) {
            // Preserve the previous conservative rejection of ambiguous glibc launchers;
            // never feed a shell script or malformed ELF directly to ld-linux.
            if (isGlibcExecutable(executable)) throw java.io.IOException("Cannot validate glibc executable")
            return null
        }
        check(elf.abi in android.os.Build.SUPPORTED_ABIS) { "glibc executable ABI is incompatible" }
        val lib = File(getPrefixDir(context), "glibc/lib")
        val loader = File(lib, GLIBC_LOADER)
        check(loader.isFile && loader.canExecute() && loader.canonicalFile.parentFile == lib.canonicalFile) {
            "Local glibc loader unavailable or redirected"
        }
        val loaderElf = RuntimeElf.read(loader)
        check(loaderElf != null && loaderElf.abi == elf.abi && loaderElf.interpreter == null) {
            "Local glibc loader ABI is incompatible"
        }
        val audit = GLIBC_SIGSYS_SHIM?.let { name ->
            val shim = File(lib, name)
            check(shim.isFile && shim.canonicalFile.parentFile == lib.canonicalFile &&
                RuntimeElf.read(shim)?.abi == elf.abi) { "Local glibc syscall compatibility shim unavailable" }
            shim.absolutePath
        }
        return GlibcStdioPlan(
            listOf(loader.absolutePath, "--library-path", lib.absolutePath, executable.absolutePath) + arguments, audit
        )
    }

    /** Launch a protocol process with the local runtime environment and separate stdio streams. */
    fun startStdioProcess(
        context: Context,
        argv: List<String>,
        workingDir: File,
        overrides: Map<String, String>,
        redirectErrorStream: Boolean
    ): RuntimeExecutionHandle = RuntimeExecutions.start(runtimeId = "app:termux") {
        TermuxStdioBackends.selected(context).start(context, argv, workingDir, overrides, redirectErrorStream)
    }

    fun startLegacyStdioProcess(
        context: Context, argv: List<String>, workingDir: File,
        overrides: Map<String, String>, redirectErrorStream: Boolean
    ): RuntimeStdioProcess {
        val executable = resolveStdioExecutable(context, argv.first(), workingDir, overrides)
        val prefix = getPrefixDir(context).absolutePath
        val home = getHomeDir(context).absolutePath
        val bin = getBinDir(context).absolutePath
        val glibc = glibcStdioPlan(context, executable, argv.drop(1))
        val processArgs = glibc?.argv ?: (listOf(executable.absolutePath) + argv.drop(1))
        val groupFile = File.createTempFile("runtime-group-", null, context.cacheDir)
        val script = """printf '%s\n' "${'$'}$" > "${'$'}1" || exit 1; shift; exec "${'$'}@" """
        val builder = ProcessBuilder(listOf("/system/bin/setsid", "$bin/bash", "-c", script, "antigem-stdio", groupFile.absolutePath) + processArgs)
            .directory(workingDir)
            .redirectErrorStream(redirectErrorStream)
        builder.environment().apply {
            put("PREFIX", prefix)
            put("HOME", home)
            put("PATH", stdioPath(context))
            put("TMPDIR", getTmpDir(context).absolutePath)
            putAll(overrides)
            glibc?.sanitize(this)
        }
        return try {
            TermuxStdioProcess(builder.start(), groupFile)
        } catch (failure: Exception) {
            groupFile.delete()
            throw failure
        }
    }

    private fun startCommand(
        context: Context?,
        argv: List<String>,
        directory: File?,
        environment: Map<String, String>,
        backendOwned: Boolean
    ): RuntimeExecutionHandle {
        if (backendOwned && context != null && directory != null &&
            LocalEnvironmentManager.isTermuxInstalled(context) && TermuxStdioBackends.rustSelected(context)
        ) {
            return startStdioProcess(context, argv, directory, environment, redirectErrorStream = true)
        }
        return RuntimeExecutions.start {
            val builder = ProcessBuilder(argv).directory(directory).redirectErrorStream(true)
            builder.environment().putAll(environment)
            val launched = builder.start()
            object : RuntimeStdioProcess {
                override val process = launched
                override fun terminateTree() { if (process.isAlive) process.destroyForcibly() }
            }
        }
    }

    suspend fun executeCommand(
        command: String,
        context: Context? = null,
        workingDir: String? = null,
        customEnv: Map<String, String>? = null,
        timeoutSeconds: Long = 60,
        onOutputLine: ((String) -> Unit)? = null
    ): LocalCommandResult = withContext(Dispatchers.IO) {
        val startTime = System.nanoTime()
        val env = mutableMapOf<String, String>()

        var resolvedWorkingDir = workingDir
        if (context != null) {
            env.putAll(variables(context))
            if (resolvedWorkingDir == null) resolvedWorkingDir = getHomeDir(context).absolutePath
        }

        if (customEnv != null) {
            env.putAll(customEnv)
        }

        val shellBinary = if (context != null) {
            val localBash = File(getBinDir(context), "bash")
            val localDash = File(getBinDir(context), "dash")
            val localSh = File(getBinDir(context), "sh")
            when {
                localBash.exists() && localBash.canExecute() -> localBash.absolutePath
                localDash.exists() && localDash.canExecute() -> localDash.absolutePath
                localSh.exists() && localSh.canExecute() -> localSh.absolutePath
                localDash.exists() -> localDash.absolutePath
                localBash.exists() -> localBash.absolutePath
                localSh.exists() -> localSh.absolutePath
                else -> "/system/bin/sh"
            }
        } else {
            "/system/bin/sh"
        }

        val directory = resolvedWorkingDir?.let(::File)?.takeIf { it.isDirectory && it.canExecute() }
        if (directory == null && workingDir != null) {
            return@withContext LocalCommandResult(125, "Workspace is unavailable: $workingDir", elapsedRuntimeMillis(startTime))
        }

        return@withContext try {
            require(timeoutSeconds > 0) { "Process timeout must be positive" }
            val execution = startCommand(context, listOf(shellBinary, "-c", command), directory, env, backendOwned = true)
            collectRuntimeCommand(execution, startTime, timeoutSeconds, trimOutput = true) { onOutputLine?.invoke(it) }
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            Log.e(TAG, "Command execution error", failure)
            LocalCommandResult(
                exitCode = 1,
                output = "Execution failed: ${failure.localizedMessage ?: failure.message}",
                durationMs = elapsedRuntimeMillis(startTime)
            )
        }
    }

    suspend fun executeScriptLive(
        context: Context,
        scriptName: String,
        args: List<String> = emptyList(),
        onLogLine: (String) -> Unit
    ): LocalCommandResult = withContext(Dispatchers.IO) {
        val startTime = System.nanoTime()
        val binDir = getBinDir(context)
        val prefixDir = getPrefixDir(context)

        // Find script binary
        var scriptFile = File(binDir, scriptName)
        if (!scriptFile.exists() || !scriptFile.canExecute()) {
            val usrBinFile = File(prefixDir, "bin/$scriptName")
            if (usrBinFile.exists() && usrBinFile.canExecute()) {
                scriptFile = usrBinFile
            }
        }

        if (!scriptFile.exists()) {
            val msg = "❌ Error: Script '$scriptName' not found at ${scriptFile.absolutePath}!"
            withContext(Dispatchers.Main) { onLogLine(msg) }
            return@withContext LocalCommandResult(1, msg, elapsedRuntimeMillis(startTime))
        }
        scriptFile.setExecutable(true, false)

        runLiveCommand(
            context, listOf(liveShell(context), scriptFile.absolutePath) + args, startTime,
            backendOwned = true, onLogLine = onLogLine
        )
    }

    suspend fun executeCommandLive(
        context: Context,
        command: String,
        onLogLine: (String) -> Unit
    ): LocalCommandResult = withContext(Dispatchers.IO) {
        // This entry point also starts caller-owned services such as the Paseo daemon.
        // Preserve their process ownership while sharing the command lifecycle.
        runLiveCommand(context, listOf(liveShell(context), "-c", command), System.nanoTime(),
            backendOwned = false, onLogLine = onLogLine)
    }

    private fun liveShell(context: Context): String {
        val prefix = getPrefixDir(context)
        val bin = getBinDir(context)
        return listOf(File(bin, "bash"), File(prefix, "bin/bash"), File(bin, "sh"))
            .firstOrNull(File::exists)?.absolutePath ?: "sh"
    }

    private suspend fun runLiveCommand(
        context: Context,
        argv: List<String>,
        startNanos: Long,
        backendOwned: Boolean,
        onLogLine: (String) -> Unit
    ): LocalCommandResult {
        val home = getHomeDir(context)
        val bin = getBinDir(context)
        val prefix = getPrefixDir(context)
        val environment = mapOf(
            "PREFIX" to prefix.absolutePath,
            "HOME" to home.absolutePath,
            "TMPDIR" to getTmpDir(context).absolutePath,
            "PATH" to "${home.absolutePath}/.local/bin:${bin.absolutePath}:${prefix.absolutePath}/bin:/system/bin:/system/xbin",
            "TERM" to "xterm-256color",
            "COLORTERM" to "truecolor",
            "LANG" to "en_US.UTF-8"
        ).let { if (backendOwned) it else it + ("DEBIAN_FRONTEND" to "noninteractive") }
        return try {
            val execution = startCommand(context, argv, home, environment, backendOwned)
            collectRuntimeCommand(execution, startNanos, timeoutSeconds = null, trimOutput = false) {
                withContext(Dispatchers.Main) { onLogLine(it) }
            }
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            val message = "❌ Error executing command: ${failure.message}"
            withContext(Dispatchers.Main) { onLogLine(message) }
            LocalCommandResult(1, message, elapsedRuntimeMillis(startNanos))
        }
    }

    internal fun isGlibcExecutable(executable: File): Boolean =
        executable.inputStream().use {
            it.readNBytes(4096).toString(Charsets.ISO_8859_1).contains(GLIBC_LOADER)
        }
}
