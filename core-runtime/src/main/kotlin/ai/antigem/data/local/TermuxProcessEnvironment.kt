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

    /** Runtime-only networking: never persist a proxy port or its credentials in profiles. */
    internal fun needsLinuxResolver(elf: RuntimeElf?): Boolean = elf != null && elf.libc != RuntimeLibc.BIONIC

    internal fun networkEnvironment(context: Context, explicit: Map<String, String>,
        needsLinuxResolver: Boolean = false): Map<String, String> {
        if (!LocalEnvironmentManager.isTermuxInstalled(context)) return emptyMap()
        return buildMap {
            // Native Bionic programs use Android DNS. Static Linux/Go and glibc
            // binaries can instead look for /etc/resolv.conf and fall back to ::1:53.
            // Scope the existing Android DNS-backed tunnel to those launches.
            if (needsLinuxResolver && !LinuxHttpsProxy.hasExplicitProxy(explicit)) {
                try {
                    val endpoint = if (RuntimeHostService.isRuntimeProcess(context))
                        LinuxGuestDns.prepareTermuxLaunchProxy(context)
                    else RuntimeHostClient.termuxHttpsProxy(context)
                    putAll(LinuxHttpsProxy.environment(endpoint, explicit))
                } catch (failure: Exception) {
                    Log.w(TAG, "Android HTTPS transport unavailable: " + failure.javaClass.simpleName)
                }
            }
            try {
                putAll(LinuxGuestCertificates.termuxEnvironment(getPrefixDir(context), explicit))
            } catch (failure: Exception) {
                Log.w(TAG, "Termux CA bundle unavailable: " + failure.javaClass.simpleName)
            }
        }
    }

    // A persisted login profile must not contain the PID of the installer.
    fun profileExports(context: Context): String = variables(context)
        .filterKeys { it != "TERMUX_APP_PID" }
        .entries.joinToString("\n") { (name, value) ->
            "export $name='" + value.replace("'", "'\"'\"'") + "'"
        }

    private fun stdioPath(context: Context): String {
        val home = getHomeDir(context).absolutePath
        val bin = getBinDir(context).absolutePath
        return "${SharedTools.cliHomePath(home)}:$bin:$bin/applets:/system/bin:/system/xbin"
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
                ?: throw RuntimeExecutableNotFound(name)
        }
        require(executable.isFile && executable.canExecute()) { "Executable not accessible: $executable" }
        return SharedTools.termuxManagedPayload(context, executable) ?: executable.absoluteFile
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

        fun shellExec(forwardArguments: Boolean = false): String {
            fun quote(value: String) = "'" + value.replace("'", "'\\''") + "'"
            return buildString {
                append("unset LD_PRELOAD LD_AUDIT; ")
                audit?.let { append("export LD_AUDIT=").append(quote(it)).append("; ") }
                append("exec ").append(argv.joinToString(" ", transform = ::quote))
                if (forwardArguments) append(" \"${'$'}@\"")
            }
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

    /** Single unified Termux launch-plan builder for Agents, stdio, and background tasks. */
    internal fun launchPlan(context: Context, request: RuntimeLaunchRequest): LocalPtyLaunch {
        val cwd = File(request.workingDirectory ?: getHomeDir(context).absolutePath)
        val defaults = buildMap {
            val loader = File(LocalEnvironmentManager.getLibDir(context), "libtermux-exec.so")
            if (loader.isFile) put("LD_PRELOAD", loader.absolutePath)
            put("PATH", stdioPath(context))
        }
        val mergedOverrides = defaults + request.environment
        val binary = resolveStdioExecutable(context, request.argv.first(), cwd, mergedOverrides)
        val glibc = glibcStdioPlan(context, binary, request.argv.drop(1))
        val args = glibc?.argv ?: (listOf(binary.absolutePath) + request.argv.drop(1))
        val env = (variables(context) + networkEnvironment(context, mergedOverrides,
            needsLinuxResolver(RuntimeElf.read(binary))) + mergedOverrides).toMutableMap()
        glibc?.sanitize(env)
        return LocalPtyLaunch(
            args.first(),
            cwd.absolutePath,
            args.toTypedArray(),
            env.map { "${it.key}=${it.value}" }.toTypedArray()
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
        val bin = getBinDir(context).absolutePath
        val glibc = glibcStdioPlan(context, executable, argv.drop(1))
        val processArgs = glibc?.argv ?: (listOf(executable.absolutePath) + argv.drop(1))
        val groupFile = File.createTempFile("runtime-group-", null, context.cacheDir)
        val script = """printf '%s\n' "${'$'}$" > "${'$'}1" || exit 1; shift; exec "${'$'}@" """
        val builder = ProcessBuilder(listOf("/system/bin/setsid", "$bin/bash", "-c", script, "antigem-stdio", groupFile.absolutePath) + processArgs)
            .directory(workingDir)
            .redirectErrorStream(redirectErrorStream)
        builder.environment().apply {
            putAll(variables(context))
            putAll(networkEnvironment(context, this + overrides,
                needsLinuxResolver(RuntimeElf.read(executable))))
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
        backend: TermuxStdioBackend? = null
    ): RuntimeExecutionHandle {
        // A bound runtime must never silently switch to the bootstrap launcher.
        if (backend != null) {
            val app = requireNotNull(context)
            val cwd = requireNotNull(directory) { "Termux working directory is unavailable" }
            return RuntimeExecutions.start(runtimeId = "app:termux") {
                backend.start(app, argv, cwd, environment, true)
            }
        }
        // Bootstrap commands need process-tree cleanup and the shared Termux
        // execution lease even before HOME/PREFIX has been fully installed.
        // Only callers without an Android context and unsupported development
        // ABIs retain the direct process launcher.
        if (context != null && TermuxStdioBackends.rustSelected(context)) {
            val cwd = directory ?: context.filesDir.takeUnless {
                LocalEnvironmentManager.isTermuxInstalled(context)
            } ?: throw java.io.IOException("Termux working directory is unavailable")
            return startStdioProcess(context, argv, cwd, environment, redirectErrorStream = true)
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
        onOutputLine: ((String) -> Unit)? = null,
        backend: TermuxStdioBackend? = null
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

        val shellBinary = commandShell(context)

        val directory = resolvedWorkingDir?.let(::File)?.takeIf { it.isDirectory && it.canExecute() }
        if (directory == null && workingDir != null) {
            return@withContext LocalCommandResult(125, "Workspace is unavailable: $workingDir", elapsedRuntimeMillis(startTime))
        }

        return@withContext try {
            require(timeoutSeconds > 0) { "Process timeout must be positive" }
            val execution = startCommand(context, listOf(shellBinary, "-c", command), directory, env, backend)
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
        onLogLine: (String) -> Unit,
        backend: TermuxStdioBackend? = null
    ): LocalCommandResult = withContext(Dispatchers.IO) {
        val startTime = System.nanoTime()
        try {
            // Keep preparation and execution under the same lifetime lease.
            // The supervised subprocess adds its own durable execution ticket.
            LinuxEnvironmentLease.useTermux(context).use {
                val scriptFile = TermuxBridgeAssets.prepareBundledHelper(context, scriptName)
                    ?: File(getBinDir(context), scriptName)
                if (!scriptFile.isFile) {
                    val msg = "❌ Error: Script '$scriptName' not found at ${scriptFile.absolutePath}!"
                    withContext(Dispatchers.Main) { onLogLine(msg) }
                    return@withContext LocalCommandResult(1, msg, elapsedRuntimeMillis(startTime))
                }
                check(scriptFile.canExecute() || scriptFile.setExecutable(true, false)) {
                    "Cannot execute helper: ${scriptFile.absolutePath}"
                }
                runLiveCommand(
                    context, listOf(commandShell(context), scriptFile.absolutePath) + args, startTime,
                    backend = backend, onLogLine = onLogLine
                )
            }
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            val message = "Could not run script '$scriptName': ${failure.message}"
            withContext(Dispatchers.Main) { onLogLine(message) }
            LocalCommandResult(1, message, elapsedRuntimeMillis(startTime))
        }
    }

    suspend fun executeCommandLive(
        context: Context,
        command: String,
        onLogLine: (String) -> Unit,
        backend: TermuxStdioBackend? = null
    ): LocalCommandResult = withContext(Dispatchers.IO) {
        // Long-lived services use their explicit foreground Runtime owner.
        // Ordinary live commands may not detach an untracked child tree.
        runLiveCommand(context, listOf(commandShell(context), "-c", command), System.nanoTime(),
            backend = backend, onLogLine = onLogLine)
    }

    // Keep the normal and streaming launchers on the same shell selection.
    // A broken local shell is reported by the launcher rather than hidden
    // by switching to the Android shell; the latter is for bootstrap only.
    private fun commandShell(context: Context?): String {
        val bin = context?.let(::getBinDir) ?: return "/system/bin/sh"
        val candidates = listOf("bash", "dash", "sh").map { File(bin, it) }
        return (candidates.firstOrNull { it.isFile && it.canExecute() }
            ?: listOf("dash", "bash", "sh").map { File(bin, it) }.firstOrNull(File::exists))
            ?.absolutePath ?: "/system/bin/sh"
    }

    private suspend fun runLiveCommand(
        context: Context,
        argv: List<String>,
        startNanos: Long,
        backend: TermuxStdioBackend?,
        onLogLine: (String) -> Unit
    ): LocalCommandResult {
        val home = getHomeDir(context)
        val environment = variables(context)
        return try {
            val execution = startCommand(context, argv, home, environment, backend)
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
