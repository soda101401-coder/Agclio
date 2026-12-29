package com.agclio.core.video

import android.content.Context
import android.net.Uri
import com.agclio.data.local.AndroidVoiceInference
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Offline script-to-voiceover synthesizer backed by Agclio's local Kokoro TTS engine
 * ([AndroidVoiceInference.synthesize], 24 kHz mono 16-bit PCM).
 *
 * Produces:
 * - A standard RIFF/WAVE `.wav` file ready to register as an [AssetKind.AUDIO] voiceover asset.
 * - Exact sentence-level timed [Token]s derived directly from synthesized PCM sample counts,
 *   serving as the timeline backbone for short-form script-to-montage editing and captions.
 */
enum class VoiceoverProvider {
    AUTO,
    CUSTOM_OPENAI,
    AZURE,
    LOCAL_KOKORO,
}

data class LocalKokoroVoice(
    val id: String,
    val displayName: String,
    val styleHint: String,
)

object VideoVoiceoverSynthesizer {
    private const val PREFS_NAME = "agclio_video_voiceover_prefs"
    private const val KEY_PROVIDER = "preferred_provider"

    val LOCAL_KOKORO_VOICES: List<LocalKokoroVoice> = listOf(
        LocalKokoroVoice("zf_xiaobei", "晓北（离线女声）", "清晰自然 · 纯本地"),
        LocalKokoroVoice("zm_yunxi", "云希（离线男声）", "沉稳叙事 · 纯本地"),
    )

    fun loadPreferredProvider(context: Context): VoiceoverProvider {
        val raw = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_PROVIDER, null)
            .orEmpty()
        return VoiceoverProvider.entries.firstOrNull { it.name == raw } ?: VoiceoverProvider.AUTO
    }

    fun savePreferredProvider(context: Context, provider: VoiceoverProvider) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PROVIDER, provider.name)
            .apply()
    }

    const val SAMPLE_RATE_HZ: Int = 24_000
    const val CHANNELS: Int = 1
    const val BITS_PER_SAMPLE: Int = 16
    const val BYTES_PER_SAMPLE: Int = (BITS_PER_SAMPLE / 8) * CHANNELS

    data class VoiceoverResult(
        val wavFile: File,
        val contentUri: String,
        val probe: MediaProbe,
        val transcript: Transcript,
        val providerLabel: String = "AI 配音",
    )

    /**
     * Splits a Chinese/English script into clean natural sentences for per-sentence synthesis
     * and exact timeline alignment.
     */
    internal fun splitScriptSentences(script: String): List<String> {
        val trimmed = script.trim()
        if (trimmed.isEmpty()) return emptyList()
        val out = mutableListOf<String>()
        val current = StringBuilder()
        for (ch in trimmed) {
            if (ch == '\r') continue
            if (ch == '\n') {
                val s = current.toString().trim()
                if (s.isNotEmpty()) out += s
                current.clear()
                continue
            }
            current.append(ch)
            if (ch == '。' || ch == '！' || ch == '？' || ch == '!' || ch == '?' || ch == ';' || ch == '；') {
                val s = current.toString().trim()
                if (s.isNotEmpty()) out += s
                current.clear()
            }
        }
        val tail = current.toString().trim()
        if (tail.isNotEmpty()) out += tail
        return out
    }

    /** Computes exact duration in milliseconds for [pcmByteCount] bytes of 24 kHz mono 16-bit PCM. */
    internal fun pcmBytesToDurationMs(pcmByteCount: Long): Long {
        if (pcmByteCount <= 0L) return 0L
        return (pcmByteCount * 1000L) / (SAMPLE_RATE_HZ.toLong() * BYTES_PER_SAMPLE.toLong())
    }

    /** Builds a standard 44-byte RIFF/WAVE header for 24 kHz mono 16-bit PCM audio. */
    internal fun buildWavHeader(pcmByteCount: Int): ByteArray {
        val byteRate = SAMPLE_RATE_HZ * BYTES_PER_SAMPLE
        val totalDataLen = pcmByteCount + 36
        return ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(totalDataLen)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16) // PCM fmt chunk size
            putShort(1.toShort()) // PCM format
            putShort(CHANNELS.toShort())
            putInt(SAMPLE_RATE_HZ)
            putInt(byteRate)
            putShort(BYTES_PER_SAMPLE.toShort())
            putShort(BITS_PER_SAMPLE.toShort())
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(pcmByteCount)
        }.array()
    }

    /**
     * Synthesizes [script] automatically via official Azure AI Speech REST TTS when configured
     * (zero download, 24 kHz mono 16-bit PCM), falling back to local offline Kokoro TTS otherwise.
     */
    suspend fun synthesizeScriptAuto(
        context: Context,
        script: String,
        outputFile: File,
        voice: String? = null,
        speed: Float = 1.05f,
        pauseBetweenSentencesMs: Long = 160L,
        language: String = "zh",
        provider: VoiceoverProvider? = null,
        pitchSemitones: Float? = null,
        style: String? = null,
        instructions: String? = null,
        customConfig: OpenAiCompatibleTtsConfig? = null,
        azureConfig: AzureSpeechTtsConfig? = null,
        alignPlan: EditPlan? = null,
    ): VoiceoverResult {
        if (alignPlan != null) {
            return alignedDubbing(alignPlan, script, outputFile, speed) { line, rate, part ->
                synthesizeScriptAuto(context, line, part, voice, rate, 0L, language, provider,
                    pitchSemitones, style, instructions, customConfig, azureConfig)
            }
        }
        val resolvedCustom = customConfig ?: OpenAiCompatibleTtsClient.loadConfig(context)
        val resolvedAzure = azureConfig ?: AzureSpeechTtsClient.loadConfig(context)
        val effectiveProvider = provider ?: loadPreferredProvider(context)

        val chosen = when (effectiveProvider) {
            VoiceoverProvider.CUSTOM_OPENAI -> VoiceoverProvider.CUSTOM_OPENAI
            VoiceoverProvider.AZURE -> VoiceoverProvider.AZURE
            VoiceoverProvider.LOCAL_KOKORO -> VoiceoverProvider.LOCAL_KOKORO
            VoiceoverProvider.AUTO -> when {
                resolvedCustom.isConfigured -> VoiceoverProvider.CUSTOM_OPENAI
                resolvedAzure.isConfigured -> VoiceoverProvider.AZURE
                else -> VoiceoverProvider.LOCAL_KOKORO
            }
        }

        return when (chosen) {
            VoiceoverProvider.CUSTOM_OPENAI -> {
                require(resolvedCustom.isConfigured) { "请先配置通用配音接口地址（如自托管 Qwen3-TTS / VoxCPM2 或 OpenAI 兼容地址）" }
                synthesizeScriptCustomOpenAi(
                    script = script,
                    outputFile = outputFile,
                    config = resolvedCustom,
                    voiceOverride = voice,
                    speed = speed,
                    instructionsOverride = instructions,
                    pauseBetweenSentencesMs = pauseBetweenSentencesMs,
                    language = language,
                )
            }
            VoiceoverProvider.AZURE -> {
                require(resolvedAzure.isConfigured) { "请先配置微软 Azure 语音服务区域与密钥" }
                synthesizeScriptAzure(
                    script = script,
                    outputFile = outputFile,
                    azureConfig = resolvedAzure,
                    voiceOverride = voice,
                    speed = speed,
                    pitchSemitones = pitchSemitones ?: resolvedAzure.pitchSemitones,
                    styleOverride = style,
                    pauseBetweenSentencesMs = pauseBetweenSentencesMs,
                    language = language,
                )
            }
            VoiceoverProvider.LOCAL_KOKORO, VoiceoverProvider.AUTO -> {
                val localVoice = voice?.takeIf {
                    it.isNotBlank() && !AzureSpeechTtsClient.isAzureVoiceId(it)
                } ?: "zf_xiaobei"
                try {
                    synthesizeScript(
                        context = context,
                        script = script,
                        outputFile = outputFile,
                        voice = localVoice,
                        speed = speed,
                        pauseBetweenSentencesMs = pauseBetweenSentencesMs,
                        language = language,
                    )
                } catch (err: Exception) {
                    throw IllegalStateException(
                        "尚未配置在线/自托管配音接口，且本地离线配音不可用：${err.message ?: "未安装模型"}",
                        err,
                    )
                }
            }
        }
    }

    /**
     * Synthesizes [script] via any OpenAI-compatible `/v1/audio/speech` server (self-hosted
     * Qwen3-TTS / VoxCPM2 / CosyVoice 3 or cloud API) with exact sentence-level timing.
     */
    suspend fun synthesizeScriptCustomOpenAi(
        script: String,
        outputFile: File,
        config: OpenAiCompatibleTtsConfig,
        voiceOverride: String? = null,
        speed: Float = 1.05f,
        instructionsOverride: String? = null,
        pauseBetweenSentencesMs: Long = 160L,
        language: String = "zh",
    ): VoiceoverResult = withContext(Dispatchers.IO) {
        val sentences = splitScriptSentences(script)
        require(sentences.isNotEmpty()) { "配音文案不能为空" }

        val pcmBuffer = ByteArrayOutputStream()
        val tokens = mutableListOf<Token>()
        val pauseBytes = ByteArray(
            ((pauseBetweenSentencesMs.coerceIn(0L, 1_500L) * SAMPLE_RATE_HZ / 1000L) * BYTES_PER_SAMPLE).toInt(),
        )

        var cursorBytes = 0L
        sentences.forEachIndexed { idx, sentence ->
            val startMs = pcmBytesToDurationMs(cursorBytes)
            val sentencePcm = OpenAiCompatibleTtsClient.synthesizeSentencePcm(
                config = config,
                text = sentence,
                voiceOverride = voiceOverride,
                speed = speed.coerceIn(0.6f, 1.8f),
                instructionsOverride = instructionsOverride,
            )
            val alignedLen = sentencePcm.size and 1.inv()
            if (alignedLen > 0) {
                pcmBuffer.write(sentencePcm, 0, alignedLen)
                cursorBytes += alignedLen.toLong()
            }
            val endMs = pcmBytesToDurationMs(cursorBytes).coerceAtLeast(startMs + 100L)
            tokens += Token(
                id = idx,
                text = sentence,
                startMs = startMs,
                endMs = endMs,
                kind = TokenKind.WORD,
                deleted = false,
                confidence = 1.0f,
                timingAccuracy = "custom_tts_exact",
            )
            if (idx < sentences.lastIndex && pauseBytes.isNotEmpty()) {
                pcmBuffer.write(pauseBytes)
                cursorBytes += pauseBytes.size.toLong()
            }
        }

        val pcmBytes = pcmBuffer.toByteArray()
        check(pcmBytes.isNotEmpty()) { "通用配音接口未生成有效音频数据" }

        outputFile.parentFile?.mkdirs()
        FileOutputStream(outputFile).use { fos ->
            fos.write(buildWavHeader(pcmBytes.size))
            fos.write(pcmBytes)
        }

        val durationMs = pcmBytesToDurationMs(pcmBytes.size.toLong()).coerceAtLeast(1L)
        val uriString = Uri.fromFile(outputFile).toString()
        val probe = MediaProbe(
            durationMs = durationMs,
            width = 0,
            height = 0,
            fps = 0f,
            hasAudio = true,
            isHdr = false,
            rotationDegrees = 0,
            fileName = outputFile.name,
            contentUri = uriString,
        )
        val voiceTag = voiceOverride?.trim()?.ifEmpty { null } ?: config.voice.trim().ifEmpty { "自定义" }
        VoiceoverResult(
            wavFile = outputFile,
            contentUri = uriString,
            probe = probe,
            transcript = Transcript(language = language, tokens = tokens),
            providerLabel = "通用配音 · $voiceTag",
        )
    }

    /**
     * Synthesizes [script] online via official Microsoft Azure AI Speech REST API into [outputFile],
     * deriving exact sentence-level [Transcript] timings directly from returned 24 kHz PCM bytes.
     */
    suspend fun synthesizeScriptAzure(
        script: String,
        outputFile: File,
        azureConfig: AzureSpeechTtsConfig,
        voiceOverride: String? = null,
        speed: Float = 1.05f,
        pitchSemitones: Float = azureConfig.pitchSemitones,
        styleOverride: String? = null,
        pauseBetweenSentencesMs: Long = 160L,
        language: String = "zh",
    ): VoiceoverResult = withContext(Dispatchers.IO) {
        val sentences = splitScriptSentences(script)
        require(sentences.isNotEmpty()) { "配音文案不能为空" }

        val pcmBuffer = ByteArrayOutputStream()
        val tokens = mutableListOf<Token>()
        val pauseBytes = ByteArray(
            ((pauseBetweenSentencesMs.coerceIn(0L, 1_500L) * SAMPLE_RATE_HZ / 1000L) * BYTES_PER_SAMPLE).toInt(),
        )

        val batches = AzureSpeechTtsClient.batchSentences(sentences)
        var cursorBytes = 0L
        var tokenId = 0
        batches.forEachIndexed { batchIdx, batch ->
            val batchStartMs = pcmBytesToDurationMs(cursorBytes)
            val batchPcm = AzureSpeechTtsClient.synthesizeBatchPcm(
                config = azureConfig,
                sentences = batch,
                voiceOverride = voiceOverride,
                speed = speed.coerceIn(0.6f, 1.8f),
                pauseBetweenSentencesMs = pauseBetweenSentencesMs,
                pitchSemitones = pitchSemitones,
                styleOverride = styleOverride,
            )
            // Ensure 16-bit PCM sample alignment (even byte count).
            val alignedLen = batchPcm.size and 1.inv()
            val alignedBatchPcm = if (alignedLen == batchPcm.size) batchPcm else batchPcm.copyOf(alignedLen)
            if (alignedLen > 0) {
                pcmBuffer.write(alignedBatchPcm, 0, alignedLen)
                cursorBytes += alignedLen.toLong()
            }
            val alignment = AzureSpeechTtsClient.alignBatchSentenceTimingsFromPcm(
                sentences = batch,
                pcmBytes = alignedBatchPcm,
                batchStartMs = batchStartMs,
                sampleRateHz = SAMPLE_RATE_HZ,
                pauseBetweenSentencesMs = pauseBetweenSentencesMs,
            )
            val timingAccuracy = when {
                batch.size == 1 -> "azure_tts_exact"
                alignment.pcmAligned -> "azure_tts_pcm_aligned"
                else -> "azure_tts_batched"
            }
            batch.forEachIndexed { i, sentence ->
                val (sMs, eMs) = alignment.timings[i]
                tokens += Token(
                    id = tokenId++,
                    text = sentence,
                    startMs = sMs,
                    endMs = eMs,
                    kind = TokenKind.WORD,
                    deleted = false,
                    confidence = 1.0f,
                    timingAccuracy = timingAccuracy,
                )
            }
            if (batchIdx < batches.lastIndex && pauseBytes.isNotEmpty()) {
                pcmBuffer.write(pauseBytes)
                cursorBytes += pauseBytes.size.toLong()
            }
        }

        val pcmBytes = pcmBuffer.toByteArray()
        check(pcmBytes.isNotEmpty()) { "微软在线配音未生成有效音频数据" }

        outputFile.parentFile?.mkdirs()
        FileOutputStream(outputFile).use { fos ->
            fos.write(buildWavHeader(pcmBytes.size))
            fos.write(pcmBytes)
        }

        val durationMs = pcmBytesToDurationMs(pcmBytes.size.toLong()).coerceAtLeast(1L)
        val uriString = Uri.fromFile(outputFile).toString()
        val probe = MediaProbe(
            durationMs = durationMs,
            width = 0,
            height = 0,
            fps = 0f,
            hasAudio = true,
            isHdr = false,
            rotationDegrees = 0,
            fileName = outputFile.name,
            contentUri = uriString,
        )
        val resolvedVoice = voiceOverride?.takeIf { AzureSpeechTtsClient.isAzureVoiceId(it) } ?: azureConfig.voice
        val voiceName = AzureSpeechTtsClient.CURATED_VOICES.firstOrNull { it.id == resolvedVoice }?.displayName ?: resolvedVoice
        VoiceoverResult(
            wavFile = outputFile,
            contentUri = uriString,
            probe = probe,
            transcript = Transcript(language = language, tokens = tokens),
            providerLabel = "微软配音 · $voiceName",
        )
    }

    /**
     * Synthesizes [script] offline using local Kokoro TTS into [outputFile] and returns
     * its [MediaProbe] and exact sentence-timed [Transcript].
     */
    suspend fun synthesizeScript(
        context: Context,
        script: String,
        outputFile: File,
        voice: String = "zf_xiaobei",
        speed: Float = 1.05f,
        pauseBetweenSentencesMs: Long = 160L,
        language: String = "zh",
    ): VoiceoverResult = withContext(Dispatchers.IO) {
        val sentences = splitScriptSentences(script)
        require(sentences.isNotEmpty()) { "配音文案不能为空" }

        val pcmBuffer = ByteArrayOutputStream()
        val tokens = mutableListOf<Token>()
        val pauseBytes = ByteArray(
            ((pauseBetweenSentencesMs.coerceIn(0L, 1_500L) * SAMPLE_RATE_HZ / 1000L) * BYTES_PER_SAMPLE).toInt(),
        )

        var cursorBytes = 0L
        sentences.forEachIndexed { idx, sentence ->
            val startMs = pcmBytesToDurationMs(cursorBytes)
            var sentenceBytes = 0L
            AndroidVoiceInference.synthesize(
                context = context.applicationContext,
                text = sentence,
                voice = voice,
                speed = speed.coerceIn(0.6f, 1.8f),
            ).collect { chunk ->
                if (chunk.isNotEmpty()) {
                    pcmBuffer.write(chunk)
                    sentenceBytes += chunk.size.toLong()
                }
            }
            cursorBytes += sentenceBytes
            val endMs = pcmBytesToDurationMs(cursorBytes).coerceAtLeast(startMs + 100L)
            tokens += Token(
                id = idx,
                text = sentence,
                startMs = startMs,
                endMs = endMs,
                kind = TokenKind.WORD,
                deleted = false,
                confidence = 1.0f,
                timingAccuracy = "tts_exact",
            )
            if (idx < sentences.lastIndex && pauseBytes.isNotEmpty()) {
                pcmBuffer.write(pauseBytes)
                cursorBytes += pauseBytes.size.toLong()
            }
        }

        val pcmBytes = pcmBuffer.toByteArray()
        check(pcmBytes.isNotEmpty()) { "本地离线配音未生成有效音频数据" }

        outputFile.parentFile?.mkdirs()
        FileOutputStream(outputFile).use { fos ->
            fos.write(buildWavHeader(pcmBytes.size))
            fos.write(pcmBytes)
        }

        val durationMs = pcmBytesToDurationMs(pcmBytes.size.toLong()).coerceAtLeast(1L)
        val uriString = Uri.fromFile(outputFile).toString()
        val probe = MediaProbe(
            durationMs = durationMs,
            width = 0,
            height = 0,
            fps = 0f,
            hasAudio = true,
            isHdr = false,
            rotationDegrees = 0,
            fileName = outputFile.name,
            contentUri = uriString,
        )
        val voiceName = LOCAL_KOKORO_VOICES.firstOrNull { it.id == voice }?.displayName ?: voice
        VoiceoverResult(
            wavFile = outputFile,
            contentUri = uriString,
            probe = probe,
            transcript = Transcript(language = language, tokens = tokens),
            providerLabel = "本地配音 · $voiceName",
        )
    }
}
