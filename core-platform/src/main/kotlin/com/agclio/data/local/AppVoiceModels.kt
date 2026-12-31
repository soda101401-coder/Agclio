package com.agclio.data.local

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
enum class LocalVoiceInstallTarget { STT, TTS, TTS_V10 }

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
    val hasTtsV11: Boolean = false,
    val hasTtsV10: Boolean = false,
    val hasVadModel: Boolean = false,
)

data class KokoroVoiceOption(
    val id: String,
    val zhLabel: String,
    val enLabel: String,
    val zhStyle: String,
    val enStyle: String,
    val pack: LocalVoiceInstallTarget,
    val featured: Boolean = false,
)

/** APP-private models and explicit on-demand install. No Linux environment, CLI, Node or HTTP daemon. */
object AppVoiceModels {
    const val MODEL_ID = "sensevoice-small-int8"
    const val VAD_MODEL_ID = "silero-vad-v5"
    const val SPLEETER_MODEL_ID = "sherpa-onnx-spleeter-2stems-fp16"
    const val TTS_MODEL_ID = "kokoro-int8-multi-lang-v1_1"
    const val TTS_V10_MODEL_ID = "kokoro-int8-multi-lang-v1_0"
    const val DEFAULT_TTS_VOICE = "zf_001"
    const val DEFAULT_TTS_V10_VOICE = "zf_xiaoxiao"
    const val LEGACY_ENDPOINT = "http://127.0.0.1:18765/v1"
    private const val INSTALL = "voice:models:install"
    private const val READY = ".verified-v1"

    // The exact order from id2speaker in the verified upstream Kokoro v1.1-zh int8 ONNX.
    val KOKORO_VOICES = ("af_maple,af_sol,bf_vale,zf_001,zf_002,zf_003,zf_004,zf_005,zf_006,zf_007,zf_008," +
        "zf_017,zf_018,zf_019,zf_021,zf_022,zf_023,zf_024,zf_026,zf_027,zf_028,zf_032,zf_036,zf_038,zf_039,zf_040," +
        "zf_042,zf_043,zf_044,zf_046,zf_047,zf_048,zf_049,zf_051,zf_059,zf_060,zf_067,zf_070,zf_071,zf_072,zf_073," +
        "zf_074,zf_075,zf_076,zf_077,zf_078,zf_079,zf_083,zf_084,zf_085,zf_086,zf_087,zf_088,zf_090,zf_092,zf_093," +
        "zf_094,zf_099,zm_009,zm_010,zm_011,zm_012,zm_013,zm_014,zm_015,zm_016,zm_020,zm_025,zm_029,zm_030,zm_031," +
        "zm_033,zm_034,zm_035,zm_037,zm_041,zm_045,zm_050,zm_052,zm_053,zm_054,zm_055,zm_056,zm_057,zm_058,zm_061," +
        "zm_062,zm_063,zm_064,zm_065,zm_066,zm_068,zm_069,zm_080,zm_081,zm_082,zm_089,zm_091,zm_095,zm_096,zm_097," +
        "zm_098,zm_100").split(',')

    // The exact order from id2speaker in the verified upstream Kokoro v1.0 multi-lang int8 ONNX (54 speakers).
    val KOKORO_V10_VOICES = ("af_alloy,af_aoede,af_bella,af_heart,af_jessica,af_kore,af_nicole,af_nova,af_river," +
        "af_sarah,af_sky,am_adam,am_echo,am_eric,am_fenrir,am_liam,am_michael,am_onyx,am_puck,am_santa,bf_alice," +
        "bf_emma,bf_isabella,bf_lily,bm_daniel,bm_fable,bm_george,bm_lewis,ef_dora,em_alex,ff_siwis,hf_alpha," +
        "hf_beta,hm_omega,hm_psi,if_sara,im_nicola,jf_alpha,jf_gongitsune,jf_nezumi,jf_tebukuro,jm_kumo,pf_dora," +
        "pm_alex,pm_santa,zf_xiaobei,zf_xiaoni,zf_xiaoxiao,zf_xiaoyi,zm_yunjian,zm_yunxi,zm_yunxia,zm_yunyang," +
        "em_santa").split(',')

    private val FEATURED_V10 = listOf(
        KokoroVoiceOption("zf_xiaoxiao", "晓晓 (zf_xiaoxiao)", "Xiaoxiao (zf_xiaoxiao)", "自然温柔中文女声 · v1.0", "Warm natural Mandarin female · v1.0", LocalVoiceInstallTarget.TTS_V10, true),
        KokoroVoiceOption("zf_xiaobei", "晓北 (zf_xiaobei)", "Xiaobei (zf_xiaobei)", "亲切柔和中文女声 · v1.0", "Soft friendly Mandarin female · v1.0", LocalVoiceInstallTarget.TTS_V10, true),
        KokoroVoiceOption("zf_xiaoni", "晓妮 (zf_xiaoni)", "Xiaoni (zf_xiaoni)", "清晰利落中文女声 · v1.0", "Crisp Mandarin female · v1.0", LocalVoiceInstallTarget.TTS_V10, true),
        KokoroVoiceOption("zf_xiaoyi", "晓伊 (zf_xiaoyi)", "Xiaoyi (zf_xiaoyi)", "轻快活泼中文女声 · v1.0", "Lively Mandarin female · v1.0", LocalVoiceInstallTarget.TTS_V10, true),
        KokoroVoiceOption("zm_yunxi", "云希 (zm_yunxi)", "Yunxi (zm_yunxi)", "阳光自然中文男声 · v1.0", "Natural Mandarin male · v1.0", LocalVoiceInstallTarget.TTS_V10, true),
        KokoroVoiceOption("zm_yunjian", "云健 (zm_yunjian)", "Yunjian (zm_yunjian)", "沉稳中文男声 · v1.0", "Steady Mandarin male · v1.0", LocalVoiceInstallTarget.TTS_V10, true),
        KokoroVoiceOption("af_heart", "Heart (af_heart)", "Heart (af_heart)", "美式英文高分女声 · Grade A", "Top-rated US English female · Grade A", LocalVoiceInstallTarget.TTS_V10, true),
        KokoroVoiceOption("af_bella", "Bella (af_bella)", "Bella (af_bella)", "温柔美式英文女声 · Grade A-", "Warm US English female · Grade A-", LocalVoiceInstallTarget.TTS_V10, true),
        KokoroVoiceOption("af_aoede", "Aoede (af_aoede)", "Aoede (af_aoede)", "轻松对话英文女声 · v1.0", "Relaxed conversational English female · v1.0", LocalVoiceInstallTarget.TTS_V10, true),
        KokoroVoiceOption("af_sky", "Sky (af_sky)", "Sky (af_sky)", "清亮美式英文女声 · v1.0", "Bright US English female · v1.0", LocalVoiceInstallTarget.TTS_V10, true),
        KokoroVoiceOption("bf_emma", "Emma (bf_emma)", "Emma (bf_emma)", "自然英式英文女声 · v1.0", "Natural UK English female · v1.0", LocalVoiceInstallTarget.TTS_V10, true),
        KokoroVoiceOption("am_puck", "Puck (am_puck)", "Puck (am_puck)", "轻快美式英文男声 · v1.0", "Upbeat US English male · v1.0", LocalVoiceInstallTarget.TTS_V10, true),
    )

    private val FEATURED_V11 = listOf(
        KokoroVoiceOption("zf_001", "中文女声 001 (zf_001)", "Mandarin Female 001 (zf_001)", "最稳默认中文女声 · v1.1", "Balanced Mandarin female · v1.1", LocalVoiceInstallTarget.TTS, true),
        KokoroVoiceOption("zf_002", "中文女声 002 (zf_002)", "Mandarin Female 002 (zf_002)", "自然清晰中文女声 · v1.1", "Clear natural Mandarin female · v1.1", LocalVoiceInstallTarget.TTS, true),
        KokoroVoiceOption("zf_004", "中文女声 004 (zf_004)", "Mandarin Female 004 (zf_004)", "明亮对话中文女声 · v1.1", "Bright conversational Mandarin female · v1.1", LocalVoiceInstallTarget.TTS, true),
        KokoroVoiceOption("zf_017", "中文女声 017 (zf_017)", "Mandarin Female 017 (zf_017)", "柔和日常中文女声 · v1.1", "Soft everyday Mandarin female · v1.1", LocalVoiceInstallTarget.TTS, true),
        KokoroVoiceOption("zf_021", "中文女声 021 (zf_021)", "Mandarin Female 021 (zf_021)", "温和对话中文女声 · v1.1", "Gentle conversational Mandarin female · v1.1", LocalVoiceInstallTarget.TTS, true),
        KokoroVoiceOption("zf_049", "中文女声 049 (zf_049)", "Mandarin Female 049 (zf_049)", "轻柔中文女声 · v1.1", "Smooth Mandarin female · v1.1", LocalVoiceInstallTarget.TTS, true),
        KokoroVoiceOption("zm_009", "中文男声 009 (zm_009)", "Mandarin Male 009 (zm_009)", "清晰中文男声 · v1.1", "Clear Mandarin male · v1.1", LocalVoiceInstallTarget.TTS, true),
        KokoroVoiceOption("af_maple", "Maple (af_maple)", "Maple (af_maple)", "美式英文女声 · v1.1", "US English female · v1.1", LocalVoiceInstallTarget.TTS, true),
    )

    private val FEATURED_BY_ID = (FEATURED_V10 + FEATURED_V11).associateBy { it.id }

    fun availableTtsVoices(state: LocalVoiceModelState = _state.value): List<String> {
        val out = LinkedHashSet<String>()
        if (state.hasTtsV10) {
            FEATURED_V10.forEach { out.add(it.id) }
            out.addAll(KOKORO_V10_VOICES)
        }
        if (state.hasTtsV11) {
            FEATURED_V11.forEach { out.add(it.id) }
            out.addAll(KOKORO_VOICES)
        }
        return if (out.isEmpty()) KOKORO_VOICES else out.toList()
    }

    fun voiceLabel(id: String, zh: Boolean): String = FEATURED_BY_ID[id]?.let {
        if (zh) it.zhLabel else it.enLabel
    } ?: id

    fun voiceSubtitle(id: String, zh: Boolean): String? = FEATURED_BY_ID[id]?.let {
        if (zh) it.zhStyle else it.enStyle
    } ?: when {
        id.startsWith("zf_") -> if (zh) "中文女声 · Kokoro" else "Mandarin female · Kokoro"
        id.startsWith("zm_") -> if (zh) "中文男声 · Kokoro" else "Mandarin male · Kokoro"
        id.startsWith("af_") -> if (zh) "美式英文女声 · Kokoro" else "US English female · Kokoro"
        id.startsWith("am_") -> if (zh) "美式英文男声 · Kokoro" else "US English male · Kokoro"
        id.startsWith("bf_") -> if (zh) "英式英文女声 · Kokoro" else "UK English female · Kokoro"
        id.startsWith("bm_") -> if (zh) "英式英文男声 · Kokoro" else "UK English male · Kokoro"
        else -> null
    }

    fun voiceBadge(id: String, zh: Boolean): String? = when {
        id == "af_heart" -> "Grade A"
        id == "af_bella" -> "Grade A-"
        FEATURED_BY_ID[id]?.featured == true -> if (zh) "精选" else "Featured"
        else -> null
    }

    fun previewSampleText(id: String, zh: Boolean): String = when {
        id.startsWith("af_") || id.startsWith("am_") || id.startsWith("bf_") || id.startsWith("bm_") ->
            "Hi there, I am ready to help you right away."
        id.startsWith("zf_") || id.startsWith("zm_") ->
            "你好，我已经准备好了，随时可以帮你处理手机上的任务。"
        zh -> "你好，我已经准备好了，随时可以帮你处理任务。"
        else -> "Hi there, I am ready to help you right away."
    }

    private val _state = MutableStateFlow(LocalVoiceModelState())
    val state: StateFlow<LocalVoiceModelState> = _state.asStateFlow()
    private val mutation = Mutex()
    private val vadMutation = Mutex()
    private val downloadClient by lazy {
        SharedHttpClient.root.newBuilder().connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS).followRedirects(true).build()
    }

    private fun root(context: Context) = File(context.applicationContext.filesDir, "voice-models")
    internal fun directory(context: Context, target: LocalVoiceInstallTarget): File =
        File(root(context), when (target) {
            LocalVoiceInstallTarget.STT -> MODEL_ID
            LocalVoiceInstallTarget.TTS -> TTS_MODEL_ID
            LocalVoiceInstallTarget.TTS_V10 -> TTS_V10_MODEL_ID
        })
    private fun vadDirectory(context: Context): File = File(root(context), VAD_MODEL_ID)
    private fun spleeterDirectory(context: Context): File = File(root(context), SPLEETER_MODEL_ID)
    private val spleeterMutation = Mutex()

    private data class Asset(val name: String, val bytes: Long, val sha: String)
    private val sense = listOf(
        Asset("tokens.txt", 315894L, "f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc"),
        Asset("model.int8.onnx", 239233841L, "c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51")
    )
    private val sileroVad = Asset(
        "silero_vad_v5.onnx",
        2313101L,
        "6b99cbfd39246b6706f98ec13c7c50c6b299181f2474fa05cbc8046acc274396"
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
    private val kokoroV10 = listOf(
        Asset("tokens.txt", 687L, "6ebb6bb288f20f3ae8d004d3c2ca27697da27c037d75e81a60e2a6a663f95425"),
        Asset("lexicon-us-en.txt", 5956885L, "7daaab53a181be9885b853a8582bf1838186317e5dadacbcef9c426d6fa0da14"),
        Asset("lexicon-zh.txt", 2367843L, "5d099518aaa253253f4d65ea4a7d09cda204102fa2a44f929babc2ec3da3725c"),
        Asset("date-zh.fst", 59154L, "eb8aa079ae3cb81d8f4404992f39d61a0cb990947512b5b8d1e54d1f6980e718"),
        Asset("number-zh.fst", 64482L, "743f402181fcfebf76cc2f0546b71fa26476e626fbe4e460fb7b4c3a7a8bd5bd"),
        Asset("phone-zh.fst", 88630L, "1ac2b6fa56b1442320c4de7db08353bab8963a2b57f365eebcdd3a2d3562f8d7"),
        Asset("LICENSE", 11358L, "cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30"),
        Asset("model.int8.onnx", 114260535L, "6bd8278f9da7ef00b4efba1478b05a8d284187dc3de441685ffe23e96c13ec61"),
        Asset("voices.bin", 28200960L, "1c5a5b983d3d50d8586d437a51f3faa2da7919ce76a013c081e65671a3447c29"),
    )

    private fun assets(target: LocalVoiceInstallTarget) = when (target) {
        LocalVoiceInstallTarget.STT -> sense
        LocalVoiceInstallTarget.TTS -> kokoro
        LocalVoiceInstallTarget.TTS_V10 -> kokoroV10
    }
    private fun source(target: LocalVoiceInstallTarget) = when (target) {
        LocalVoiceInstallTarget.STT ->
            "/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/2365baeacb507f821a0c8120fcee3d484dba7a07"
        LocalVoiceInstallTarget.TTS ->
            "/csukuangfj/kokoro-int8-multi-lang-v1_1/resolve/155831f1b4ba23b1f5c058be6a61df90cefb2a37"
        LocalVoiceInstallTarget.TTS_V10 ->
            "/csukuangfj/kokoro-int8-multi-lang-v1_0/resolve/d384ef19c482b7ada4a247f3441a652c9c3a7c87"
    }
    private const val VAD_SOURCE = "/csukuangfj/vad/resolve/fba88cd2e921609e7675c3aaf51e0b9b295da4bc"
    private const val SPLEETER_SOURCE = "/csukuangfj/sherpa-onnx-spleeter-2stems-fp16/resolve/93ba771920ade509f8cbd6825b1a90856c797e08"
    private val spleeterAssets = listOf(
        Asset("vocals.fp16.onnx", 19681017L, "24cef84aedcd1fe87c0b743ef3370ad34dc1fabf6c9014d6128a75a538c7b668"),
        Asset("accompaniment.fp16.onnx", 19681024L, "d14cea55793cc531a5875f5f4da08207d1c5ab9292e8e0099a104eecb014fcc0"),
    )

    internal fun voicesFor(target: LocalVoiceInstallTarget): List<String> = when (target) {
        LocalVoiceInstallTarget.TTS_V10 -> KOKORO_V10_VOICES
        else -> KOKORO_VOICES
    }

    internal fun defaultVoiceFor(target: LocalVoiceInstallTarget): String = when (target) {
        LocalVoiceInstallTarget.TTS_V10 -> DEFAULT_TTS_V10_VOICE
        else -> DEFAULT_TTS_VOICE
    }

    internal fun isInstalled(context: Context, target: LocalVoiceInstallTarget): Boolean {
        val dir = directory(context, target)
        return File(dir, READY).isFile && assets(target).all { File(dir, it.name).length() == it.bytes }
    }

    /** Identity of the verified local model and the actually installed VAD used for batch ASR.
     * No model hashing/download is performed on the video hot path. */
    fun installedBatchAsrIdentity(context: Context): String? {
        if (!isInstalled(context, LocalVoiceInstallTarget.STT)) return null
        return buildString {
            append(MODEL_ID)
            for (asset in sense) append('|').append(asset.sha)
            append("|vad=").append(if (vadModelFile(context) != null) sileroVad.sha else "energy")
        }
    }

    internal fun vadModelFile(context: Context): File? {
        val dir = vadDirectory(context)
        val model = File(dir, sileroVad.name)
        return model.takeIf { File(dir, READY).isFile && it.length() == sileroVad.bytes }
    }

    fun isSpleeterInstalled(context: Context): Boolean = spleeterModelFiles(context) != null

    fun spleeterModelFiles(context: Context): Pair<File, File>? {
        val dir = spleeterDirectory(context)
        if (!File(dir, READY).isFile) return null
        val vocals = File(dir, spleeterAssets[0].name)
        val acc = File(dir, spleeterAssets[1].name)
        return if (vocals.length() == spleeterAssets[0].bytes && acc.length() == spleeterAssets[1].bytes) {
            vocals to acc
        } else {
            null
        }
    }

    suspend fun ensureSpleeterModel(
        context: Context,
        useMirror: Boolean = false,
        onProgress: (percent: Int, downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _, _ -> },
    ): Boolean = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        if (spleeterModelFiles(app) != null) {
            val total = spleeterAssets.sumOf { it.bytes }
            onProgress(100, total, total)
            return@withContext true
        }
        spleeterMutation.withLock {
            if (spleeterModelFiles(app) != null) {
                val total = spleeterAssets.sumOf { it.bytes }
                onProgress(100, total, total)
                return@withLock true
            }
            val base = root(app)
            if (!base.isDirectory && !base.mkdirs()) return@withLock false
            val stage = File(base, ".spleeter-download-${UUID.randomUUID()}")
            if (!stage.mkdir()) return@withLock false
            val totalBytes = spleeterAssets.sumOf { it.bytes }
            var completedBefore = 0L
            try {
                val hosts = if (useMirror) {
                    listOf("https://hf-mirror.com", "https://huggingface.co")
                } else {
                    listOf("https://huggingface.co", "https://hf-mirror.com")
                }
                for (asset in spleeterAssets) {
                    val dest = File(stage, asset.name)
                    VoiceModelDownload.download(
                        downloadClient,
                        hosts.map { it + SPLEETER_SOURCE + "/" + asset.name },
                        dest,
                        asset.sha,
                        asset.bytes,
                        asset.bytes,
                        onProgress = { fileDone, _ ->
                            val done = (completedBefore + fileDone).coerceAtMost(totalBytes)
                            val pct = ((done * 100L) / totalBytes.coerceAtLeast(1L)).toInt().coerceIn(0, 99)
                            onProgress(pct, done, totalBytes)
                        },
                        onRetry = {},
                    )
                    if (dest.length() != asset.bytes) return@withLock false
                    completedBefore += asset.bytes
                }
                File(stage, READY).writeText("verified")
                val dir = spleeterDirectory(app)
                if (dir.exists()) dir.deleteRecursively()
                Files.move(stage.toPath(), dir.toPath(), StandardCopyOption.ATOMIC_MOVE)
                onProgress(100, totalBytes, totalBytes)
                true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                false
            } finally {
                if (stage.exists()) stage.deleteRecursively()
            }
        }
    }

    suspend fun removeSpleeterModel(context: Context) = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        spleeterMutation.withLock {
            val dir = spleeterDirectory(app)
            if (dir.exists()) dir.deleteRecursively()
        }
    }

    internal fun resolveTtsSelection(context: Context, requestedVoice: String): Pair<LocalVoiceInstallTarget, Int> {
        val voice = requestedVoice.trim()
        val hasV10 = isInstalled(context, LocalVoiceInstallTarget.TTS_V10)
        val hasV11 = isInstalled(context, LocalVoiceInstallTarget.TTS)
        check(hasV10 || hasV11) { "Download a local Kokoro TTS model in Voice settings first." }
        if (hasV10) {
            val sid = KOKORO_V10_VOICES.indexOf(voice)
            if (sid >= 0) return LocalVoiceInstallTarget.TTS_V10 to sid
        }
        if (hasV11) {
            val sid = KOKORO_VOICES.indexOf(voice)
            if (sid >= 0) return LocalVoiceInstallTarget.TTS to sid
        }
        return if (hasV10) {
            LocalVoiceInstallTarget.TTS_V10 to KOKORO_V10_VOICES.indexOf(DEFAULT_TTS_V10_VOICE).coerceAtLeast(0)
        } else {
            LocalVoiceInstallTarget.TTS to KOKORO_VOICES.indexOf(DEFAULT_TTS_VOICE).coerceAtLeast(0)
        }
    }

    fun observe(context: Context): LocalVoiceModelState {
        val current = _state.value
        if (current.phase == LocalVoiceModelPhase.INSTALLING || current.phase == LocalVoiceModelPhase.ERROR) return current
        val stt = isInstalled(context, LocalVoiceInstallTarget.STT)
        val ttsV11 = isInstalled(context, LocalVoiceInstallTarget.TTS)
        val ttsV10 = isInstalled(context, LocalVoiceInstallTarget.TTS_V10)
        val tts = ttsV11 || ttsV10
        val vad = vadModelFile(context) != null
        return LocalVoiceModelState(
            phase = if (stt || tts) LocalVoiceModelPhase.READY else LocalVoiceModelPhase.NOT_INSTALLED,
            hasModel = stt,
            hasTtsModel = tts,
            ttsModelId = if (ttsV10 && !ttsV11) TTS_V10_MODEL_ID else TTS_MODEL_ID,
            hasTtsV11 = ttsV11,
            hasTtsV10 = ttsV10,
            hasVadModel = vad,
        )
    }

    suspend fun ensureVadModel(context: Context, useMirror: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        if (vadModelFile(app) != null) return@withContext true
        vadMutation.withLock {
            if (vadModelFile(app) != null) return@withLock true
            val base = root(app)
            if (!base.isDirectory && !base.mkdirs()) return@withLock false
            val stage = File(base, ".vad-download-${UUID.randomUUID()}")
            if (!stage.mkdir()) return@withLock false
            try {
                val hosts = if (useMirror) listOf("https://hf-mirror.com", "https://huggingface.co")
                    else listOf("https://huggingface.co", "https://hf-mirror.com")
                val dest = File(stage, sileroVad.name)
                VoiceModelDownload.download(
                    downloadClient,
                    hosts.map { it + VAD_SOURCE + "/" + sileroVad.name },
                    dest,
                    sileroVad.sha,
                    sileroVad.bytes,
                    sileroVad.bytes,
                    onProgress = { _, _ -> },
                    onRetry = {}
                )
                if (dest.length() != sileroVad.bytes) return@withLock false
                File(stage, READY).writeText("verified")
                val dir = vadDirectory(app)
                if (dir.exists()) dir.deleteRecursively()
                Files.move(stage.toPath(), dir.toPath(), StandardCopyOption.ATOMIC_MOVE)
                if (_state.value.phase != LocalVoiceModelPhase.INSTALLING) {
                    _state.value = observe(app)
                }
                true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            } finally {
                stage.deleteRecursively()
            }
        }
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
            val ttsV11 = isInstalled(app, LocalVoiceInstallTarget.TTS)
            val ttsV10 = isInstalled(app, LocalVoiceInstallTarget.TTS_V10)
            val tts = ttsV11 || ttsV10
            val vad = vadModelFile(app) != null
            _state.value = LocalVoiceModelState(
                phase = if (error != null) LocalVoiceModelPhase.ERROR
                    else if (stt || tts) LocalVoiceModelPhase.READY else LocalVoiceModelPhase.NOT_INSTALLED,
                detail = if (error is CancellationException) "Model download cancelled."
                    else error?.message ?: "",
                hasModel = stt, hasTtsModel = tts,
                ttsModelId = if (ttsV10 && !ttsV11) TTS_V10_MODEL_ID else TTS_MODEL_ID,
                hasTtsV11 = ttsV11, hasTtsV10 = ttsV10, hasVadModel = vad,
                activeTarget = target.takeIf { error != null },
            )
        }) {
            install(app, useMirror, target)
            if (target == LocalVoiceInstallTarget.STT) {
                ensureVadModel(app, useMirror)
            }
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
