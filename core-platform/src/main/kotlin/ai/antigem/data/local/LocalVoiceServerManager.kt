package ai.antigem.data.local

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit

enum class LocalVoiceServerPhase {
    IDLE,
    CHECKING,
    NOT_INSTALLED,
    INSTALLING,
    STOPPED,
    STARTING,
    RUNNING,
    ERROR
}

data class LocalVoiceServerState(
    val phase: LocalVoiceServerPhase = LocalVoiceServerPhase.IDLE,
    val runtimeId: String? = null,
    val detail: String = "",
    val progress: Int? = null,
    val endpoint: String = LocalVoiceServerManager.DEFAULT_ENDPOINT,
    val modelId: String = LocalVoiceServerManager.MODEL_ID,
    val hasEngine: Boolean = false,
    val hasModel: Boolean = false,
    val reusedDshEngine: Boolean = false
)

/**
 * Manages the shared local offline STT server (`agclio-voice-server.mjs`, SenseVoice int8 via `sherpa-onnx-node`).
 * Exposes an OpenAI-compatible `/v1/audio/transcriptions` endpoint on `127.0.0.1:18765` usable by all agents
 * and chat dictation without bundling native ML libraries into the APK.
 */
object LocalVoiceServerManager {
    const val DEFAULT_PORT = 18765
    const val DEFAULT_ENDPOINT = "http://127.0.0.1:$DEFAULT_PORT/v1"
    const val MODEL_ID = "sensevoice-small-int8"

    private const val SCRIPT_NAME = "agclio-voice-server.mjs"
    private const val GUEST_SCRIPT = "/root/.agclio-browser/$SCRIPT_NAME"
    private const val GUEST_VOICE_DIR = "/root/.agclio/voice"
    private const val GUEST_MODEL_DIR = "$GUEST_VOICE_DIR/models/$MODEL_ID"

    private const val HF_REPO_PATH =
        "/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/2365baeacb507f821a0c8120fcee3d484dba7a07"
    private const val MODEL_SHA256 = "c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51"
    private const val TOKENS_SHA256 = "f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a29a1dc"
    private const val MODEL_BYTES = 239_233_841L

    private val probeClient by lazy {
        SharedHttpClient.root.newBuilder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(2, TimeUnit.SECONDS)
            .build()
    }
    private val downloadClient by lazy {
        SharedHttpClient.root.newBuilder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    private val _state = MutableStateFlow(LocalVoiceServerState())
    val state: StateFlow<LocalVoiceServerState> = _state.asStateFlow()

    private data class OwnedServer(val runtimeId: String, val instanceId: String, val execution: RuntimeExecutionHandle)

    private val lifecycle = Mutex()
    private var owned: OwnedServer? = null

    suspend fun check(context: Context): LocalVoiceServerState = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        lifecycle.withLock {
            val runtime = activeLinuxRuntime(app) ?: return@withLock update(
                LocalVoiceServerState(phase = LocalVoiceServerPhase.ERROR, detail = "Install or enable a Linux runtime first.")
            )
            checkRuntime(app, runtime)
        }
    }

    private suspend fun checkRuntime(app: Context, runtime: RuntimeEnvironment): LocalVoiceServerState {
        val health = liveServer()?.takeIf { it.runtimeId == runtime.id }?.let(::ownedHealth)
        if (health != null) return running(runtime.id, health)
        val probe = inspectGuest(app, runtime)
        val hasEngine = probe?.optBoolean("hasEngine", false) == true
        val hasModel = probe?.optBoolean("hasModel", false) == true
        return update(LocalVoiceServerState(
            runtimeId = runtime.id,
            phase = if (hasEngine && hasModel) LocalVoiceServerPhase.STOPPED else LocalVoiceServerPhase.NOT_INSTALLED,
            hasEngine = hasEngine, hasModel = hasModel, reusedDshEngine = probe?.optBoolean("reusedDsh", false) == true
        ))
    }

    suspend fun installAndStart(context: Context, useMirror: Boolean = false, expectedRuntimeId: String? = null): Result<Unit> {
        val app = context.applicationContext
        val runtime = activeLinuxRuntime(app)
            ?: return Result.failure(IllegalStateException("Install or enable a Linux runtime first."))
        return withContext(Dispatchers.IO) {
            lifecycle.withLock {
                if ((expectedRuntimeId != null && expectedRuntimeId != runtime.id) || activeLinuxRuntime(app)?.id != runtime.id) return@withLock selectionChanged(app)
                forSelectedRuntime(app, runtime, installAndStartLocked(app, runtime, useMirror))
            }
        }
    }

    private suspend fun installAndStartLocked(app: Context, runtime: RuntimeEnvironment, useMirror: Boolean): Result<JSONObject> =
        runCatching {
            requireAvailable(runtime)
            val probe = inspectGuest(app, runtime)
            val hasEngine = probe?.optBoolean("hasEngine", false) == true
            val hasModel = probe?.optBoolean("hasModel", false) == true
            val reusedDsh = probe?.optBoolean("reusedDsh", false) == true

            if (!hasEngine) {
                update(
                    _state.value.copy(
                        phase = LocalVoiceServerPhase.INSTALLING,
                        detail = "Installing sherpa-onnx-node...",
                        progress = null
                    )
                )
                val cmd = "mkdir -p '$GUEST_VOICE_DIR' && cd '$GUEST_VOICE_DIR' && " +
                    "(command -v pnpm >/dev/null 2>&1 && pnpm add sherpa-onnx-node@1.13.8 || npm install --no-save sherpa-onnx-node@1.13.8)"
                val res = runtime.executeCommand(cmd, timeoutSeconds = 300)
                check(res.exitCode == 0) {
                    "Failed to install sherpa-onnx-node (exit ${res.exitCode})."
                }
            }

            if (!hasModel) {
                val hostBase = if (useMirror) "https://hf-mirror.com" else "https://huggingface.co"
                val modelHostFile = RuntimeEnvironments.guestHostFile(app, runtime, "$GUEST_MODEL_DIR/model.int8.onnx")
                    ?: error("Unable to resolve model directory.")
                val tokensHostFile = RuntimeEnvironments.guestHostFile(app, runtime, "$GUEST_MODEL_DIR/tokens.txt")
                    ?: error("Unable to resolve tokens directory.")
                downloadWithSha256(
                    url = "$hostBase$HF_REPO_PATH/tokens.txt",
                    target = tokensHostFile,
                    expectedSha256 = TOKENS_SHA256,
                    label = "tokens.txt",
                    reusedDsh = reusedDsh
                )
                downloadWithSha256(
                    url = "$hostBase$HF_REPO_PATH/model.int8.onnx",
                    target = modelHostFile,
                    expectedSha256 = MODEL_SHA256,
                    label = "SenseVoice int8 (239 MB)",
                    reusedDsh = reusedDsh,
                    fallbackTotalBytes = MODEL_BYTES
                )
            }
            startLocked(app, runtime)
        }.onFailure { err ->
            if (err is CancellationException) throw err
            update(
                _state.value.copy(
                    phase = LocalVoiceServerPhase.ERROR,
                    detail = err.message ?: "Installation failed.",
                    progress = null
                )
            )
        }

    suspend fun start(context: Context, expectedRuntimeId: String? = null): Result<Unit> {
        val app = context.applicationContext
        val runtime = activeLinuxRuntime(app)
            ?: return Result.failure(IllegalStateException("Install or enable a Linux runtime first."))
        return withContext(Dispatchers.IO) {
            lifecycle.withLock {
                if ((expectedRuntimeId != null && expectedRuntimeId != runtime.id) || activeLinuxRuntime(app)?.id != runtime.id) return@withLock selectionChanged(app)
                val result = runCatching { startLocked(app, runtime) }.onFailure {
                    if (it is CancellationException) throw it
                    update(LocalVoiceServerState(runtimeId = runtime.id, phase = LocalVoiceServerPhase.ERROR, detail = it.message.orEmpty()))
                }
                forSelectedRuntime(app, runtime, result)
            }
        }
    }

    private suspend fun selectionChanged(app: Context): Result<Unit> {
        val selected = activeLinuxRuntime(app)
        if (selected != null) checkRuntime(app, selected)
        else update(LocalVoiceServerState())
        return Result.failure(IllegalStateException("The selected Linux environment changed."))
    }

    private suspend fun forSelectedRuntime(
        app: Context, origin: RuntimeEnvironment, result: Result<JSONObject>
    ): Result<Unit> {
        if (activeLinuxRuntime(app)?.id != origin.id) return selectionChanged(app)
        return result.map { running(origin.id, it); Unit }
    }

    private fun liveServer(): OwnedServer? {
        val server = owned ?: return null
        if (server.execution.process.isAlive) return server
        owned = null
        return null
    }

    private fun requireAvailable(runtime: RuntimeEnvironment) {
        val server = liveServer()
        check(server == null || server.runtimeId == runtime.id) {
            "Stop the voice server in its original Linux environment first."
        }
        check(server != null || probeHealth() == null) {
            "The voice port is occupied. Stop the previous voice server before starting a new one."
        }
    }

    private suspend fun startLocked(app: Context, runtime: RuntimeEnvironment): JSONObject {
        requireAvailable(runtime)
        liveServer()?.let { server ->
            ownedHealth(server)?.let { return it }
            check(stopOwned(runtime)) { "The previous voice server has not stopped." }
        }
        update(_state.value.copy(phase = LocalVoiceServerPhase.STARTING, detail = "Starting...", progress = null))
        deployScript(app, runtime)
        val instanceId = UUID.randomUUID().toString()
        val execution = runtime.start(RuntimeLaunchRequest(
            argv = listOf("node", GUEST_SCRIPT),
            environment = mapOf("AGCLIO_VOICE_PORT" to DEFAULT_PORT.toString(), "AGCLIO_VOICE_INSTANCE" to instanceId),
            redirectErrorStream = true
        ))
        val server = OwnedServer(runtime.id, instanceId, execution)
        owned = server
        try {
            execution.process.outputStream.close()
            Thread({
                runCatching { execution.process.inputStream.use { it.copyTo(OutputStream.nullOutputStream()) } }
            }, "voice-stdio-drain").apply { isDaemon = true; start() }
            repeat(30) {
                check(execution.process.isAlive) { "The voice server exited before becoming ready." }
                ownedHealth(server)?.let { return it }
                delay(500)
            }
            error("The voice server did not become ready in time.")
        } catch (error: Throwable) {
            try { execution.terminateTree() } catch (cleanup: Throwable) { error.addSuppressed(cleanup) }
            throw error
        }
    }

    private fun ownedHealth(server: OwnedServer): JSONObject? = probeHealth()?.takeIf {
        server.execution.process.isAlive && it.optString("instance") == server.instanceId
    }

    private fun running(runtimeId: String, health: JSONObject) = update(LocalVoiceServerState(
        runtimeId = runtimeId, phase = LocalVoiceServerPhase.RUNNING, hasEngine = true, hasModel = true,
        reusedDshEngine = health.optBoolean("reusedDsh", false)
    ))

    suspend fun stop(context: Context, expectedRuntimeId: String? = null) {
        val app = context.applicationContext
        val runtime = activeLinuxRuntime(app) ?: return
        withContext(Dispatchers.IO) {
            lifecycle.withLock {
                if ((expectedRuntimeId != null && expectedRuntimeId != runtime.id) || activeLinuxRuntime(app)?.id != runtime.id) {
                    selectionChanged(app)
                    return@withLock
                }
                if (stopOwned(runtime)) {
                    if (activeLinuxRuntime(app)?.id == runtime.id) checkRuntime(app, runtime)
                    else selectionChanged(app)
                }
            }
        }
    }

    private fun stopOwned(runtime: RuntimeEnvironment): Boolean {
        val server = liveServer()?.takeIf { it.runtimeId == runtime.id } ?: return true
        return try {
            server.execution.terminateTree()
            check(server.execution.process.waitFor(5, TimeUnit.SECONDS)) { "The voice server has not stopped." }
            owned = null
            true
        } catch (error: Exception) {
            update(_state.value.copy(phase = LocalVoiceServerPhase.ERROR, detail = error.message.orEmpty()))
            false
        }
    }

    suspend fun uninstallModel(context: Context, expectedRuntimeId: String? = null) {
        val app = context.applicationContext
        val runtime = activeLinuxRuntime(app) ?: return
        withContext(Dispatchers.IO) {
            lifecycle.withLock {
                if ((expectedRuntimeId != null && expectedRuntimeId != runtime.id) || activeLinuxRuntime(app)?.id != runtime.id) {
                    selectionChanged(app)
                    return@withLock
                }
                if (!stopOwned(runtime)) return@withLock
                runtime.executeCommand("rm -rf '$GUEST_MODEL_DIR'", timeoutSeconds = 15)
                if (activeLinuxRuntime(app)?.id == runtime.id) checkRuntime(app, runtime)
                else selectionChanged(app)
            }
        }
    }

    fun isSelected(context: Context, runtimeId: String): Boolean = activeLinuxRuntime(context)?.id == runtimeId

    private fun activeLinuxRuntime(context: Context): RuntimeEnvironment? {
        val runtime = runCatching { RuntimeEnvironments.current(context) }.getOrNull() ?: return null
        return runtime.takeIf { it.isInstalled && RuntimeEnvironments.independentDistro(it) != null }
    }

    private fun deployScript(context: Context, runtime: RuntimeEnvironment) {
        val distro = RuntimeEnvironments.independentDistro(runtime) ?: return
        val bytes = context.assets.open("linux/$SCRIPT_NAME").use { it.readBytes() }
        LinuxGuestBin.install(LinuxGuestBin.directory(context, distro), SCRIPT_NAME, bytes)
    }

    private suspend fun inspectGuest(app: Context, runtime: RuntimeEnvironment): JSONObject? {
        val bytes = app.assets.open("linux/$SCRIPT_NAME").use { it.readBytes() }
        val res = runCatching {
            runtime.executeArgvWithInput(listOf("node", "--input-type=module", "-", "--check"), bytes, timeoutSeconds = 10)
        }.onFailure { if (it is CancellationException) throw it }.getOrNull() ?: return null
        if (res.exitCode != 0) return null
        val line = res.output.lineSequence().lastOrNull { it.trim().startsWith("{") } ?: return null
        return runCatching { JSONObject(line) }.getOrNull()
    }

    private fun probeHealth(): JSONObject? = runCatching {
        val req = Request.Builder().url("http://127.0.0.1:$DEFAULT_PORT/health").get().build()
        probeClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@runCatching null
            val body = resp.body?.string().orEmpty()
            JSONObject(body)
        }
    }.getOrNull()

    private suspend fun downloadWithSha256(
        url: String,
        target: File,
        expectedSha256: String,
        label: String,
        reusedDsh: Boolean,
        fallbackTotalBytes: Long = -1L
    ) = withContext(Dispatchers.IO) {
        target.parentFile?.mkdirs()
        val part = File(target.parentFile, "${target.name}.part")
        val digest = MessageDigest.getInstance("SHA-256")
        val req = Request.Builder().url(url).get().build()
        downloadClient.newCall(req).execute().use { resp ->
            check(resp.isSuccessful) { "Download $label failed (HTTP ${resp.code})." }
            val body = resp.body ?: error("Empty response for $label.")
            val total = body.contentLength().takeIf { it > 0L } ?: fallbackTotalBytes
            val buf = ByteArray(64 * 1024)
            var downloaded = 0L
            var lastPct = -1
            FileOutputStream(part).use { out ->
                body.byteStream().use { input ->
                    while (isActive) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        downloaded += n
                        val pct = if (total > 0L) ((downloaded * 100L) / total).toInt().coerceIn(0, 100) else null
                        if (pct != null && pct != lastPct) {
                            lastPct = pct
                            update(
                                _state.value.copy(
                                    phase = LocalVoiceServerPhase.INSTALLING,
                                    detail = label,
                                    progress = pct,
                                    reusedDshEngine = reusedDsh
                                )
                            )
                        }
                    }
                }
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        if (!actual.equals(expectedSha256, ignoreCase = true)) {
            part.delete()
            error("Checksum mismatch for $label.")
        }
        if (target.exists()) target.delete()
        check(part.renameTo(target)) { "Failed to save $label." }
    }

    private fun update(next: LocalVoiceServerState): LocalVoiceServerState {
        _state.value = next
        return next
    }
}
