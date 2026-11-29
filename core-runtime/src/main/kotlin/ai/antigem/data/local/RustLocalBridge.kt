package ai.antigem.data.local

import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject

/** Explicit local probe for the Rust bridge before switching any existing server routes. */
object RustLocalBridge {
    private const val LIBRARY = "libagclio_local_bridge.so"
    private const val PROTOCOL = "agclio-bridge-v1"
    private const val READY_LIMIT = 1024

    class Session internal constructor(
        val baseUrl: String,
        val authHeaderName: String,
        val upstreamPid: Long?,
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

    fun start(
        context: Context,
        workspace: File? = null,
        opencode: OpenCodeUpstream? = null,
        opencodeEndpointFile: File? = null,
        legacyGo: LegacyGoUpstream? = null
    ): Session = startBridge(context, workspace, opencode, opencodeEndpointFile, legacyGo, null)

    internal fun startCodex(
        context: Context, plan: LocalPtyLaunch, executable: String, guestCodexHome: String, hostCodexHome: File,
    ): Session {
        val file = File.createTempFile("codex-launch-", ".json", context.cacheDir)
        try {
            file.writeText(JSONObject()
                .put("argv", JSONArray(listOf(plan.executable) + plan.args.drop(1)))
                .put("cwd", plan.cwd)
                .put("env", JSONObject(plan.environment.associate {
                    it.substringBefore('=') to it.substringAfter('=')
                }))
                .put("label", executable)
                .put("rollout", JSONObject().put("guest", guestCodexHome).put("host", hostCodexHome.absolutePath))
                .toString())
            return startBridge(context, codexLaunch = file)
        } finally {
            file.delete()
        }
    }

    /** Blocking startup. The caller owns the session and closes it on a worker thread. */
    private fun startBridge(
        context: Context,
        workspace: File? = null,
        opencode: OpenCodeUpstream? = null,
        opencodeEndpointFile: File? = null,
        legacyGo: LegacyGoUpstream? = null,
        codexLaunch: File? = null
    ): Session {
        val app = context.applicationContext
        check(packaged(app)) { "Rust local bridge is unavailable in this APK" }
        require(workspace == null || (workspace.isAbsolute && workspace.isDirectory)) { "Invalid bridge workspace" }
        require(opencodeEndpointFile == null || (opencode == null && opencodeEndpointFile.isAbsolute)) {
            "OpenCode requires one upstream source and an absolute endpoint path"
        }
        val token = AuthPreferences.generateRandomToken()
        val nonce = UUID.randomUUID().toString().replace("-", "")
        val tokenFile = File.createTempFile("rust-bridge-", ".token", app.cacheDir)
        try {
            tokenFile.writeText(token)
            val env = buildMap {
                put("HOME", app.filesDir.absolutePath)
                put("PATH", "/system/bin")
                put("AGCLIO_BRIDGE_READY_NONCE", nonce)
                workspace?.let { put("WORKSPACE_DIR", it.absolutePath) }
            }
            val argv = buildList {
                addAll(listOf(executable(app).absolutePath, "--port", "0", "--token-file", tokenFile.absolutePath))
                opencodeEndpointFile?.let { addAll(listOf("--opencode-endpoint-file", it.absolutePath)) }
                opencode?.let {
                    addAll(listOf("--opencode-port", it.port.toString(), "--opencode-password-file", it.passwordFile.absolutePath))
                }
                codexLaunch?.let {
                    val supervisor = checkNotNull(RustProcessRuntime.executable(app))
                    addAll(listOf("--codex-launch-plan", supervisor.absolutePath, it.absolutePath))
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
            val process = handle.process
            if (codexLaunch != null) {
                Thread({
                    runCatching { process.errorStream.use { input ->
                        val buffer = ByteArray(4096)
                        while (input.read(buffer) >= 0) Unit
                    } }
                }, "codex-bridge-stderr").apply { isDaemon = true }.start()
            }
            try {
                val ready = readReady(handle.process, nonce, if (codexLaunch == null) 5_000 else 50_000)
                val upstreamPid = ready.optLong("upstreamPid").takeIf { it > 1 }
                if (legacyGo != null && upstreamPid == null) {
                    throw IOException("Rust local bridge did not confirm the Go process")
                }
                val header = AuthPreferences.buildFramedHeader(token)
                return Session("http://127.0.0.1:${ready.getInt("port")}", header, upstreamPid, handle)
            } catch (failure: Exception) {
                handle.terminateTree()
                throw failure
            }
        } finally {
            tokenFile.delete()
        }
    }

    internal fun executable(context: Context): File = File(context.applicationInfo.nativeLibraryDir, LIBRARY)

    private fun readReady(process: Process, nonce: String, timeoutMs: Long): JSONObject {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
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
                    if (ready.optString("protocol") != PROTOCOL || ready.optString("nonce") != nonce ||
                        ready.optLong("pid") <= 1 || port !in 1..65535) {
                        throw IOException("Invalid Rust local bridge readiness message")
                    }
                    return ready
                }
                else -> line.write(byte)
            }
        }
        throw IOException("Rust local bridge readiness message exceeded its limit")
    }
}
