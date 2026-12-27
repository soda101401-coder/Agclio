package ai.antigem.data.local

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.TimeUnit

enum class LocalVoiceModelPhase { IDLE, CHECKING, NOT_INSTALLED, INSTALLING, READY, ERROR }
enum class LocalVoiceInstallTarget { STT, TTS }

data class LocalVoiceModelState(
    val phase: LocalVoiceModelPhase = LocalVoiceModelPhase.IDLE,
    val detail: String = "",
    val progress: Int? = null,
    val downloadedBytes: Long? = null,
    val totalBytes: Long? = null,
    val activeTarget: LocalVoiceInstallTarget? = null,
    val hasEngine: Boolean = true,
    val hasModel: Boolean = false,
    val hasTtsModel: Boolean = false,
    val modelId: String = AppVoiceModels.MODEL_ID,
    val ttsModelId: String = AppVoiceModels.TTS_MODEL_ID,
)

/** APP-private models and explicit on-demand install. No Linux environment, CLI, Node or HTTP daemon. */
object AppVoiceModels {
    const val MODEL_ID = "sensevoice-small-int8"
    const val TTS_MODEL_ID = "kokoro-int8-multi-lang-v1_1"
    const val DEFAULT_TTS_VOICE = "zf_001"
    const val LEGACY_ENDPOINT = "http://127.0.0.1:18765/v1"
    private const val INSTALL = "voice:models:install"
    private const val READY = ".verified-v1"

    // The exact order from id2speaker in the verified upstream Kokoro int8 ONNX.
    val KOKORO_VOICES = ("af_maple,af_sol,bf_vale,zf_001,zf_002,zf_003,zf_004,zf_005,zf_006,zf_007,zf_008," +
        "zf_017,zf_018,zf_019,zf_021,zf_022,zf_023,zf_024,zf_026,zf_027,zf_028,zf_032,zf_036,zf_038,zf_039,zf_040," +
        "zf_042,zf_043,zf_044,zf_046,zf_047,zf_048,zf_049,zf_051,zf_059,zf_060,zf_067,zf_070,zf_071,zf_072,zf_073," +
        "zf_074,zf_075,zf_076,zf_077,zf_078,zf_079,zf_083,zf_084,zf_085,zf_086,zf_087,zf_088,zf_090,zf_092,zf_093," +
        "zf_094,zf_099,zm_009,zm_010,zm_011,zm_012,zm_013,zm_014,zm_015,zm_016,zm_020,zm_025,zm_029,zm_030,zm_031," +
        "zm_033,zm_034,zm_035,zm_037,zm_041,zm_045,zm_050,zm_052,zm_053,zm_054,zm_055,zm_056,zm_057,zm_058,zm_061," +
        "zm_062,zm_063,zm_064,zm_065,zm_066,zm_068,zm_069,zm_080,zm_081,zm_082,zm_089,zm_091,zm_095,zm_096,zm_097," +
        "zm_098,zm_100").split(',')

    private val _state = MutableStateFlow(LocalVoiceModelState())
    val state: StateFlow<LocalVoiceModelState> = _state.asStateFlow()
    private val mutation = Mutex()
    private val downloadClient by lazy {
        SharedHttpClient.root.newBuilder().connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS).followRedirects(true).build()
    }

    private fun root(context: Context) = File(context.applicationContext.filesDir, "voice-models")
    internal fun directory(context: Context, target: LocalVoiceInstallTarget): File =
        File(root(context), if (target == LocalVoiceInstallTarget.STT) MODEL_ID else TTS_MODEL_ID)

    private data class Asset(val name: String, val bytes: Long, val sha: String)
    private val sense = listOf(
        Asset("tokens.txt", 315894L, "f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc"),
        Asset("model.int8.onnx", 239233841L, "c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51")
    )
    private val kokoro = listOf(
        Asset("tokens.txt", 1111L, "931ab2df2400cd65d580a22402024c2347ced8ae9ea300e545144b1aacc48e14"),
        Asset("lexicon-us-en.txt", 5956885L, "7daaab53a181be9885b853a8582bf1838186317e5dadacbcef9c426d6fa0da14"),
        Asset("lexicon-zh.txt", 2119465L, "11111d8cd695fba2ace1367a1d0a708b586e6ef5c1f9be91da5d7eef129b651c"),
        Asset("date-zh.fst", 59154L, "eb8aa079ae3cb81d8f4404992f39d61a0cb990947512b5b8d1e54d1f6980e718"),
        Asset("number-zh.fst", 64482L, "743f402181fcfebf76cc2f0546b71fa26476e626fbe4e460fb7b4c3a7a8bd5bd"),
        Asset("phone-zh.fst", 88630L, "1ac2b6fa56b1442320c4de7db08353bab8963a2b57f365eebcdd3a2d3562f8d7"),
        Asset("LICENSE", 11358L, "cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30"),
        Asset("model.int8.onnx", 114299010L, "bda15858163726a492d02a9a727bc263551b86ac77f90812c4b30ff41d380e26"),
        Asset("voices.bin", 53790720L, "e64a5a581d8c2a350d848f51c3121657cd83aa07ed6109172177345874a7244c"),
    )

    private fun assets(target: LocalVoiceInstallTarget) = if (target == LocalVoiceInstallTarget.STT) sense else kokoro
    private fun source(target: LocalVoiceInstallTarget) = if (target == LocalVoiceInstallTarget.STT)
        "/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/2365baeacb507f821a0c8120fcee3d484dba7a07"
        else "/csukuangfj/kokoro-int8-multi-lang-v1_1/resolve/155831f1b4ba23b1f5c058be6a61df90cefb2a37"

    internal fun isInstalled(context: Context, target: LocalVoiceInstallTarget): Boolean {
        val dir = directory(context, target)
        return File(dir, READY).isFile && assets(target).all { File(dir, it.name).length() == it.bytes }
    }

    fun observe(context: Context): LocalVoiceModelState {
        val current = _state.value
        if (current.phase == LocalVoiceModelPhase.INSTALLING || current.phase == LocalVoiceModelPhase.ERROR) return current
        val stt = isInstalled(context, LocalVoiceInstallTarget.STT)
        val tts = isInstalled(context, LocalVoiceInstallTarget.TTS)
        return LocalVoiceModelState(
            phase = if (stt || tts) LocalVoiceModelPhase.READY else LocalVoiceModelPhase.NOT_INSTALLED,
            hasModel = stt, hasTtsModel = tts
        )
    }

    fun initialize(context: Context) {
        val current = _state.value
        if (current.phase != LocalVoiceModelPhase.INSTALLING) _state.compareAndSet(current, observe(context))
    }

    suspend fun check(context: Context) = withContext(Dispatchers.IO) { initialize(context) }

    fun requestInstall(context: Context, useMirror: Boolean, target: LocalVoiceInstallTarget,
        onReady: (Context) -> Unit): Boolean {
        val app = context.applicationContext
        return ComponentTasks.start(INSTALL, onStart = {
            val current = _state.value
            _state.value = current.copy(phase = LocalVoiceModelPhase.INSTALLING, detail = "", progress = 0,
                downloadedBytes = 0, totalBytes = assets(target).sumOf { it.bytes }, activeTarget = target)
        }, onComplete = { error ->
            val stt = isInstalled(app, LocalVoiceInstallTarget.STT)
            val tts = isInstalled(app, LocalVoiceInstallTarget.TTS)
            _state.value = LocalVoiceModelState(
                phase = if (error != null) LocalVoiceModelPhase.ERROR
                    else if (stt || tts) LocalVoiceModelPhase.READY else LocalVoiceModelPhase.NOT_INSTALLED,
                detail = if (error is CancellationException) "Model download cancelled."
                    else error?.message ?: "",
                hasModel = stt, hasTtsModel = tts,
                activeTarget = target.takeIf { error != null },
            )
        }) {
            install(app, useMirror, target)
            onReady(app)
        }
    }

    fun cancelInstall() = ComponentTasks.cancel(INSTALL)

    private suspend fun install(app: Context, useMirror: Boolean, target: LocalVoiceInstallTarget) {
        if (isInstalled(app, target)) return
        val base = root(app)
        if (!base.isDirectory) check(base.mkdirs()) { "Unable to create the voice model directory." }
        val stage = File(base, ".download-${UUID.randomUUID()}")
        check(stage.mkdir())
        try {
            val files = assets(target)
            val allBytes = files.sumOf { it.bytes }
            var priorBytes = 0L
            val hosts = if (useMirror) listOf("https://hf-mirror.com", "https://huggingface.co")
                else listOf("https://huggingface.co", "https://hf-mirror.com")
            for (file in files) {
                VoiceModelDownload.download(downloadClient,
                    hosts.map { it + source(target) + "/" + file.name },
                    File(stage, file.name), file.sha, file.bytes, file.bytes,
                    onProgress = { bytes, _ ->
                        val done = priorBytes + bytes
                        _state.value = _state.value.copy(detail = file.name,
                            progress = (done * 100 / allBytes).toInt().coerceIn(0, 99),
                            downloadedBytes = done, totalBytes = allBytes)
                    }, onRetry = { _state.value = _state.value.copy(detail = "Trying alternate model source…") })
                check(File(stage, file.name).length() == file.bytes)
                priorBytes += file.bytes
            }
            _state.value = _state.value.copy(detail = "Checking local model…", progress = null)
            // Verify this exact native engine opens the completed files before reporting ready.
            AndroidVoiceInference.validate(stage, target)
            mutation.withLock {
                val dir = directory(app, target)
                // No existing valid installation is ever removed on a failed download.
                if (!isInstalled(app, target)) {
                    File(stage, READY).writeText("verified")
                    val old = File(base, ".previous-${UUID.randomUUID()}")
                    if (dir.exists()) Files.move(dir.toPath(), old.toPath(), StandardCopyOption.ATOMIC_MOVE)
                    try {
                        Files.move(stage.toPath(), dir.toPath(), StandardCopyOption.ATOMIC_MOVE)
                    } catch (failure: Exception) {
                        if (old.exists() && !dir.exists()) Files.move(old.toPath(), dir.toPath(), StandardCopyOption.ATOMIC_MOVE)
                        throw failure
                    }
                    old.deleteRecursively()
                }
            }
        } finally {
            stage.deleteRecursively()
        }
    }

    suspend fun remove(context: Context, target: LocalVoiceInstallTarget) = withContext(Dispatchers.IO) {
        mutation.withLock {
            try {
                AndroidVoiceInference.withModelReleased(target) {
                    check(directory(context, target).deleteRecursively()) { "Unable to remove model." }
                }
                _state.value = LocalVoiceModelState()
                _state.value = observe(context)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                _state.value = _state.value.copy(phase = LocalVoiceModelPhase.ERROR,
                    activeTarget = target, detail = failure.message ?: "Unable to remove model.")
            }
        }
    }
}
