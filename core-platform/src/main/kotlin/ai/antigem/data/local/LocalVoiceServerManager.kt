package ai.antigem.data.local

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.net.Proxy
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

enum class LocalVoiceInstallTarget {
    STT,
    TTS
}

data class LocalVoiceServerState(
    val phase: LocalVoiceServerPhase = LocalVoiceServerPhase.IDLE,
    val runtimeId: String? = null,
    val detail: String = "",
    val progress: Int? = null,
    val downloadedBytes: Long? = null,
    val totalBytes: Long? = null,
    val activeTarget: LocalVoiceInstallTarget? = null,
    val endpoint: String = LocalVoiceServerManager.DEFAULT_ENDPOINT,
    val modelId: String = LocalVoiceServerManager.MODEL_ID,
    val ttsModelId: String = LocalVoiceServerManager.TTS_MODEL_ID,
    val hasEngine: Boolean = false,
    val hasModel: Boolean = false,
    val hasTtsModel: Boolean = false,
    val reusedDshEngine: Boolean = false
)

/**
 * Manages the shared local offline STT & TTS server (`agclio-voice-server.mjs`, SenseVoice int8 +
 * Kokoro Multi-Lang v1.1 int8 via `sherpa-onnx-node`). Exposes OpenAI-compatible
 * `/v1/audio/transcriptions` and `/v1/audio/speech` endpoints on `127.0.0.1:18765` usable by all
 * agents, chat dictation, and read-aloud without bundling native ML libraries into the APK.
 */
object LocalVoiceServerManager {
    const val DEFAULT_PORT = 18765
    const val DEFAULT_ENDPOINT = "http://127.0.0.1:$DEFAULT_PORT/v1"
    const val MODEL_ID = "sensevoice-small-int8"
    const val TTS_MODEL_ID = "kokoro-int8-multi-lang-v1_1"

    private const val SCRIPT_NAME = "agclio-voice-server.mjs"
    private const val GUEST_SCRIPT = "/root/.agclio-browser/$SCRIPT_NAME"
    private const val GUEST_VOICE_DIR = "/root/.agclio/voice"
    private const val GUEST_MODELS_DIR = "$GUEST_VOICE_DIR/models"
    private const val GUEST_MODEL_DIR = "$GUEST_MODELS_DIR/$MODEL_ID"
    private const val GUEST_TTS_MODEL_DIR = "$GUEST_MODELS_DIR/$TTS_MODEL_ID"
    private const val GUEST_TTS_ARCHIVE = "$GUEST_MODELS_DIR/$TTS_MODEL_ID.tar.bz2"

    private const val HF_REPO_PATH =
        "/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/2365baeacb507f821a0c8120fcee3d484dba7a07"
    private const val MODEL_SHA256 = "c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51"
    private const val TOKENS_SHA256 = "f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a29a1dc"
    private const val MODEL_BYTES = 239_233_841L

    private const val KOKORO_RELEASE_URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/kokoro-int8-multi-lang-v1_1.tar.bz2"
    private const val KOKORO_MIRROR_URL = "https://ghfast.top/$KOKORO_RELEASE_URL"
    private const val KOKORO_ARCHIVE_BYTES = 147_052_523L
    private const val KOKORO_MIN_ARCHIVE_BYTES = 100_000_000L

    private val probeClient by lazy {
        SharedHttpClient.root.newBuilder()
            .proxy(Proxy.NO_PROXY)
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
    @Volatile private var installPending = false
    private var owned: OwnedServer? = null

    suspend fun observedVoiceCapability(): LocalVoiceServerState = withContext(Dispatchers.IO) {
        val current=_state.value
        if(current.phase!=LocalVoiceServerPhase.RUNNING)return@withContext current
        if(!lifecycle.tryLock())return@withContext current.copy(phase=LocalVoiceServerPhase.CHECKING)
        try { val live=owned; if(live==null||!live.execution.process.isAlive||live.runtimeId!=current.runtimeId)current.copy(phase=LocalVoiceServerPhase.STOPPED) else current }
        finally { lifecycle.unlock() }
    }

    suspend fun check(context: Context): LocalVoiceServerState = withContext(Dispatchers.IO) {
        if (installPending) return@withContext _state.value
        val app = context.applicationContext
        lifecycle.withLock {
            if (installPending) return@withLock _state.value
            val observed = _state.value
            val runtime = activeLinuxRuntime(app)
            if (runtime == null) {
                _state.compareAndSet(observed,
                    LocalVoiceServerState(phase = LocalVoiceServerPhase.ERROR, detail = "Install or enable a Linux runtime first."))
                return@withLock _state.value
            }
            checkRuntime(app, runtime, observed)
        }
    }

    private suspend fun checkRuntime(
        app: Context, runtime: RuntimeEnvironment, observed: LocalVoiceServerState? = null
    ): LocalVoiceServerState {
        fun publish(next: LocalVoiceServerState): LocalVoiceServerState {
            if (observed == null) return update(next)
            val refreshed = if (observed.runtimeId == next.runtimeId && observed.phase == LocalVoiceServerPhase.ERROR)
                next.copy(phase = LocalVoiceServerPhase.ERROR, detail = observed.detail)
            else next
            _state.compareAndSet(observed, refreshed)
            return _state.value
        }
        val health = liveServer()?.takeIf { it.runtimeId == runtime.id }?.let(::ownedHealth)
        if (health != null) return publish(runningState(runtime.id, health))
        val probe = inspectGuest(app, runtime)
        val hasEngine = probe?.optBoolean("hasEngine", false) == true
        val hasModel = probe?.optBoolean("hasModel", false) == true
        val hasTtsModel = probe?.optBoolean("hasTtsModel", false) == true
        return publish(
            LocalVoiceServerState(
                runtimeId = runtime.id,
                phase = if (hasEngine && (hasModel || hasTtsModel)) LocalVoiceServerPhase.STOPPED else LocalVoiceServerPhase.NOT_INSTALLED,
                hasEngine = hasEngine,
                hasModel = hasModel,
                hasTtsModel = hasTtsModel,
                reusedDshEngine = probe?.optBoolean("reusedDsh", false) == true
            )
        )
    }

    fun requestInstall(
        context: Context, useMirror: Boolean, expectedRuntimeId: String, target: LocalVoiceInstallTarget,
        onReady: (Context) -> Unit
    ): Boolean {
        val app = context.applicationContext
        val runtime = activeLinuxRuntime(app)?.takeIf { it.id == expectedRuntimeId } ?: return false
        // Both models share just one engine, service port and progress projection.
        return ComponentTasks.start(
            id = "voice:install",
            onStart = {
                installPending = true
                val before = _state.value.takeIf { it.runtimeId == runtime.id }
                    ?: LocalVoiceServerState(runtimeId = runtime.id)
                update(before.copy(phase = LocalVoiceServerPhase.INSTALLING, detail = "", progress = null,
                    downloadedBytes = null, totalBytes = null, activeTarget = target))
            },
            onComplete = { failure ->
                try {
                    val current = _state.value
                    if (failure != null && current.runtimeId == runtime.id && current.activeTarget == target) {
                        if (isSelected(app, runtime.id)) {
                            update(current.copy(phase = LocalVoiceServerPhase.ERROR,
                                detail = failure.message ?: "Installation interrupted.", progress = null,
                                downloadedBytes = null, totalBytes = null, activeTarget = null))
                        } else {
                            update(LocalVoiceServerState())
                        }
                    }
                } finally {
                    installPending = false
                }
            }
        ) {
            lifecycle.withLock {
                try {
                    RuntimeEnvironments.withUse<Unit>(runtime) {
                        when (target) {
                            LocalVoiceInstallTarget.STT -> installSttModel(app, runtime, useMirror)
                            LocalVoiceInstallTarget.TTS -> installTtsModel(app, runtime, useMirror)
                        }
                        // Files stay in the original environment, but activation
                        // only applies if that environment is still selected.
                        if (!isSelected(app, runtime.id)) {
                            selectionChanged(app)
                            return@withUse
                        }
                        val health = restartOrStartLocked(app, runtime)
                        if (forSelectedRuntime(app, runtime, Result.success(health)).isSuccess &&
                            isSelected(app, runtime.id)) {
                            onReady(app)
                        }
                    }
                } catch (failure: Throwable) {
                    if (failure is CancellationException) throw failure
                    if (isSelected(app, runtime.id)) {
                        update(_state.value.copy(runtimeId = runtime.id, phase = LocalVoiceServerPhase.ERROR,
                            detail = failure.message ?: "Installation failed.", progress = null,
                            downloadedBytes = null, totalBytes = null, activeTarget = null))
                    } else {
                        selectionChanged(app)
                    }
                    throw failure
                }
            }
        }
    }

    private suspend fun ensureEngineInstalled(
        runtime: RuntimeEnvironment,
        hasEngine: Boolean,
        target: LocalVoiceInstallTarget
    ) {
        if (hasEngine) return
        update(
            _state.value.copy(
                phase = LocalVoiceServerPhase.INSTALLING,
                detail = "Installing sherpa-onnx-node...",
                progress = null,
                downloadedBytes = null,
                totalBytes = null,
                activeTarget = target
            )
        )
        val cmd = "mkdir -p '$GUEST_VOICE_DIR' && cd '$GUEST_VOICE_DIR' && " +
            "(command -v pnpm >/dev/null 2>&1 && pnpm add sherpa-onnx-node@1.13.8 || npm install --no-save sherpa-onnx-node@1.13.8)"
        val res = runtime.executeCommand(cmd, timeoutSeconds = 300)
        check(res.exitCode == 0) {
            "Failed to install sherpa-onnx-node (exit ${res.exitCode})."
        }
    }

    private suspend fun installSttModel(app: Context, runtime: RuntimeEnvironment, useMirror: Boolean) {
        requireAvailable(runtime)
        val probe = inspectGuest(app, runtime)
        val hasEngine = probe?.optBoolean("hasEngine", false) == true
        val hasModel = probe?.optBoolean("hasModel", false) == true
        val reusedDsh = probe?.optBoolean("reusedDsh", false) == true

        ensureEngineInstalled(runtime, hasEngine, LocalVoiceInstallTarget.STT)

        if (!hasModel) {
            val hostBase = if (useMirror) "https://hf-mirror.com" else "https://huggingface.co"
            val modelHostFile = RuntimeEnvironments.guestHostFile(app, runtime, "$GUEST_MODEL_DIR/model.int8.onnx")
                ?: error("Unable to resolve model directory.")
            val tokensHostFile = RuntimeEnvironments.guestHostFile(app, runtime, "$GUEST_MODEL_DIR/tokens.txt")
                ?: error("Unable to resolve tokens directory.")
            downloadFile(
                url = "$hostBase$HF_REPO_PATH/tokens.txt",
                target = tokensHostFile,
                expectedSha256 = TOKENS_SHA256,
                label = "tokens.txt",
                reusedDsh = reusedDsh,
                installTarget = LocalVoiceInstallTarget.STT
            )
            downloadFile(
                url = "$hostBase$HF_REPO_PATH/model.int8.onnx",
                target = modelHostFile,
                expectedSha256 = MODEL_SHA256,
                label = "SenseVoice int8 (239 MB)",
                reusedDsh = reusedDsh,
                installTarget = LocalVoiceInstallTarget.STT,
                fallbackTotalBytes = MODEL_BYTES
            )
        }
    }

    private suspend fun installTtsModel(app: Context, runtime: RuntimeEnvironment, useMirror: Boolean) {
        requireAvailable(runtime)
        val probe = inspectGuest(app, runtime)
        val hasEngine = probe?.optBoolean("hasEngine", false) == true
        val hasTtsModel = probe?.optBoolean("hasTtsModel", false) == true
        val reusedDsh = probe?.optBoolean("reusedDsh", false) == true

        ensureEngineInstalled(runtime, hasEngine, LocalVoiceInstallTarget.TTS)

        if (!hasTtsModel) {
            val archiveHostFile = RuntimeEnvironments.guestHostFile(app, runtime, GUEST_TTS_ARCHIVE)
                ?: error("Unable to resolve TTS model directory.")
            val downloadUrl = if (useMirror) KOKORO_MIRROR_URL else KOKORO_RELEASE_URL
            downloadFile(
                url = downloadUrl,
                target = archiveHostFile,
                expectedSha256 = null,
                minBytes = KOKORO_MIN_ARCHIVE_BYTES,
                label = "Kokoro v1.1 int8 (147 MB)",
                reusedDsh = reusedDsh,
                installTarget = LocalVoiceInstallTarget.TTS,
                fallbackTotalBytes = KOKORO_ARCHIVE_BYTES
            )
            update(
                _state.value.copy(
                    phase = LocalVoiceServerPhase.INSTALLING,
                    detail = "Extracting Kokoro v1.1...",
                    progress = null,
                    downloadedBytes = null,
                    totalBytes = null,
                    activeTarget = LocalVoiceInstallTarget.TTS,
                    reusedDshEngine = reusedDsh
                )
            )
            val extractCmd = "mkdir -p '$GUEST_MODELS_DIR' && " +
                "rm -rf '$GUEST_TTS_MODEL_DIR' && " +
                "(tar -xjf '$GUEST_TTS_ARCHIVE' -C '$GUEST_MODELS_DIR' 2>/dev/null || " +
                "python3 -c \"import tarfile; tarfile.open('$GUEST_TTS_ARCHIVE', 'r:bz2').extractall('$GUEST_MODELS_DIR')\") && " +
                "rm -f '$GUEST_TTS_ARCHIVE' && " +
                "test -s '$GUEST_TTS_MODEL_DIR/model.int8.onnx' && " +
                "test -s '$GUEST_TTS_MODEL_DIR/voices.bin' && " +
                "test -s '$GUEST_TTS_MODEL_DIR/tokens.txt' && " +
                "test -d '$GUEST_TTS_MODEL_DIR/espeak-ng-data'"
            val extractRes = runtime.executeCommand(extractCmd, timeoutSeconds = 180)
            if (extractRes.exitCode != 0) {
                runCatching { runtime.executeCommand("rm -f '$GUEST_TTS_ARCHIVE'", timeoutSeconds = 15) }
                error("Failed to extract Kokoro TTS model (exit ${extractRes.exitCode}).")
            }
        }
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
                    update(_state.value.copy(runtimeId = runtime.id, phase = LocalVoiceServerPhase.ERROR, detail = it.message.orEmpty()))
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

    private suspend fun restartOrStartLocked(app: Context, runtime: RuntimeEnvironment): JSONObject {
        if (liveServer()?.runtimeId == runtime.id) {
            check(stopOwned(runtime)) { "The previous voice server has not stopped." }
        }
        return startLocked(app, runtime)
    }

    private suspend fun startLocked(app: Context, runtime: RuntimeEnvironment): JSONObject {
        requireAvailable(runtime)
        liveServer()?.let { server ->
            ownedHealth(server)?.let { return it }
            check(stopOwned(runtime)) { "The previous voice server has not stopped." }
        }
        update(
            _state.value.copy(
                phase = LocalVoiceServerPhase.STARTING,
                detail = "Starting...",
                progress = null,
                downloadedBytes = null,
                totalBytes = null
            )
        )
        deployScript(app, runtime)
        val instanceId = UUID.randomUUID().toString()
        val execution = runtime.start(
            RuntimeLaunchRequest(
                argv = listOf("node", GUEST_SCRIPT),
                environment = mapOf("AGCLIO_VOICE_PORT" to DEFAULT_PORT.toString(), "AGCLIO_VOICE_INSTANCE" to instanceId),
                redirectErrorStream = true
            )
        )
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

    private fun runningState(runtimeId: String, health: JSONObject) = LocalVoiceServerState(
        runtimeId = runtimeId,
        phase = LocalVoiceServerPhase.RUNNING,
        hasEngine = true,
        hasModel = health.optBoolean("hasSttModel", health.optBoolean("hasModel", false)),
        hasTtsModel = health.optBoolean("hasTtsModel", false),
        reusedDshEngine = health.optBoolean("reusedDsh", false)
    )

    private fun running(runtimeId: String, health: JSONObject) = update(runningState(runtimeId, health))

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

    suspend fun uninstallTtsModel(context: Context, expectedRuntimeId: String? = null) {
        val app = context.applicationContext
        val runtime = activeLinuxRuntime(app) ?: return
        withContext(Dispatchers.IO) {
            lifecycle.withLock {
                if ((expectedRuntimeId != null && expectedRuntimeId != runtime.id) || activeLinuxRuntime(app)?.id != runtime.id) {
                    selectionChanged(app)
                    return@withLock
                }
                if (!stopOwned(runtime)) return@withLock
                runtime.executeCommand("rm -rf '$GUEST_TTS_MODEL_DIR' '$GUEST_TTS_ARCHIVE'", timeoutSeconds = 15)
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

    private suspend fun downloadFile(
        url: String,
        target: File,
        expectedSha256: String?,
        label: String,
        reusedDsh: Boolean,
        installTarget: LocalVoiceInstallTarget,
        fallbackTotalBytes: Long = -1L,
        minBytes: Long = 1L
    ) = withContext(Dispatchers.IO) {
        target.parentFile?.mkdirs()
        val part = File(target.parentFile, "${target.name}.part")
        val digest = if (expectedSha256 != null) MessageDigest.getInstance("SHA-256") else null
        val req = Request.Builder().url(url).get().build()
        var downloaded = 0L
        downloadClient.newCall(req).execute().use { resp ->
            check(resp.isSuccessful) { "Download $label failed (HTTP ${resp.code})." }
            val body = resp.body ?: error("Empty response for $label.")
            val total = body.contentLength().takeIf { it > 0L } ?: fallbackTotalBytes
            val buf = ByteArray(64 * 1024)
            var lastPct = -1
            var lastBytesReported = 0L
            FileOutputStream(part).use { out ->
                body.byteStream().use { input ->
                    while (isActive) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        digest?.update(buf, 0, n)
                        downloaded += n
                        val pct = if (total > 0L) ((downloaded * 100L) / total).toInt().coerceIn(0, 100) else null
                        val shouldEmit = if (pct != null) {
                            pct != lastPct
                        } else {
                            downloaded - lastBytesReported >= 256L * 1024L
                        }
                        if (shouldEmit) {
                            if (pct != null) lastPct = pct
                            lastBytesReported = downloaded
                            update(
                                _state.value.copy(
                                    phase = LocalVoiceServerPhase.INSTALLING,
                                    detail = label,
                                    progress = pct,
                                    downloadedBytes = downloaded,
                                    totalBytes = total.takeIf { it > 0L },
                                    activeTarget = installTarget,
                                    reusedDshEngine = reusedDsh
                                )
                            )
                        }
                    }
                }
            }
        }
        if (downloaded < minBytes) {
            part.delete()
            error("Incomplete download for $label (${downloaded} bytes).")
        }
        if (expectedSha256 != null && digest != null) {
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            if (!actual.equals(expectedSha256, ignoreCase = true)) {
                part.delete()
                error("Checksum mismatch for $label.")
            }
        }
        if (target.exists()) target.delete()
        check(part.renameTo(target)) { "Failed to save $label." }
    }

    private fun update(next: LocalVoiceServerState): LocalVoiceServerState {
        _state.value = next
        return next
    }
}
