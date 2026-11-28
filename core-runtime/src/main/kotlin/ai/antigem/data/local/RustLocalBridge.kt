package ai.antigem.data.local

import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

/** Explicit local probe for the Rust bridge before switching any existing server routes. */
object RustLocalBridge {
    private const val LIBRARY = "libagclio_local_bridge.so"
    private const val PROTOCOL = "agclio-bridge-v1"
    private const val READY_LIMIT = 1024

    class Session internal constructor(
        val baseUrl: String,
        val authHeaderName: String,
        private val handle: RuntimeExecutionHandle
    ) : AutoCloseable {
        private val closing = AtomicBoolean()
        val isAlive: Boolean get() = !closing.get() && handle.process.isAlive

        override fun close() {
            if (!closing.compareAndSet(false, true)) return
            try {
                handle.process.outputStream.close()
                if (handle.process.waitFor(2, TimeUnit.SECONDS)) return
            } finally {
                if (handle.process.isAlive) handle.terminateTree()
            }
        }
    }

    fun packaged(context: Context): Boolean = RustProcessRuntime.packaged(context) && executable(context).canExecute()

    class OpenCodeUpstream(val port: Int, val passwordFile: File) {
        init {
            require(port in 1..65535) { "Invalid OpenCode port" }
            require(passwordFile.isAbsolute && passwordFile.isFile) { "Missing OpenCode password file" }
        }
    }

    class LegacyGoUpstream(val port: Int, val tokenFile: File) {
        init {
            require(port in 1..65535) { "Invalid Go Bridge port" }
            require(tokenFile.isAbsolute && tokenFile.isFile) { "Missing Go Bridge token file" }
        }
    }

    /** Blocking startup. The caller owns the session and closes it on a worker thread. */
    fun start(
        context: Context,
        workspace: File? = null,
        opencode: OpenCodeUpstream? = null,
        opencodeEndpointFile: File? = null,
        legacyGo: LegacyGoUpstream? = null
    ): Session {
        val app = context.applicationContext
        check(packaged(app)) { "Rust local bridge is unavailable in this APK" }
        require(workspace == null || (workspace.isAbsolute && workspace.isDirectory)) { "Invalid bridge workspace" }
        require(opencodeEndpointFile == null || (opencode == null && opencodeEndpointFile.isAbsolute)) {
            "OpenCode requires one upstream source and an absolute endpoint path"
        }
        val token = AuthPreferences.generateRandomToken()
        val tokenFile = File.createTempFile("rust-bridge-", ".token", app.cacheDir)
        try {
            tokenFile.writeText(token)
            val env = buildMap {
                put("HOME", app.filesDir.absolutePath)
                put("PATH", "/system/bin")
                workspace?.let { put("WORKSPACE_DIR", it.absolutePath) }
            }
            val argv = buildList {
                addAll(listOf(executable(app).absolutePath, "--port", "0", "--token-file", tokenFile.absolutePath))
                opencodeEndpointFile?.let { addAll(listOf("--opencode-endpoint-file", it.absolutePath)) }
                opencode?.let {
                    addAll(listOf("--opencode-port", it.port.toString(), "--opencode-password-file", it.passwordFile.absolutePath))
                }
                legacyGo?.let {
                    addAll(listOf("--legacy-go-port", it.port.toString(), "--legacy-go-token-file", it.tokenFile.absolutePath))
                }
            }
            val handle = RuntimeExecutions.start {
                RustProcessRuntime.start(
                    app,
                    argv,
                    app.filesDir, env, redirectErrorStream = false, ownedTree = true
                )
            }
            try {
                val port = readReadyPort(handle.process)
                val header = AuthPreferences.buildFramedHeader(token)
                return Session("http://127.0.0.1:$port", header, handle)
            } catch (failure: Exception) {
                handle.terminateTree()
                throw failure
            }
        } finally {
            tokenFile.delete()
        }
    }

    private fun executable(context: Context): File = File(context.applicationInfo.nativeLibraryDir, LIBRARY)

    private fun readReadyPort(process: Process): Int {
        val deadline = SystemClock.elapsedRealtime() + 5_000
        val stream = process.inputStream
        val line = ByteArrayOutputStream()
        while (line.size() < READY_LIMIT) {
            if (SystemClock.elapsedRealtime() >= deadline || !process.isAlive) {
                throw IOException("Rust local bridge did not become ready")
            }
            if (stream.available() == 0) {
                Thread.sleep(10)
                continue
            }
            when (val byte = stream.read()) {
                -1 -> throw IOException("Rust local bridge closed its readiness pipe")
                '\n'.code -> {
                    val ready = JSONObject(line.toString(Charsets.UTF_8.name()))
                    val port = ready.optInt("port")
                    if (ready.optString("protocol") != PROTOCOL || ready.optLong("pid") <= 1 || port !in 1..65535) {
                        throw IOException("Invalid Rust local bridge readiness message")
                    }
                    return port
                }
                else -> line.write(byte)
            }
        }
        throw IOException("Rust local bridge readiness message exceeded its limit")
    }
}
