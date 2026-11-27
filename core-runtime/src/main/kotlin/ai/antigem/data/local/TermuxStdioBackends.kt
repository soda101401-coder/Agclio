package ai.antigem.data.local

import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import android.os.Build
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal fun interface TermuxStdioBackend {
    fun start(
        context: Context,
        argv: List<String>,
        workingDir: File,
        overrides: Map<String, String>,
        redirectErrorStream: Boolean
    ): RuntimeStdioProcess
}

/** Selection applies to future launches. Each returned process owns its own shutdown path. */
object TermuxStdioBackends {
    private val legacy = TermuxStdioBackend(TermuxProcessEnvironment::startLegacyStdioProcess)

    internal fun selected(context: Context): TermuxStdioBackend =
        if (rustSelected(context)) RustStdioBackend else legacy

    internal fun rustSelected(context: Context): Boolean =
        AuthPreferences.getInstance(context).useRustStdioSync()

    internal fun rustExecutable(context: Context): File? =
        RustStdioBackend.executable(context)?.takeIf(File::canExecute)

    fun rustPackaged(context: Context): Boolean = rustExecutable(context) != null

    internal fun startOwned(
        context: Context,
        argv: List<String>,
        workingDir: File,
        redirectErrorStream: Boolean
    ): RuntimeStdioProcess = RustStdioBackend.start(context, argv, workingDir, emptyMap(), redirectErrorStream, ownedTree = true)

    /** Blocking health check. Use from an IO dispatcher. */
    fun checkRust(context: Context) = RustStdioBackend.checkHealth(context)
}

private object RustStdioBackend : TermuxStdioBackend {
    private const val STARTUP_TIMEOUT_MS = 3_000L
    private const val MAX_REQUEST_BYTES = 256 * 1024

    fun executable(context: Context): File? =
        if (Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a") {
            File(context.applicationInfo.nativeLibraryDir, "libagclio_runtime_core.so")
        } else null

    fun checkHealth(context: Context) {
        val directory = context.filesDir
        val process = startSupervisor(context, directory, false)
        try {
            process.outputStream.close()
            if (!process.waitFor(STARTUP_TIMEOUT_MS, TimeUnit.MILLISECONDS) || process.exitValue() != 0) {
                throw IOException("Rust runtime core did not complete its health check")
            }
        } finally {
            if (process.isAlive) process.destroy()
            process.inputStream.close()
            process.errorStream.close()
        }
    }

    override fun start(
        context: Context,
        argv: List<String>,
        workingDir: File,
        overrides: Map<String, String>,
        redirectErrorStream: Boolean
    ): RuntimeStdioProcess {
        return start(context, argv, workingDir, overrides, redirectErrorStream, ownedTree = false)
    }

    fun start(
        context: Context,
        argv: List<String>,
        workingDir: File,
        overrides: Map<String, String>,
        redirectErrorStream: Boolean,
        ownedTree: Boolean
    ): RuntimeStdioProcess {
        require(argv.isNotEmpty()) { "Missing executable" }
        val executable = TermuxProcessEnvironment.resolveStdioExecutable(context, argv.first(), workingDir, overrides)
        // Phase 1 runs Android/Termux CLIs. The existing wrapper owns glibc compatibility.
        if (TermuxProcessEnvironment.isGlibcExecutable(executable)) {
            throw IOException("Rust stdio requires a Termux/Bionic CLI. Select Go for glibc.")
        }
        val environment = TermuxProcessEnvironment.variables(context) + overrides
        val request = JSONObject()
            .put("argv", JSONArray(listOf(executable.absolutePath) + argv.drop(1)))
            .put("env", JSONObject(environment))
            .put("owned_tree", ownedTree)
            .toString().toByteArray(Charsets.UTF_8)
        require(request.size <= MAX_REQUEST_BYTES) { "Rust runtime launch request is too large" }

        val process = startSupervisor(context, workingDir, redirectErrorStream)
        val handle = RustStdioProcess(process)
        try {
            // The control frame is consumed once. From this point the pipes carry raw CLI stdio.
            DataOutputStream(process.outputStream).apply {
                writeInt(request.size)
                write(request)
                flush()
            }
            return handle
        } catch (failure: Exception) {
            handle.terminateTree()
            throw failure
        }
    }

    private fun startSupervisor(context: Context, workingDir: File, mergeStreams: Boolean): Process {
        val binary = executable(context)?.takeIf { it.canExecute() }
            ?: throw IOException("Rust runtime core is unavailable in this APK")
        val nonce = UUID.randomUUID().toString().replace("-", "")
        val parentPid = android.os.Process.myPid().toString()
        val builder = ProcessBuilder(binary.absolutePath, "stdio-v1", nonce, parentPid)
            .directory(workingDir)
            .redirectErrorStream(mergeStreams)
        builder.environment().clear()
        val process = builder.start()
        try {
            val expected = "AGCLIO/1 $nonce $parentPid\n".toByteArray(Charsets.US_ASCII)
            val deadline = SystemClock.elapsedRealtime() + STARTUP_TIMEOUT_MS
            for (byte in expected) {
                while (process.inputStream.available() == 0) {
                    if (!process.isAlive || SystemClock.elapsedRealtime() >= deadline) {
                        throw IOException("Rust runtime core did not complete the startup handshake")
                    }
                    Thread.sleep(10)
                }
                if (process.inputStream.read() != (byte.toInt() and 0xff)) {
                    throw IOException("Rust runtime core startup identity did not match")
                }
            }
            return process
        } catch (failure: Exception) {
            process.destroy()
            throw failure
        }
    }
}

private class RustStdioProcess(override val process: Process) : RuntimeStdioProcess {
    private val terminated = AtomicBoolean()

    override fun terminateTree() {
        // Android's graceful destroy sends SIGTERM. The supervisor kills and reaps the CLI group.
        if (terminated.compareAndSet(false, true) && process.isAlive) process.destroy()
    }
}
