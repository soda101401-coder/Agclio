package com.agclio.data.local

import android.content.Context
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiser
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiserConfig
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiserGtcrnModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiserModelConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.sqrt

/** Word- or character-level timed transcription unit emitted by offline SenseVoice inference. */
data class TimedVoiceToken(
    val text: String,
    val startMs: Long,
    val endMs: Long,
)

/** Actual Android JNI inference with no external process, socket, or API credentials. */
object AndroidVoiceInference {
    private const val ASR_SAMPLE_RATE = 16_000
    private const val VAD_WINDOW_SAMPLES = 512
    private const val MODEL_IDLE_RELEASE_MS = 45_000L
    private const val TARGET_WINDOW_SEC = 18
    private const val MAX_WINDOW_SEC = 25
    private const val VALLEY_SEARCH_SEC = 5
    private const val ORT_BATCH_CONFIG_NAME = "agclio-ort-batch-stt.cfg"
    private const val GTCRN_MODEL_ASSET = "models/gtcrn_simple.onnx"

    private val denoiseLock = Any()
    private var speechDenoiser: OfflineSpeechDenoiser? = null
    private var denoiseReleaseJob: Job? = null

    private val sttMutex = Mutex()
    private val batchSttMutex = Mutex()
    private val ttsMutex = Mutex()
    private val cleanup = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var stt: OfflineRecognizer? = null
    private var sttLanguageKey: String? = null
    private var sttReleaseJob: Job? = null
    private var batchStt: OfflineRecognizer? = null
    private var batchSttLanguageKey: String? = null
    private var batchSttReleaseJob: Job? = null
    private var tts: OfflineTts? = null
    private var ttsTarget: LocalVoiceInstallTarget? = null
    private var releaseJob: Job? = null
    private val threads get() = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)

    class LocalVadSession internal constructor(private val vad: Vad) {
        private val window = FloatArray(VAD_WINDOW_SAMPLES)
        private var filled = 0
        @Volatile private var closed = false
        @Volatile var sawSpeech: Boolean = false
            private set

        @Synchronized
        fun feedPcm16(pcm16: ByteArray): Boolean {
            if (closed) return false
            val sampleCount = pcm16.size / 2
            var i = 0
            while (i < sampleCount) {
                val lo = pcm16[2 * i].toInt() and 0xff
                val hi = pcm16[2 * i + 1].toInt() shl 8
                window[filled++] = (lo or hi).toShort() / 32768f
                i++
                if (filled == VAD_WINDOW_SAMPLES) {
                    vad.acceptWaveform(window)
                    filled = 0
                    if (vad.isSpeechDetected()) sawSpeech = true
                    if (!vad.empty()) {
                        while (!vad.empty()) vad.pop()
                        return true
                    }
                }
            }
            return false
        }

        @Synchronized
        fun close() {
            if (closed) return
            closed = true
            runCatching { vad.release() }
        }
    }

    fun openVadSession(context: Context, minSilenceSec: Float = 0.45f): LocalVadSession? {
        val model = AppVoiceModels.vadModelFile(context) ?: return null
        return runCatching {
            val vad = Vad(
                config = VadModelConfig(
                    sileroVadModelConfig = SileroVadModelConfig(
                        model = model.absolutePath,
                        threshold = 0.5f,
                        minSilenceDuration = minSilenceSec.coerceIn(0.25f, 1.5f),
                        minSpeechDuration = 0.2f,
                        windowSize = VAD_WINDOW_SAMPLES,
                        maxSpeechDuration = 30.0f,
                    ),
                    sampleRate = ASR_SAMPLE_RATE,
                    numThreads = 1,
                    provider = "cpu",
                    debug = false,
                )
            )
            LocalVadSession(vad)
        }.getOrNull()
    }

    fun prewarmBatchStt(
        context: Context,
        language: String = "zh",
    ) {
        val app = context.applicationContext
        if (!AppVoiceModels.isInstalled(app, LocalVoiceInstallTarget.STT)) return
        cleanup.launch {
            runCatching {
                batchSttMutex.withLock {
                    if (!AppVoiceModels.isInstalled(app, LocalVoiceInstallTarget.STT)) return@withLock
                    batchSttReleaseJob?.cancel()
                    ensureBatchSttLocked(app, language)
                    scheduleBatchSttReleaseLocked()
                }
            }
        }
    }

    fun prewarm(
        context: Context,
        sttLanguage: String = "",
        includeStt: Boolean = false,
        includeBatchStt: Boolean = false,
        includeTts: Boolean = false,
        ttsVoice: String = AppVoiceModels.DEFAULT_TTS_VOICE,
    ) {
        if (includeBatchStt) prewarmBatchStt(context, sttLanguage)
        val app = context.applicationContext
        if (includeStt && AppVoiceModels.isInstalled(app, LocalVoiceInstallTarget.STT)) {
            cleanup.launch { runCatching { prewarmInteractiveStt(app, sttLanguage) { true } } }
        }
        if (includeTts && (AppVoiceModels.isInstalled(app, LocalVoiceInstallTarget.TTS_V10) ||
                AppVoiceModels.isInstalled(app, LocalVoiceInstallTarget.TTS))
        ) {
            cleanup.launch {
                runCatching {
                    ttsMutex.withLock {
                        val (target, _) = AppVoiceModels.resolveTtsSelection(app, ttsVoice)
                        releaseJob?.cancel()
                        ensureTtsLocked(app, target)
                        scheduleTtsReleaseLocked()
                    }
                }
            }
        }
    }

    /** Prepare the already-installed interactive model during user-authorized microphone capture.
     * The capture owns this optional job; it is never a requirement for starting recording. */
    suspend fun prewarmInteractiveStt(context: Context, language: String, stillRecording: () -> Boolean) =
        withContext(Dispatchers.IO) {
            warmInteractiveModelIfOwned(sttMutex, stillRecording,
                { AppVoiceModels.isInstalled(context, LocalVoiceInstallTarget.STT) }) {
                sttReleaseJob?.cancel()
                try {
                    ensureSttLocked(context, language)
                } finally {
                    scheduleSttReleaseLocked()
                }
            }
        }

    private fun recognizer(
        dir: File,
        language: String,
        providerSpec: String = "cpu",
    ) = OfflineRecognizer(
        config = OfflineRecognizerConfig(modelConfig = OfflineModelConfig(
            senseVoice = OfflineSenseVoiceModelConfig(
                model = File(dir, "model.int8.onnx").absolutePath,
                language = senseLanguage(language),
                useInverseTextNormalization = true,
            ),
            tokens = File(dir, "tokens.txt").absolutePath,
            numThreads = threads, provider = providerSpec, modelType = "sense_voice",
        ))
    )

    /**
     * Disables ONNX Runtime `EnableMemPattern` for multi-window batch decoding so repeated
     * variable-length SenseVoice windows do not retain 2x RSS without releasing it.
     */
    private fun batchCpuProviderSpec(context: Context): String = runCatching {
        val cfg = File(context.applicationContext.cacheDir, ORT_BATCH_CONFIG_NAME)
        val content = "EnableMemPattern=0\n"
        if (!cfg.isFile || cfg.readText() != content) {
            cfg.writeText(content)
        }
        "cpu:${cfg.absolutePath}"
    }.getOrDefault("cpu")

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
                        stream.acceptWaveform(FloatArray(ASR_SAMPLE_RATE / 2), ASR_SAMPLE_RATE)
                        asr.decode(stream)
                        asr.getResult(stream)
                    } finally { stream.release() }
                } finally { asr.release() }
            }
            LocalVoiceInstallTarget.TTS, LocalVoiceInstallTarget.TTS_V10 -> {
                val engine = synthesizer(dir)
                val voices = AppVoiceModels.voicesFor(target)
                val defaultVoice = AppVoiceModels.defaultVoiceFor(target)
                try {
                    check(engine.sampleRate() == 24_000 && engine.numSpeakers() == voices.size) {
                        "Unexpected Kokoro audio format or voice table."
                    }
                    val probe = engine.generate("你好。", voices.indexOf(defaultVoice).coerceAtLeast(0))
                    check(probe.samples.any { it.isFinite() && kotlin.math.abs(it) > 0.0001f }) {
                        "Kokoro returned no audible speech."
                    }
                } finally { engine.release() }
            }
        }
    }

    private fun ensureSttLocked(context: Context, language: String): OfflineRecognizer {
        val key = senseLanguage(language)
        val existing = stt
        if (existing != null && sttLanguageKey == key) return existing
        releaseSttLocked()
        return recognizer(AppVoiceModels.directory(context, LocalVoiceInstallTarget.STT), key).also {
            stt = it
            sttLanguageKey = key
        }
    }

    private fun scheduleSttReleaseLocked() {
        sttReleaseJob?.cancel()
        sttReleaseJob = cleanup.launch {
            delay(MODEL_IDLE_RELEASE_MS)
            val timer = currentCoroutineContext()[Job]
            sttMutex.withLock {
                if (sttReleaseJob === timer) {
                    releaseSttLocked()
                    sttReleaseJob = null
                }
            }
        }
    }

    private fun releaseSttLocked() {
        stt?.release()
        stt = null
        sttLanguageKey = null
    }

    private fun ensureBatchSttLocked(context: Context, language: String): OfflineRecognizer {
        val key = senseLanguage(language)
        val existing = batchStt
        if (existing != null && batchSttLanguageKey == key) return existing
        releaseBatchSttLocked()
        return recognizer(
            dir = AppVoiceModels.directory(context, LocalVoiceInstallTarget.STT),
            language = key,
            providerSpec = batchCpuProviderSpec(context),
        ).also {
            batchStt = it
            batchSttLanguageKey = key
        }
    }

    private fun scheduleBatchSttReleaseLocked() {
        batchSttReleaseJob?.cancel()
        batchSttReleaseJob = cleanup.launch {
            delay(MODEL_IDLE_RELEASE_MS)
            batchSttMutex.withLock { releaseBatchSttLocked() }
        }
    }

    private fun releaseBatchSttLocked() {
        batchStt?.release()
        batchStt = null
        batchSttLanguageKey = null
    }

    private fun ensureTtsLocked(context: Context, target: LocalVoiceInstallTarget): OfflineTts {
        val existing = tts
        if (existing != null && ttsTarget == target) return existing
        releaseTtsLocked()
        return synthesizer(AppVoiceModels.directory(context, target)).also {
            tts = it
            ttsTarget = target
        }
    }

    private fun scheduleTtsReleaseLocked() {
        releaseJob?.cancel()
        releaseJob = cleanup.launch {
            delay(MODEL_IDLE_RELEASE_MS)
            val timer = currentCoroutineContext()[Job]
            ttsMutex.withLock {
                if (releaseJob === timer) {
                    releaseTtsLocked()
                    releaseJob = null
                }
            }
        }
    }

    suspend fun transcribe(context: Context, pcm16: ByteArray, language: String): String = withContext(Dispatchers.IO) {
        sttMutex.withLock {
            check(AppVoiceModels.isInstalled(context, LocalVoiceInstallTarget.STT)) {
                "Download the APP SenseVoice model in Voice settings first."
            }
            sttReleaseJob?.cancel()
            val asr = ensureSttLocked(context, language)
            try {
                val stream = asr.createStream()
                try {
                    val samples = FloatArray(pcm16.size / 2) { i ->
                        ((pcm16[2*i].toInt() and 0xff) or (pcm16[2*i+1].toInt() shl 8)).toShort() / 32768f
                    }
                    stream.acceptWaveform(samples, ASR_SAMPLE_RATE)
                    asr.decode(stream)
                    currentCoroutineContext().ensureActive()
                    asr.getResult(stream).text.trim()
                } finally { stream.release() }
            } finally { scheduleSttReleaseLocked() }
        }
    }

    /**
     * Streams a 16 kHz mono 16-bit PCM WAV file in bounded RMS-valley-split windows (<= 25 s each)
     * using a single SenseVoice [OfflineRecognizer] under [batchSttMutex], so long videos stay
     * under ~3 MB heap overhead and never stall interactive voice dictation.
     */
    suspend fun transcribeTimed(
        context: Context,
        wavFile: File,
        language: String = "zh",
        onSound: ((startMs: Long, endMs: Long, emotion: String, event: String) -> Unit)? = null,
    ): List<TimedVoiceToken> = withContext(Dispatchers.IO) {
        batchSttMutex.withLock {
            check(AppVoiceModels.isInstalled(context, LocalVoiceInstallTarget.STT)) {
                "Download the APP SenseVoice model in Voice settings first."
            }
            if (!wavFile.isFile || wavFile.length() <= 44L) return@withLock emptyList()

            val result = mutableListOf<TimedVoiceToken>()
            RandomAccessFile(wavFile, "r").use { raf ->
                val (dataOffset, totalSamples) = VoiceTranscriptionWindowPlanner.findWavDataSpan(raf)
                if (totalSamples <= 0L) return@withLock emptyList()

                val maxWindowSamples = MAX_WINDOW_SEC * ASR_SAMPLE_RATE
                val pcmBytes = ByteArray(maxWindowSamples * 2)
                val windowBuf = FloatArray(maxWindowSamples)

                fun readFloats(startSample: Long, count: Int): Int {
                    val safeCount = count.coerceIn(0, maxWindowSamples)
                    if (safeCount == 0) return 0
                    raf.seek(dataOffset + startSample * 2L)
                    raf.readFully(pcmBytes, 0, safeCount * 2)
                    for (i in 0 until safeCount) {
                        val lo = pcmBytes[2 * i].toInt() and 0xff
                        val hi = pcmBytes[2 * i + 1].toInt() shl 8
                        windowBuf[i] = (lo or hi).toShort() / 32768f
                    }
                    return safeCount
                }

                // Skip extended silence / empty B-roll via Silero VAD (or energy gate fallback)
                // on clips longer than a single SenseVoice window. Keep short clips intact so
                // non-speech audio events (laughter/applause/BGM) are still tagged.
                val decodeWindows = if (totalSamples <= maxWindowSamples.toLong()) {
                    listOf(SampleRange(0L, totalSamples))
                } else {
                    val rawSpeech = detectVadSpeechIntervals(context, raf, dataOffset, totalSamples)
                        ?: VoiceTranscriptionWindowPlanner.detectActiveEnergyIntervals(
                            totalSamples = totalSamples,
                            sampleRate = ASR_SAMPLE_RATE,
                        ) { start, count ->
                            val n = readFloats(start, count)
                            windowBuf.copyOf(n)
                        }
                    val planned = VoiceTranscriptionWindowPlanner.mergeAndBoundIntervals(
                        rawIntervals = rawSpeech,
                        totalSamples = totalSamples,
                        sampleRate = ASR_SAMPLE_RATE,
                        targetWindowSec = TARGET_WINDOW_SEC,
                        maxWindowSec = MAX_WINDOW_SEC,
                    ) { winStart, winEnd ->
                        val n = readFloats(winStart, (winEnd - winStart).toInt())
                        winStart + findSplitSampleIndex(windowBuf, 0, n, ASR_SAMPLE_RATE).toLong()
                    }
                    if (planned.isNotEmpty() || onSound == null) {
                        planned
                    } else {
                        // Preserve event tagging when a clip has only non-speech sound.
                        listOf(SampleRange(0L, minOf(totalSamples, maxWindowSamples.toLong())))
                    }
                }
                if (decodeWindows.isEmpty()) return@withLock emptyList()

                batchSttReleaseJob?.cancel()
                val asr = ensureBatchSttLocked(context, language)
                try {
                    for (window in decodeWindows) {
                        currentCoroutineContext().ensureActive()
                        val sampleCount = window.length.toInt().coerceIn(0, maxWindowSamples)
                        if (sampleCount <= 0) continue

                        val loaded = readFloats(window.startSample, sampleCount)
                        val windowSamples = if (loaded == windowBuf.size) {
                            windowBuf
                        } else {
                            windowBuf.copyOf(loaded)
                        }
                        val windowStartMs = (window.startSample * 1000L) / ASR_SAMPLE_RATE
                        val windowDurationMs = (loaded.toLong() * 1000L) / ASR_SAMPLE_RATE

                        val stream = asr.createStream()
                        try {
                            stream.acceptWaveform(windowSamples, ASR_SAMPLE_RATE)
                            asr.decode(stream)
                            currentCoroutineContext().ensureActive()
                            val decoded = asr.getResult(stream)
                            onSound?.invoke(windowStartMs, windowStartMs + windowDurationMs, decoded.emotion, decoded.event)
                            result += mergeTimedTokens(
                                tokens = decoded.tokens,
                                timestampsSec = decoded.timestamps,
                                fallbackText = decoded.text,
                                windowStartMs = windowStartMs,
                                windowDurationMs = windowDurationMs,
                            )
                        } finally {
                            stream.release()
                        }
                    }
                } finally {
                    scheduleBatchSttReleaseLocked()
                }
            }
            result
        }
    }

    /**
     * Streams the WAV through Silero VAD in 512-sample (32 ms) frames with O(1) heap to locate
     * active speech intervals. Returns `null` if the Silero VAD model is not installed.
     */
    private suspend fun detectVadSpeechIntervals(
        context: Context,
        raf: RandomAccessFile,
        dataOffset: Long,
        totalSamples: Long,
    ): List<SampleRange>? {
        val vadModel = AppVoiceModels.vadModelFile(context) ?: return null
        val vad = runCatching {
            Vad(
                config = VadModelConfig(
                    sileroVadModelConfig = SileroVadModelConfig(
                        model = vadModel.absolutePath,
                        threshold = 0.45f,
                        minSilenceDuration = 0.45f,
                        minSpeechDuration = 0.2f,
                        windowSize = VAD_WINDOW_SAMPLES,
                        maxSpeechDuration = MAX_WINDOW_SEC.toFloat(),
                    ),
                    sampleRate = ASR_SAMPLE_RATE,
                    numThreads = 1,
                    provider = "cpu",
                    debug = false,
                ),
            )
        }.getOrNull() ?: return null

        return try {
            val intervals = ArrayList<SampleRange>()
            val frameBytes = ByteArray(VAD_WINDOW_SAMPLES * 2)
            val frameFloats = FloatArray(VAD_WINDOW_SAMPLES)
            var speechStart = -1L
            var cursor = 0L
            raf.seek(dataOffset)
            while (cursor + VAD_WINDOW_SAMPLES <= totalSamples) {
                currentCoroutineContext().ensureActive()
                raf.readFully(frameBytes)
                for (i in 0 until VAD_WINDOW_SAMPLES) {
                    val lo = frameBytes[2 * i].toInt() and 0xff
                    val hi = frameBytes[2 * i + 1].toInt() shl 8
                    frameFloats[i] = (lo or hi).toShort() / 32768f
                }
                vad.acceptWaveform(frameFloats)
                val active = vad.isSpeechDetected()
                while (!vad.empty()) vad.pop()
                if (active) {
                    if (speechStart < 0L) speechStart = cursor
                } else if (speechStart >= 0L) {
                    intervals.add(SampleRange(speechStart, cursor))
                    speechStart = -1L
                }
                cursor += VAD_WINDOW_SAMPLES.toLong()
            }
            if (speechStart >= 0L) {
                intervals.add(SampleRange(speechStart, totalSamples))
            }
            intervals
        } finally {
            runCatching { vad.release() }
        }
    }

    /**
     * Picks a split point near [TARGET_WINDOW_SEC] (capped at [MAX_WINDOW_SEC]) at the
     * lowest-RMS 100 ms frame in the search band so speech is cut in a natural pause.
     */
    internal fun findSplitSampleIndex(
        samples: FloatArray,
        startSample: Int,
        totalSamples: Int,
        sampleRate: Int = ASR_SAMPLE_RATE,
    ): Int {
        val remaining = totalSamples - startSample
        val maxWindow = MAX_WINDOW_SEC * sampleRate
        if (remaining <= maxWindow) return totalSamples

        val targetEnd = startSample + TARGET_WINDOW_SEC * sampleRate
        val searchStart = (targetEnd - VALLEY_SEARCH_SEC * sampleRate).coerceAtLeast(startSample + sampleRate)
        val searchEnd = minOf(startSample + maxWindow, totalSamples)
        val frameSize = (sampleRate / 10).coerceAtLeast(1) // 100 ms

        var bestIndex = targetEnd.coerceIn(searchStart, searchEnd)
        var bestRms = Double.POSITIVE_INFINITY

        var cursor = searchStart
        while (cursor + frameSize <= searchEnd) {
            var sumSq = 0.0
            for (i in cursor until cursor + frameSize) {
                val s = samples[i].toDouble()
                sumSq += s * s
            }
            val rms = sqrt(sumSq / frameSize)
            if (rms < bestRms) {
                bestRms = rms
                bestIndex = cursor + frameSize / 2
            }
            cursor += frameSize
        }
        return bestIndex
    }

    /**
     * Converts SenseVoice subword tokens + relative timestamps into clean monotonic word/character
     * [TimedVoiceToken]s strictly bounded within `[windowStartMs, windowStartMs + windowDurationMs]`.
     */
    internal fun mergeTimedTokens(
        tokens: Array<String>,
        timestampsSec: FloatArray,
        fallbackText: String,
        windowStartMs: Long,
        windowDurationMs: Long,
    ): List<TimedVoiceToken> {
        val windowEndMs = windowStartMs + windowDurationMs.coerceAtLeast(1L)
        if (tokens.isEmpty() || timestampsSec.size < tokens.size) {
            return distributeFallbackText(fallbackText, windowStartMs, windowEndMs)
        }

        data class RawPiece(
            val text: String,
            val startsNewWord: Boolean,
            val startMs: Long,
            val endMs: Long,
        )

        val pieces = mutableListOf<RawPiece>()
        var lastStartMs = windowStartMs
        for (i in tokens.indices) {
            val raw = tokens[i]
            if (raw.isEmpty() || (raw.startsWith("<|") && raw.endsWith("|>"))) continue
            val startsNewWord = raw.startsWith("\u2581") || raw.startsWith(" ")
            val cleaned = raw.replace("\u2581", "").trim()
            if (cleaned.isEmpty()) continue

            val rawSec = timestampsSec[i]
            val offsetMs = if (rawSec.isFinite() && rawSec > 0f) (rawSec * 1000f).toLong() else 0L
            val startMs = (windowStartMs + offsetMs).coerceIn(lastStartMs, windowEndMs - 1L)
            lastStartMs = startMs

            val nextRawSec = if (i + 1 < timestampsSec.size) timestampsSec[i + 1] else Float.NaN
            val nextStartMs = if (nextRawSec.isFinite() && nextRawSec >= 0f) {
                windowStartMs + (nextRawSec * 1000f).toLong()
            } else {
                minOf(windowEndMs, startMs + 320L)
            }
            val minEndMs = minOf(windowEndMs, startMs + 60L).coerceAtLeast(startMs + 1L)
            val maxEndMs = minOf(windowEndMs, startMs + 650L).coerceAtLeast(minEndMs)
            val endMs = nextStartMs.coerceIn(minEndMs, maxEndMs)

            pieces += RawPiece(
                text = cleaned,
                startsNewWord = startsNewWord,
                startMs = startMs,
                endMs = endMs,
            )
        }

        if (pieces.isEmpty()) {
            return distributeFallbackText(fallbackText, windowStartMs, windowEndMs)
        }

        val merged = mutableListOf<TimedVoiceToken>()
        for (piece in pieces) {
            val isTrailingPunctuation = piece.text.all { it in "，。！？、；：,.!?;:’”）)]】" }
            if (isTrailingPunctuation && merged.isNotEmpty()) {
                val prev = merged.removeAt(merged.lastIndex)
                merged += prev.copy(
                    text = prev.text + piece.text,
                    endMs = minOf(windowEndMs, maxOf(prev.endMs, piece.endMs)),
                )
                continue
            }

            val isContractionJoiner = !piece.startsNewWord && (piece.text == "'" || piece.text == "-")
            val isLatinSubword = !piece.startsNewWord &&
                piece.text.all { it.code < 128 && (it.isLetterOrDigit() || it == '\'' || it == '-') }
            if ((isLatinSubword || isContractionJoiner) && merged.isNotEmpty()) {
                val prev = merged.last()
                val prevTail = prev.text.lastOrNull()
                val prevIsLatin = prevTail != null && prevTail.code < 128 &&
                    (prevTail.isLetterOrDigit() || prevTail == '\'' || prevTail == '-')
                if (prevIsLatin && piece.startMs - prev.endMs <= 220L) {
                    merged[merged.lastIndex] = prev.copy(
                        text = prev.text + piece.text,
                        endMs = minOf(windowEndMs, maxOf(prev.endMs, piece.endMs)),
                    )
                    continue
                }
            }

            merged += TimedVoiceToken(
                text = piece.text,
                startMs = piece.startMs,
                endMs = minOf(windowEndMs, piece.endMs),
            )
        }
        return merged
    }

    private fun distributeFallbackText(
        text: String,
        windowStartMs: Long,
        windowEndMs: Long,
    ): List<TimedVoiceToken> {
        val cleaned = text.replace(Regex("<\\|[^|]+\\|>"), "").trim()
        if (cleaned.isEmpty()) return emptyList()

        val units = mutableListOf<String>()
        val latinBuf = StringBuilder()
        fun flushLatin() {
            if (latinBuf.isNotEmpty()) {
                units += latinBuf.toString()
                latinBuf.clear()
            }
        }
        for (ch in cleaned) {
            when {
                ch.isWhitespace() -> flushLatin()
                ch.code < 128 && (ch.isLetterOrDigit() || ch == '\'' || ch == '-') -> latinBuf.append(ch)
                else -> {
                    flushLatin()
                    units += ch.toString()
                }
            }
        }
        flushLatin()
        if (units.isEmpty()) return emptyList()

        val span = (windowEndMs - windowStartMs).coerceAtLeast(units.size.toLong())
        val step = span.toDouble() / units.size.toDouble()
        return units.mapIndexed { idx, unit ->
            val s = windowStartMs + (idx * step).toLong()
            val e = (windowStartMs + ((idx + 1) * step).toLong()).coerceAtLeast(s + 1L)
            TimedVoiceToken(text = unit, startMs = s, endMs = minOf(windowEndMs, e))
        }
    }

    /** The native callback streams to a bounded coroutine channel, retaining one model for adjacent sentences. */
    fun synthesize(context: Context, text: String, voice: String, speed: Float): Flow<ByteArray> = channelFlow {
        ttsMutex.withLock {
            val (target, sid) = AppVoiceModels.resolveTtsSelection(context, voice)
            releaseJob?.cancel()
            val engine = ensureTtsLocked(context, target)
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
                scheduleTtsReleaseLocked()
            }
        }
    }.flowOn(Dispatchers.IO)

    /**
     * Synchronously denoises mono float PCM samples using the bundled 524 KB GTCRN ONNX model
     * through `sherpa-onnx` [OfflineSpeechDenoiser], resampling the enhanced speech back to the
     * exact input sample count so Media3 audio tracks remain sample-locked.
     */
    fun denoiseSpeechSync(
        context: Context,
        monoSamples: FloatArray,
        sampleRate: Int,
    ): FloatArray? {
        if (monoSamples.isEmpty() || sampleRate <= 0) return monoSamples
        return runCatching {
            synchronized(denoiseLock) {
                denoiseReleaseJob?.cancel()
                val denoiser = speechDenoiser ?: OfflineSpeechDenoiser(
                    assetManager = context.applicationContext.assets,
                    config = OfflineSpeechDenoiserConfig(
                        model = OfflineSpeechDenoiserModelConfig(
                            gtcrn = OfflineSpeechDenoiserGtcrnModelConfig(model = GTCRN_MODEL_ASSET),
                            numThreads = threads.coerceAtMost(2),
                            debug = false,
                            provider = "cpu",
                        ),
                    ),
                ).also { speechDenoiser = it }
                val out = denoiser.run(monoSamples, sampleRate)
                scheduleDenoiseReleaseLocked()
                resampleLinearToLength(out.samples, monoSamples.size)
            }
        }.getOrNull()
    }

    private fun scheduleDenoiseReleaseLocked() {
        denoiseReleaseJob?.cancel()
        denoiseReleaseJob = cleanup.launch {
            delay(MODEL_IDLE_RELEASE_MS)
            synchronized(denoiseLock) {
                releaseDenoiserLocked()
            }
        }
    }

    private fun releaseDenoiserLocked() {
        speechDenoiser?.release()
        speechDenoiser = null
    }

    private fun resampleLinearToLength(input: FloatArray, targetLength: Int): FloatArray {
        if (input.size == targetLength) return input
        if (input.isEmpty() || targetLength <= 0) return FloatArray(targetLength)
        if (input.size == 1) return FloatArray(targetLength) { input[0] }
        val result = FloatArray(targetLength)
        val scale = (input.size - 1).toDouble() / (targetLength - 1).coerceAtLeast(1).toDouble()
        for (i in 0 until targetLength) {
            val pos = i * scale
            val lo = pos.toInt().coerceIn(0, input.lastIndex)
            val hi = (lo + 1).coerceAtMost(input.lastIndex)
            val frac = (pos - lo).toFloat()
            result[i] = input[lo] + (input[hi] - input[lo]) * frac
        }
        return result
    }

    private fun releaseTtsLocked() {
        tts?.release()
        tts = null
        ttsTarget = null
    }

    /** Release idle ONNX models under Android memory pressure without interrupting active inference. */
    fun trimMemory() {
        cleanup.launch {
            if (sttMutex.tryLock()) {
                try {
                    sttReleaseJob?.cancel()
                    sttReleaseJob = null
                    releaseSttLocked()
                } finally {
                    sttMutex.unlock()
                }
            }
            if (batchSttMutex.tryLock()) {
                try {
                    batchSttReleaseJob?.cancel()
                    batchSttReleaseJob = null
                    releaseBatchSttLocked()
                } finally {
                    batchSttMutex.unlock()
                }
            }
            if (ttsMutex.tryLock()) {
                try {
                    releaseJob?.cancel()
                    releaseJob = null
                    releaseTtsLocked()
                } finally {
                    ttsMutex.unlock()
                }
            }
            synchronized(denoiseLock) {
                denoiseReleaseJob?.cancel()
                denoiseReleaseJob = null
                releaseDenoiserLocked()
            }
        }
    }

    internal suspend fun withModelReleased(target: LocalVoiceInstallTarget, block: () -> Unit) {
        when (target) {
            LocalVoiceInstallTarget.STT -> sttMutex.withLock {
                sttReleaseJob?.cancel()
                releaseSttLocked()
                batchSttMutex.withLock { block() }
            }
            LocalVoiceInstallTarget.TTS, LocalVoiceInstallTarget.TTS_V10 -> ttsMutex.withLock {
                releaseJob?.cancel()
                if (ttsTarget == target) releaseTtsLocked()
                block()
            }
        }
    }
}


/** Check owner and the real installed artifact only after the existing native model lock is held. */
internal suspend fun warmInteractiveModelIfOwned(
    mutex: Mutex,
    stillOwned: () -> Boolean,
    installed: () -> Boolean,
    prepare: () -> Unit,
) = mutex.withLock {
    if (stillOwned() && installed() && stillOwned()) {
        currentCoroutineContext().ensureActive()
        prepare()
    }
}
