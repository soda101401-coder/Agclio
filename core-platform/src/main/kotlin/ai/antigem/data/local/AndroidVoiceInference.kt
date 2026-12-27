package ai.antigem.data.local

import android.content.Context
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/** Actual Android JNI inference with no external process, socket, or API credentials. */
object AndroidVoiceInference {
    private val sttMutex = Mutex()
    private val ttsMutex = Mutex()
    private val cleanup = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var tts: OfflineTts? = null
    private var releaseJob: Job? = null
    private val threads get() = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)

    private fun recognizer(dir: File, language: String) = OfflineRecognizer(
        config = OfflineRecognizerConfig(modelConfig = OfflineModelConfig(
            senseVoice = OfflineSenseVoiceModelConfig(
                model = File(dir, "model.int8.onnx").absolutePath,
                language = senseLanguage(language),
                useInverseTextNormalization = true,
            ),
            tokens = File(dir, "tokens.txt").absolutePath,
            numThreads = threads, provider = "cpu", modelType = "sense_voice",
        ))
    )

    private fun synthesizer(dir: File): OfflineTts {
        fun file(name: String) = File(dir, name).absolutePath
        return OfflineTts(config = OfflineTtsConfig(
            model = OfflineTtsModelConfig(
                kokoro = OfflineTtsKokoroModelConfig(
                    model = file("model.int8.onnx"),
                    voices = file("voices.bin"),
                    tokens = file("tokens.txt"),
                    lexicon = listOf("lexicon-us-en.txt", "lexicon-zh.txt").joinToString(",") { file(it) },
                ),
                numThreads = threads, provider = "cpu",
            ),
            ruleFsts = listOf("date-zh.fst", "phone-zh.fst", "number-zh.fst").joinToString(",") { file(it) },
        ))
    }

    private fun senseLanguage(language: String): String = when (language.lowercase().substringBefore('-')) {
        "zh", "en", "yue", "ja", "ko" -> language.lowercase().substringBefore('-')
        else -> "auto"
    }

    internal suspend fun validate(dir: File, target: LocalVoiceInstallTarget) = withContext(Dispatchers.IO) {
        when (target) {
            LocalVoiceInstallTarget.STT -> {
                val asr = recognizer(dir, "")
                try {
                    val stream = asr.createStream()
                    try {
                        stream.acceptWaveform(FloatArray(16_000 / 2), 16_000)
                        asr.decode(stream)
                        asr.getResult(stream)
                    } finally { stream.release() }
                } finally { asr.release() }
            }
            LocalVoiceInstallTarget.TTS -> {
                val engine = synthesizer(dir)
                try {
                    check(engine.sampleRate() == 24_000 && engine.numSpeakers() == AppVoiceModels.KOKORO_VOICES.size) {
                        "Unexpected Kokoro audio format or voice table."
                    }
                    val probe = engine.generate("你好。", AppVoiceModels.KOKORO_VOICES.indexOf(AppVoiceModels.DEFAULT_TTS_VOICE))
                    check(probe.samples.any { it.isFinite() && kotlin.math.abs(it) > 0.0001f }) {
                        "Kokoro returned no audible speech."
                    }
                } finally { engine.release() }
            }
        }
    }

    suspend fun transcribe(context: Context, pcm16: ByteArray, language: String): String = withContext(Dispatchers.IO) {
        sttMutex.withLock {
            check(AppVoiceModels.isInstalled(context, LocalVoiceInstallTarget.STT)) {
                "Download the APP SenseVoice model in Voice settings first."
            }
            val asr = recognizer(AppVoiceModels.directory(context, LocalVoiceInstallTarget.STT), language)
            try {
                val stream = asr.createStream()
                try {
                    val samples = FloatArray(pcm16.size / 2) { i ->
                        ((pcm16[2*i].toInt() and 0xff) or (pcm16[2*i+1].toInt() shl 8)).toShort() / 32768f
                    }
                    stream.acceptWaveform(samples, 16_000)
                    asr.decode(stream)
                    currentCoroutineContext().ensureActive()
                    asr.getResult(stream).text.trim()
                } finally { stream.release() }
            } finally { asr.release() }
        }
    }

    /** The native callback streams to a bounded coroutine channel, retaining one model for adjacent sentences. */
    fun synthesize(context: Context, text: String, voice: String, speed: Float): Flow<ByteArray> = channelFlow {
        ttsMutex.withLock {
            check(AppVoiceModels.isInstalled(context, LocalVoiceInstallTarget.TTS)) {
                "Download the APP Kokoro model in Voice settings first."
            }
            val sid = AppVoiceModels.KOKORO_VOICES.indexOf(voice.ifBlank { AppVoiceModels.DEFAULT_TTS_VOICE })
            check(sid >= 0) { "The selected Kokoro voice is not available." }
            releaseJob?.cancel()
            val engine = tts ?: synthesizer(AppVoiceModels.directory(context, LocalVoiceInstallTarget.TTS)).also {
                tts = it
            }
            val session = currentCoroutineContext()
            var audioReceived = false
            try {
                check(engine.sampleRate() == 24_000 && sid < engine.numSpeakers()) { "Kokoro voice format mismatch." }
                engine.generateWithCallback(text, sid, speed.coerceIn(0.5f, 2f)) { samples ->
                    if (!session.isActive) 0
                    else {
                        val pcm = ByteArray(samples.size * 2)
                        for ((i, sample) in samples.withIndex()) {
                            val value = (sample.coerceIn(-1f, 1f) * 32767f).toInt()
                            pcm[2*i] = value.toByte()
                            pcm[2*i+1] = (value shr 8).toByte()
                        }
                        if (pcm.isNotEmpty()) audioReceived = true
                        if (pcm.isEmpty() || trySendBlocking(pcm).isSuccess) 1 else 0
                    }
                }
                session.ensureActive()
                check(audioReceived) { "Kokoro returned no PCM audio." }
            } finally {
                releaseJob = cleanup.launch {
                    delay(12_000)
                    ttsMutex.withLock { releaseTtsLocked() }
                }
            }
        }
    }.flowOn(Dispatchers.IO)

    fun releaseAfterUse() {
        cleanup.launch {
            ttsMutex.withLock {
                releaseJob?.cancel()
                releaseTtsLocked()
            }
        }
    }

    private fun releaseTtsLocked() {
        tts?.release()
        tts = null
    }

    internal suspend fun withModelReleased(target: LocalVoiceInstallTarget, block: () -> Unit) {
        when (target) {
            LocalVoiceInstallTarget.STT -> sttMutex.withLock { block() }
            LocalVoiceInstallTarget.TTS -> ttsMutex.withLock {
                releaseJob?.cancel()
                releaseTtsLocked()
                block()
            }
        }
    }
}
