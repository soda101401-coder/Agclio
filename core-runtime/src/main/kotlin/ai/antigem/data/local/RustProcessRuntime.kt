package ai.antigem.data.local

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

/** Host-native process supervisor. No Termux paths, packages or environment dependencies. */
internal object RustProcessRuntime {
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

    fun packaged(context: Context): Boolean = executable(context)?.canExecute() == true

    fun start(
        context: Context,
        argv: List<String>,
        workingDir: File,
        environment: Map<String, String>,
        redirectErrorStream: Boolean,
        ownedTree: Boolean,
        recordId: String? = null,
        terminalSize: Pair<Int, Int>? = null,
        environmentLock: File? = null,
        beforeLaunch: (() -> Unit)? = null
    ): RuntimeStdioProcess {
        require(beforeLaunch == null || (ownedTree && recordId != null))
        require(environmentLock == null || (ownedTree && recordId != null))
        require(argv.isNotEmpty() && File(argv.first()).isAbsolute) { "An absolute host executable is required" }
        require(workingDir.isAbsolute && workingDir.isDirectory) { "Missing host working directory" }
        require(File(argv.first()).canExecute()) { "Host executable is unavailable" }
        val request = JSONObject()
            .put("argv", JSONArray(argv))
            .put("env", JSONObject(environment))
            .put("owned_tree", ownedTree)
            .apply {
                terminalSize?.let { (rows, cols) ->
                    require(rows in 1..65535 && cols in 1..65535)
                    put("terminal", JSONObject().put("rows", rows).put("cols", cols))
                }
            }
            .toString().toByteArray(Charsets.UTF_8)
        require(request.size <= MAX_REQUEST_BYTES) { "Rust runtime launch request is too large" }

        val record = recordId?.let {
            if (terminalSize == null) RustTerminalRuntime.createStdioRecord(context, it, environmentLock)
            else RustTerminalRuntime.createPtyRecord(context, it, environmentLock)
        }
        val process = startSupervisor(context, workingDir, redirectErrorStream, record,
            if (terminalSize == null) "stdio-v1" else "pty-v1")
        val handle = RustStdioProcess(process, recordId)
        try {
            // Admission happens after the supervisor handshake, before any CLI can launch.
            beforeLaunch?.invoke()
            // The launch frame is consumed once; subsequent traffic follows the selected transport.
            DataOutputStream(process.outputStream).apply {
                writeInt(request.size)
                write(request)
                flush()
            }
            return handle
        } catch (failure: Exception) {
            // Close the frame pipe first: an incomplete launch cannot create
            // a child. Wait for the actual supervisor before releasing any ticket.
            runCatching { process.outputStream.close() }
            handle.terminateTree()
            runCatching { process.waitFor(4, TimeUnit.SECONDS) }
            throw failure
        }
    }

    /** Termux launchers share the same durable ownership regardless of whether
     * the caller is a normal stdio client or a native service handoff. */
    fun startTermuxOwned(
        context: Context, argv: List<String>, workingDir: File,
        environment: Map<String, String>, redirectErrorStream: Boolean,
        recordId: String, beforeLaunch: (() -> Unit)? = null
    ): RuntimeStdioProcess {
        val lease = LinuxEnvironmentLease.useTermux(context)
        try {
            val execution = start(context, argv, workingDir, environment, redirectErrorStream,
                ownedTree = true, recordId = recordId, environmentLock = lease.supervisorUseLock(),
                beforeLaunch = {
                    lease.arm("stdio", recordId, "termux")
                    beforeLaunch?.invoke()
                })
            Thread({
                try {
                    val code = execution.process.waitFor()
                    lease.complete(LinuxEnvironmentLease.confirmed(context, recordId, code, true))
                } catch (_: Exception) { lease.close() }
            }, "termux-stdio-lease").apply { isDaemon = true; start() }
            return execution
        } catch (failure: Exception) {
            lease.finishFromRecord(context, recordId, true)
            throw failure
        }
    }

    private fun startSupervisor(context: Context, workingDir: File, mergeStreams: Boolean, record: File? = null, mode: String = "stdio-v1"): Process {
        val binary = executable(context)?.takeIf { it.canExecute() }
            ?: throw IOException("Rust runtime core is unavailable in this APK")
        val nonce = UUID.randomUUID().toString().replace("-", "")
        val parentPid = android.os.Process.myPid().toString()
        val builder = ProcessBuilder(listOf(binary.absolutePath, mode, nonce, parentPid) +
            listOfNotNull(record?.absolutePath))
            .directory(workingDir)
            .redirectErrorStream(mergeStreams)
        if (mode == "pty-v1") builder.redirectError(ProcessBuilder.Redirect.DISCARD)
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

private class RustStdioProcess(override val process: Process, override val persistedId: String?) : RuntimeStdioProcess {
    private val terminated = AtomicBoolean()

    override fun terminateTree() {
        // Android's graceful destroy sends SIGTERM. The supervisor kills and reaps the CLI group.
        if (terminated.compareAndSet(false, true) && process.isAlive) process.destroy()
    }
}
