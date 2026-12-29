package com.agclio.data.local

import android.content.Context
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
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

    private val sttMutex = Mutex()
    private val batchSttMutex = Mutex()
    private val ttsMutex = Mutex()
    private val cleanup = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var stt: OfflineRecognizer? = null
    private var sttLanguageKey: String? = null
    private var sttReleaseJob: Job? = null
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

    fun prewarm(
        context: Context,
        sttLanguage: String = "",
        includeStt: Boolean = false,
        includeTts: Boolean = false,
        ttsVoice: String = AppVoiceModels.DEFAULT_TTS_VOICE,
    ) {
        val app = context.applicationContext
        if (includeStt && AppVoiceModels.isInstalled(app, LocalVoiceInstallTarget.STT)) {
            cleanup.launch {
                runCatching {
                    sttMutex.withLock {
                        if (!AppVoiceModels.isInstalled(app, LocalVoiceInstallTarget.STT)) return@withLock
                        sttReleaseJob?.cancel()
                        ensureSttLocked(app, sttLanguage)
                        scheduleSttReleaseLocked()
                    }
                }
            }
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
            sttMutex.withLock { releaseSttLocked() }
        }
    }

    private fun releaseSttLocked() {
        stt?.release()
        stt = null
        sttLanguageKey = null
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
            ttsMutex.withLock { releaseTtsLocked() }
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
                val (dataOffset, totalSamples) = findWavDataSpan(raf)
                if (totalSamples <= 0L) return@withLock emptyList()

                val maxWindowSamples = MAX_WINDOW_SEC * ASR_SAMPLE_RATE
                val pcmBytes = ByteArray(maxWindowSamples * 2)
                val windowBuf = FloatArray(maxWindowSamples)
                val asr = recognizer(
                    dir = AppVoiceModels.directory(context, LocalVoiceInstallTarget.STT),
                    language = language,
                    providerSpec = batchCpuProviderSpec(context),
                )
                try {
                    var sampleCursor = 0L
                    while (sampleCursor < totalSamples) {
                        currentCoroutineContext().ensureActive()
                        val remaining = totalSamples - sampleCursor
                        val readSamples = minOf(maxWindowSamples.toLong(), remaining).toInt()
                        if (readSamples <= 0) break

                        val bytesToRead = readSamples * 2
                        raf.seek(dataOffset + sampleCursor * 2L)
                        raf.readFully(pcmBytes, 0, bytesToRead)
                        for (i in 0 until readSamples) {
                            val lo = pcmBytes[2 * i].toInt() and 0xff
                            val hi = pcmBytes[2 * i + 1].toInt() shl 8
                            windowBuf[i] = (lo or hi).toShort() / 32768f
                        }

                        val splitCount = if (remaining <= maxWindowSamples.toLong()) {
                            readSamples
                        } else {
                            findSplitSampleIndex(windowBuf, 0, readSamples, ASR_SAMPLE_RATE)
                                .coerceIn(1, readSamples)
                        }
                        val windowSamples = if (splitCount == windowBuf.size) {
                            windowBuf
                        } else {
                            windowBuf.copyOf(splitCount)
                        }
                        val windowStartMs = (sampleCursor * 1000L) / ASR_SAMPLE_RATE
                        val windowDurationMs = (splitCount.toLong() * 1000L) / ASR_SAMPLE_RATE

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
                        sampleCursor += splitCount.toLong()
                    }
                } finally {
                    asr.release()
                }
            }
            result
        }
    }

    /** Locates the PCM `data` chunk `(offsetBytes, totalSamples)` in a RIFF/WAVE file. */
    private fun findWavDataSpan(raf: RandomAccessFile): Pair<Long, Long> {
        val fileLen = raf.length()
        if (fileLen <= 44L) return 44L to 0L
        var dataOffset = 44L
        var dataSize = (fileLen - 44L).coerceAtLeast(0L)

        val header = ByteArray(12)
        raf.seek(0L)
        raf.readFully(header)
        val isRiff = header[0] == 'R'.code.toByte() && header[1] == 'I'.code.toByte() &&
            header[2] == 'F'.code.toByte() && header[3] == 'F'.code.toByte()
        if (isRiff) {
            var pos = 12L
            val chunkHeader = ByteArray(8)
            while (pos + 8L <= fileLen) {
                raf.seek(pos)
                raf.readFully(chunkHeader)
                val chunkLen = ((chunkHeader[4].toInt() and 0xff) or
                    ((chunkHeader[5].toInt() and 0xff) shl 8) or
                    ((chunkHeader[6].toInt() and 0xff) shl 16) or
                    ((chunkHeader[7].toInt() and 0xff) shl 24)).toLong() and 0xffffffffL
                val isData = chunkHeader[0] == 'd'.code.toByte() && chunkHeader[1] == 'a'.code.toByte() &&
                    chunkHeader[2] == 't'.code.toByte() && chunkHeader[3] == 'a'.code.toByte()
                if (isData) {
                    dataOffset = pos + 8L
                    dataSize = minOf(chunkLen, (fileLen - dataOffset).coerceAtLeast(0L))
                    break
                }
                val nextPos = pos + 8L + chunkLen + (chunkLen and 1L)
                if (nextPos <= pos) break
                pos = nextPos
            }
        }
        return dataOffset to (dataSize / 2L).coerceAtLeast(0L)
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

    fun releaseAfterUse() {
        cleanup.launch {
            ttsMutex.withLock {
                releaseJob?.cancel()
                releaseTtsLocked()
            }
            sttMutex.withLock {
                sttReleaseJob?.cancel()
                releaseSttLocked()
            }
        }
    }

    private fun releaseTtsLocked() {
        tts?.release()
        tts = null
        ttsTarget = null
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
