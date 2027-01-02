package com.agclio.data.local

import android.content.Context
import android.os.Build
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** The deadline timer and successful handshake race for one settlement. */
internal class RuntimeHandshakeDeadline {
    private val state = AtomicInteger(0)
    fun complete(): Boolean = state.compareAndSet(0, 1)
    fun expire(): Boolean = state.compareAndSet(0, 2)
    fun timedOut(): Boolean = state.get() == 2
}

/** Host-native process supervisor. No Termux paths, packages or environment dependencies. */
internal object RustProcessRuntime {
    private const val STARTUP_TIMEOUT_MS = 3_000L
    private const val MAX_REQUEST_BYTES = 256 * 1024
    private val handshakeTimer = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "runtime-core-handshake-timer").apply { isDaemon = true }
    }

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

    @Volatile
    private var cachedPackagedDir: String? = null
    @Volatile
    private var cachedPackagedResult: Boolean = false

    fun packaged(context: Context): Boolean {
        val dir = context.applicationInfo.nativeLibraryDir
        if (dir != null && dir == cachedPackagedDir) return cachedPackagedResult
        val result = executable(context)?.canExecute() == true
        if (dir != null) {
            cachedPackagedResult = result
            cachedPackagedDir = dir
        }
        return result
    }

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
        require(workingDir.isAbsolute) { "Absolute host working directory required" }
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

    private fun startSupervisor(context: Context, workingDir: File, mergeStreams: Boolean, record: File? = null, mode: String = "stdio-v1"): Process {
        val binary = executable(context)?.takeIf { it.canExecute() }
            ?: throw IOException("Rust runtime core is unavailable in this APK")
        val nonce = UUID.randomUUID().toString().replace("-", "")
        val parentPid = android.os.Process.myPid().toString()
        val builder = ProcessBuilder(listOf(binary.absolutePath, mode, nonce, parentPid) +
            listOfNotNull(record?.absolutePath))
            .directory(workingDir)
            .redirectErrorStream(mergeStreams)
        if (mode == "pty-v1") builder.redirectError(File("/dev/null"))
        builder.environment().clear()
        val process = builder.start()
        val deadline = RuntimeHandshakeDeadline()
        val timeoutTask = handshakeTimer.schedule({
            if (deadline.expire()) {
                runCatching { process.destroy() }
                runCatching { process.inputStream.close() }
            }
        }, STARTUP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        try {
            val expected = "AGCLIO/1 $nonce $parentPid\n".toByteArray(Charsets.US_ASCII)
            val actual = ByteArray(expected.size)
            var offset = 0
            while (offset < expected.size) {
                val n = process.inputStream.read(actual, offset, expected.size - offset)
                if (n <= 0) {
                    throw IOException("Rust runtime core did not complete the startup handshake")
                }
                offset += n
            }
            if (!actual.contentEquals(expected)) {
                throw IOException("Rust runtime core startup identity did not match")
            }
            if (!deadline.complete()) {
                throw IOException("Rust runtime core did not complete the startup handshake")
            }
            return process
        } catch (failure: Exception) {
            process.destroy()
            if (deadline.timedOut()) {
                throw IOException("Rust runtime core did not complete the startup handshake", failure)
            }
            throw failure
        } finally {
            deadline.complete()
            timeoutTask.cancel(false)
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
