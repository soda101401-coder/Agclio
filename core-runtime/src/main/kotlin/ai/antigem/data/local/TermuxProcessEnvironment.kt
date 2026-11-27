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
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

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

    /** Launch a protocol process with the local runtime environment and separate stdio streams. */
    fun startStdioProcess(
        context: Context,
        argv: List<String>,
        workingDir: File,
        overrides: Map<String, String>,
        redirectErrorStream: Boolean
    ): RuntimeExecutionHandle = RuntimeExecutions.start {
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
        val resolvedArgs = listOf(executable.absolutePath) + argv.drop(1)
        val glibc = executable.isAbsolute && executable.isFile && executable.inputStream().use { input ->
            input.readNBytes(4096).toString(Charsets.ISO_8859_1).contains(GLIBC_LOADER)
        }
        val glibcLib = File(prefix, "glibc/lib")
        val processArgs = if (glibc) {
            val loader = File(glibcLib, GLIBC_LOADER)
            check(loader.canExecute()) { "Local glibc loader unavailable: $loader" }
            listOf(loader.absolutePath, "--library-path", glibcLib.absolutePath) + resolvedArgs
        } else resolvedArgs
        val groupFile = File.createTempFile("runtime-group-", null, context.cacheDir)
        val script = """printf '%s\n' "${'$'}$" > "${'$'}1" || exit 1; shift; exec "${'$'}@" """
        val builder = ProcessBuilder(listOf("/system/bin/setsid", "$bin/bash", "-c", script, "antigem-stdio", groupFile.absolutePath) + processArgs)
            .directory(workingDir)
            .redirectErrorStream(redirectErrorStream)
        builder.environment().apply {
            if (glibc) {
                remove("LD_PRELOAD")
                GLIBC_SIGSYS_SHIM?.let { put("LD_AUDIT", File(glibcLib, it).absolutePath) }
            }
            put("PREFIX", prefix)
            put("HOME", home)
            put("PATH", stdioPath(context))
            put("TMPDIR", getTmpDir(context).absolutePath)
            putAll(overrides)
        }
        return try {
            TermuxStdioProcess(builder.start(), groupFile)
        } catch (failure: Exception) {
            groupFile.delete()
            throw failure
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
        val startTime = System.currentTimeMillis()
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

        val processBuilder = ProcessBuilder(shellBinary, "-c", command)
        if (resolvedWorkingDir != null) {
            val directory = File(resolvedWorkingDir)
            if (directory.isDirectory && directory.canExecute()) {
                processBuilder.directory(directory)
            } else if (workingDir != null) {
                return@withContext LocalCommandResult(
                    exitCode = 125,
                    output = "Workspace is unavailable: $directory",
                    durationMs = System.currentTimeMillis() - startTime
                )
            }
        }

        val procEnv = processBuilder.environment()
        procEnv.putAll(env)
        processBuilder.redirectErrorStream(true)

        val output = StringBuilder()
        fun appendLine(bytes: ByteArray) {
            val line = bytes.toString(Charsets.UTF_8).removeSuffix("\r")
            output.appendLine(line)
            onOutputLine?.invoke(line)
        }

        return@withContext try {
            require(timeoutSeconds > 0) { "Process timeout must be positive" }
            val execution = if (context != null && TermuxStdioBackends.rustSelected(context)) {
                startStdioProcess(context, listOf(shellBinary, "-c", command),
                    processBuilder.directory() ?: getHomeDir(context), env, redirectErrorStream = true)
            } else null
            val process = execution?.process ?: processBuilder.start()
            try {
                process.outputStream.close()
                val input = process.inputStream
                val line = ByteArrayOutputStream()
                val buffer = ByteArray(4096)
                val startNanos = System.nanoTime()
                val timeoutNanos = TimeUnit.SECONDS.toNanos(timeoutSeconds)
                while (System.nanoTime() - startNanos < timeoutNanos) {
                    val available = input.available()
                    if (available == 0) {
                        if (!process.isAlive) break
                        delay(20)
                        continue
                    }
                    val read = input.read(buffer, 0, minOf(buffer.size, available))
                    if (read < 0) break
                    for (index in 0 until read) {
                        if (buffer[index] == '\n'.code.toByte()) {
                            appendLine(line.toByteArray())
                            line.reset()
                        } else {
                            line.write(buffer[index].toInt())
                        }
                    }
                }
                if (line.size() > 0) appendLine(line.toByteArray())
                val timedOut = process.isAlive
                if (timedOut) output.appendLine("[Process timed out after ${timeoutSeconds}s]")
                LocalCommandResult(
                    exitCode = if (timedOut) 124 else process.exitValue(),
                    output = output.toString().trim(),
                    durationMs = System.currentTimeMillis() - startTime
                )
            } finally {
                if (process.isAlive) {
                    if (execution != null) execution.terminateTree() else process.destroyForcibly()
                }
                process.inputStream.close()
            }
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            Log.e(TAG, "Command execution error", failure)
            LocalCommandResult(
                exitCode = 1,
                output = "Execution failed: ${failure.localizedMessage ?: failure.message}",
                durationMs = System.currentTimeMillis() - startTime
            )
        }
    }

    suspend fun executeScriptLive(
        context: Context,
        scriptName: String,
        args: List<String> = emptyList(),
        onLogLine: (String) -> Unit
    ): LocalCommandResult = withContext(Dispatchers.IO) {
        val startTime = System.currentTimeMillis()
        val binDir = getBinDir(context)
        val prefixDir = getPrefixDir(context)
        val homeDir = getHomeDir(context)
        val tmpDir = getTmpDir(context)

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
            return@withContext LocalCommandResult(1, msg, System.currentTimeMillis() - startTime)
        }
        scriptFile.setExecutable(true, false)

        val bashPath = when {
            File(binDir, "bash").exists() -> File(binDir, "bash").absolutePath
            File(prefixDir, "bin/bash").exists() -> File(prefixDir, "bin/bash").absolutePath
            File(binDir, "sh").exists() -> File(binDir, "sh").absolutePath
            else -> "sh"
        }

        val cmdList = mutableListOf(bashPath, scriptFile.absolutePath)
        cmdList.addAll(args)

        val pb = ProcessBuilder(cmdList)
        pb.directory(homeDir)
        val env = pb.environment()
        env["PREFIX"] = prefixDir.absolutePath
        env["HOME"] = homeDir.absolutePath
        env["TMPDIR"] = tmpDir.absolutePath
        env["PATH"] = "${homeDir.absolutePath}/.local/bin:${binDir.absolutePath}:${prefixDir.absolutePath}/bin:/system/bin:/system/xbin"
        env["TERM"] = "xterm-256color"
        env["COLORTERM"] = "truecolor"
        env["LANG"] = "en_US.UTF-8"

        pb.redirectErrorStream(true)
        val process = pb.start()
        try {
            val outputBuilder = StringBuilder()
            val reader = BufferedReader(InputStreamReader(process.inputStream))
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                val currentLine = line ?: continue
                outputBuilder.appendLine(currentLine)
                withContext(Dispatchers.Main) {
                    onLogLine(currentLine)
                }
            }

            val exitCode = process.waitFor()
            LocalCommandResult(
                exitCode = exitCode,
                output = outputBuilder.toString(),
                durationMs = System.currentTimeMillis() - startTime
            )
        } finally {
            if (process.isAlive) {
                try {
                    process.destroyForcibly()
                } catch (_: Exception) {}
            }
        }
    }

    suspend fun executeCommandLive(
        context: Context,
        command: String,
        onLogLine: (String) -> Unit
    ): LocalCommandResult = withContext(Dispatchers.IO) {
        val startTime = System.currentTimeMillis()
        val binDir = getBinDir(context)
        val prefixDir = getPrefixDir(context)
        val homeDir = getHomeDir(context)
        val tmpDir = getTmpDir(context)

        val bashPath = when {
            File(binDir, "bash").exists() -> File(binDir, "bash").absolutePath
            File(prefixDir, "bin/bash").exists() -> File(prefixDir, "bin/bash").absolutePath
            File(binDir, "sh").exists() -> File(binDir, "sh").absolutePath
            else -> "sh"
        }

        val pb = ProcessBuilder(listOf(bashPath, "-c", command))
        pb.directory(homeDir)
        val env = pb.environment()
        env["PREFIX"] = prefixDir.absolutePath
        env["HOME"] = homeDir.absolutePath
        env["TMPDIR"] = tmpDir.absolutePath
        env["PATH"] = "${homeDir.absolutePath}/.local/bin:${binDir.absolutePath}:${prefixDir.absolutePath}/bin:/system/bin:/system/xbin"
        env["DEBIAN_FRONTEND"] = "noninteractive"
        env["TERM"] = "xterm-256color"
        env["COLORTERM"] = "truecolor"
        env["LANG"] = "en_US.UTF-8"

        pb.redirectErrorStream(true)
        val process = pb.start()
        try {
            val outputBuilder = StringBuilder()
            val reader = BufferedReader(InputStreamReader(process.inputStream))
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                val currentLine = line ?: continue
                outputBuilder.appendLine(currentLine)
                withContext(Dispatchers.Main) {
                    onLogLine(currentLine)
                }
            }

            val exitCode = process.waitFor()
            LocalCommandResult(
                exitCode = exitCode,
                output = outputBuilder.toString(),
                durationMs = System.currentTimeMillis() - startTime
            )
        } catch (e: Exception) {
            val msg = "❌ Error executing command: ${e.message}"
            withContext(Dispatchers.Main) { onLogLine(msg) }
            LocalCommandResult(1, msg, System.currentTimeMillis() - startTime)
        } finally {
            if (process.isAlive) {
                try {
                    process.destroyForcibly()
                } catch (_: Exception) {}
            }
        }
    }
}
