package ai.antigem.data.local

import android.content.Context
import kotlinx.coroutines.Dispatchers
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
import java.security.MessageDigest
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
    private const val GUEST_PID_FILE = "$GUEST_VOICE_DIR/server.pid"
    private const val GUEST_LOG_FILE = "$GUEST_VOICE_DIR/server.log"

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

    suspend fun check(context: Context): LocalVoiceServerState = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        if (_state.value.phase == LocalVoiceServerPhase.INSTALLING ||
            _state.value.phase == LocalVoiceServerPhase.STARTING) return@withContext _state.value
        _state.value = _state.value.copy(phase = LocalVoiceServerPhase.CHECKING, detail = "")

        val runtime = activeLinuxRuntime(app) ?: return@withContext update(
            LocalVoiceServerState(phase = LocalVoiceServerPhase.ERROR, detail = "Install or enable a Linux runtime first.")
        )
        runCatching { deployScript(app, runtime) }

        val health = probeHealth()
        if (health != null) {
            return@withContext update(
                LocalVoiceServerState(
                    phase = LocalVoiceServerPhase.RUNNING,
                    hasEngine = true,
                    hasModel = true,
                    reusedDshEngine = health.optBoolean("reusedDsh", false)
                )
            )
        }

        val probe = inspectGuest(runtime)
        val hasEngine = probe?.optBoolean("hasEngine", false) == true
        val hasModel = probe?.optBoolean("hasModel", false) == true
        val reusedDsh = probe?.optBoolean("reusedDsh", false) == true
        update(
            LocalVoiceServerState(
                phase = if (hasEngine && hasModel) LocalVoiceServerPhase.STOPPED else LocalVoiceServerPhase.NOT_INSTALLED,
                hasEngine = hasEngine,
                hasModel = hasModel,
                reusedDshEngine = reusedDsh
            )
        )
    }

    suspend fun installAndStart(context: Context, useMirror: Boolean = false): Result<Unit> = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val runtime = activeLinuxRuntime(app)
            ?: return@withContext Result.failure(IllegalStateException("Install or enable a Linux runtime first."))

        runCatching {
            deployScript(app, runtime)
            val probe = inspectGuest(runtime)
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
            start(app).getOrThrow()
        }.onFailure { err ->
            update(
                _state.value.copy(
                    phase = LocalVoiceServerPhase.ERROR,
                    detail = err.message ?: "Installation failed.",
                    progress = null
                )
            )
        }
    }

    suspend fun start(context: Context): Result<Unit> = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val runtime = activeLinuxRuntime(app)
            ?: return@withContext Result.failure(IllegalStateException("Install or enable a Linux runtime first."))
        update(_state.value.copy(phase = LocalVoiceServerPhase.STARTING, detail = "Starting...", progress = null))
        runCatching {
            deployScript(app, runtime)
            val cmd = "mkdir -p '$GUEST_VOICE_DIR' && " +
                "([ -f '$GUEST_PID_FILE' ] && kill \$(cat '$GUEST_PID_FILE') 2>/dev/null || true) && " +
                "AGCLIO_VOICE_PORT=$DEFAULT_PORT nohup node '$GUEST_SCRIPT' >'$GUEST_LOG_FILE' 2>&1 </dev/null &"
            val res = runtime.executeCommand(cmd, timeoutSeconds = 15)
            check(res.exitCode == 0) { "Failed to launch voice server (exit ${res.exitCode})." }
            repeat(30) {
                if (!isActive) return@repeat
                delay(500)
                val health = probeHealth()
                if (health != null) {
                    update(
                        LocalVoiceServerState(
                            phase = LocalVoiceServerPhase.RUNNING,
                            hasEngine = true,
                            hasModel = true,
                            reusedDshEngine = health.optBoolean("reusedDsh", false)
                        )
                    )
                    return@runCatching
                }
            }
            error("Voice server did not become ready in time. Check $GUEST_LOG_FILE.")
        }.onFailure { err ->
            update(
                _state.value.copy(
                    phase = LocalVoiceServerPhase.ERROR,
                    detail = err.message ?: "Failed to start voice server.",
                    progress = null
                )
            )
        }
    }

    suspend fun stop(context: Context) = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val runtime = activeLinuxRuntime(app) ?: return@withContext
        runtime.executeCommand(
            "[ -f '$GUEST_PID_FILE' ] && kill \$(cat '$GUEST_PID_FILE') 2>/dev/null || true; rm -f '$GUEST_PID_FILE'",
            timeoutSeconds = 10
        )
        delay(250)
        check(app)
    }

    suspend fun uninstallModel(context: Context) = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        stop(app)
        val runtime = activeLinuxRuntime(app) ?: return@withContext
        runtime.executeCommand("rm -rf '$GUEST_MODEL_DIR'", timeoutSeconds = 15)
        check(app)
    }

    private fun activeLinuxRuntime(context: Context): RuntimeEnvironment? {
        val runtime = runCatching { RuntimeEnvironments.current(context) }.getOrNull() ?: return null
        return runtime.takeIf { it.isInstalled && RuntimeEnvironments.independentDistro(it) != null }
    }

    private fun deployScript(context: Context, runtime: RuntimeEnvironment) {
        val distro = RuntimeEnvironments.independentDistro(runtime) ?: return
        val bytes = context.assets.open("linux/$SCRIPT_NAME").use { it.readBytes() }
        LinuxGuestBin.install(LinuxGuestBin.directory(context, distro), SCRIPT_NAME, bytes)
    }

    private suspend fun inspectGuest(runtime: RuntimeEnvironment): JSONObject? {
        val res = runCatching {
            runtime.executeCommand("node '$GUEST_SCRIPT' --check 2>/dev/null", timeoutSeconds = 10)
        }.getOrNull() ?: return null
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
