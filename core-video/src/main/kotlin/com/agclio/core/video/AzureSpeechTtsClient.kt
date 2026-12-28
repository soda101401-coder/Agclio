package com.agclio.core.video

import android.content.Context
import com.agclio.data.local.KeystoreSecretPrefs
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

data class AzureSpeechVoice(
    val id: String,
    val displayName: String,
    val styleHint: String,
)

data class AzureSpeechTtsConfig(
    val region: String = DEFAULT_REGION,
    val apiKey: String = "",
    val voice: String = DEFAULT_VOICE,
) {
    val isConfigured: Boolean
        get() = apiKey.trim().isNotEmpty() && region.trim().isNotEmpty()

    companion object {
        const val DEFAULT_REGION: String = "eastasia"
        const val DEFAULT_VOICE: String = "zh-CN-XiaoxiaoNeural"
    }
}

/**
 * Official Microsoft Azure AI Speech REST TTS client outputting `raw-24khz-16bit-mono-pcm`
 * directly matching [VideoVoiceoverSynthesizer] WAV/timeline specs (zero transcoding, zero ASR).
 *
 * Azure Speech Free (F0) tier provides 500,000 neural TTS characters/month at zero cost.
 */
object AzureSpeechTtsClient {
    private const val PREFS_NAME = "agclio_video_azure_tts"
    private const val SECRET_NAMESPACE = "video_azure_tts"
    private const val KEY_REGION = "region"
    private const val KEY_VOICE = "voice"
    private const val KEY_API_KEY = "api_key"

    private const val OUTPUT_FORMAT_24K_PCM = "raw-24khz-16bit-mono-pcm"
    private val SSML_MEDIA_TYPE = "application/ssml+xml; charset=utf-8".toMediaType()

    val CURATED_VOICES: List<AzureSpeechVoice> = listOf(
        AzureSpeechVoice("zh-CN-XiaoxiaoNeural", "晓晓", "温暖自然女声 · 口播种草"),
        AzureSpeechVoice("zh-CN-YunxiNeural", "云希", "阳光叙事男声 · 影视解说"),
        AzureSpeechVoice("zh-CN-YunjianNeural", "云健", "浑厚热血男声 · 带货解说"),
        AzureSpeechVoice("zh-CN-YunyangNeural", "云扬", "专业沉稳男声 · 资讯科普"),
        AzureSpeechVoice("zh-CN-XiaoyiNeural", "晓伊", "活泼甜美女声 · Vlog 日常"),
        AzureSpeechVoice("zh-CN-YunxiaNeural", "云夏", "清亮少年男声 · 故事动漫"),
        AzureSpeechVoice("zh-CN-liaoning-XiaobeiNeural", "晓北", "东北方言女声 · 幽默口播"),
        AzureSpeechVoice("zh-CN-shaanxi-XiaoniNeural", "晓妮", "陕西方言女声 · 趣味解说"),
    )

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    fun loadConfig(context: Context): AzureSpeechTtsConfig {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val region = prefs.getString(KEY_REGION, AzureSpeechTtsConfig.DEFAULT_REGION)
            ?.trim()
            ?.ifEmpty { AzureSpeechTtsConfig.DEFAULT_REGION }
            ?: AzureSpeechTtsConfig.DEFAULT_REGION
        val voice = prefs.getString(KEY_VOICE, AzureSpeechTtsConfig.DEFAULT_VOICE)
            ?.trim()
            ?.ifEmpty { AzureSpeechTtsConfig.DEFAULT_VOICE }
            ?: AzureSpeechTtsConfig.DEFAULT_VOICE
        val apiKey = KeystoreSecretPrefs.getOrMigratePlaintext(
            app,
            prefs,
            KEY_API_KEY,
            SECRET_NAMESPACE,
            KEY_API_KEY,
        ).trim()
        return AzureSpeechTtsConfig(region = region, apiKey = apiKey, voice = voice)
    }

    fun saveConfig(context: Context, region: String, apiKey: String, voice: String): AzureSpeechTtsConfig {
        val app = context.applicationContext
        val cleanRegion = normalizeRegion(region).ifEmpty { AzureSpeechTtsConfig.DEFAULT_REGION }
        val cleanVoice = voice.trim().ifEmpty { AzureSpeechTtsConfig.DEFAULT_VOICE }
        val cleanKey = apiKey.trim()
        KeystoreSecretPrefs.set(app, SECRET_NAMESPACE, KEY_API_KEY, cleanKey)
        app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_REGION, cleanRegion)
            .putString(KEY_VOICE, cleanVoice)
            .remove(KEY_API_KEY)
            .apply()
        return AzureSpeechTtsConfig(region = cleanRegion, apiKey = cleanKey, voice = cleanVoice)
    }

    /** Normalizes an Azure region slug (e.g. `East Asia` -> `eastasia`) or preserves a full HTTPS URL. */
    internal fun normalizeRegion(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.startsWith("https://", ignoreCase = true) || trimmed.startsWith("http://", ignoreCase = true)) {
            return trimmed
        }
        return trimmed.lowercase().replace(Regex("[^a-z0-9-]"), "")
    }

    /** Builds the official Azure Speech REST synthesis URL from a region slug or custom endpoint URL. */
    internal fun buildEndpointUrl(regionOrUrl: String): String {
        val normalized = normalizeRegion(regionOrUrl)
        require(normalized.isNotEmpty()) { "请填写 Azure 语音服务区域（如 eastasia）" }
        if (normalized.startsWith("https://", ignoreCase = true) || normalized.startsWith("http://", ignoreCase = true)) {
            val base = normalized.trimEnd('/')
            return if (base.endsWith("/cognitiveservices/v1", ignoreCase = true)) {
                base
            } else {
                "$base/cognitiveservices/v1"
            }
        }
        return "https://$normalized.tts.speech.microsoft.com/cognitiveservices/v1"
    }

    /** Formats a speed multiplier (`0.5..2.0`) as an SSML `<prosody rate="...">` percentage string. */
    internal fun formatProsodyRate(speed: Float): String {
        val clamped = speed.coerceIn(0.5f, 2.0f)
        val deltaPct = ((clamped - 1.0f) * 100f).roundToInt()
        return when {
            deltaPct > 0 -> "+$deltaPct%"
            deltaPct < 0 -> "$deltaPct%"
            else -> "0%"
        }
    }

    internal fun escapeXml(text: String): String = buildString(text.length + 16) {
        for (ch in text) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> append(ch)
            }
        }
    }

    /** Extracts `xml:lang` prefix from an Azure neural voice ID (e.g. `zh-CN-XiaoxiaoNeural` -> `zh-CN`). */
    internal fun inferVoiceLocale(voiceName: String): String {
        val parts = voiceName.trim().split('-')
        return if (parts.size >= 2 && parts[0].length == 2 && parts[1].length in 2..4) {
            "${parts[0]}-${parts[1]}"
        } else {
            "zh-CN"
        }
    }

    /** Returns true if [voice] looks like a BCP-47 Azure neural voice ID (e.g. `zh-CN-XiaoxiaoNeural`). */
    internal fun isAzureVoiceId(voice: String?): Boolean {
        val v = voice?.trim().orEmpty()
        return v.contains('-') && v.length >= 8
    }

    private const val MAX_SENTENCES_PER_BATCH = 4
    private const val MAX_CHARS_PER_BATCH = 260

    internal fun buildSsml(text: String, voiceName: String, speed: Float = 1.0f): String =
        buildBatchSsml(listOf(text), voiceName = voiceName, speed = speed, pauseBetweenSentencesMs = 0L)

    /**
     * Groups sentences into small batches (up to [maxSentencesPerBatch] sentences and
     * [maxCharsPerBatch] chars) so long scripts stay well under Azure F0's 20 req/min throttle
     * while keeping batch boundaries anchored to exact PCM sample counts.
     */
    internal fun batchSentences(
        sentences: List<String>,
        maxSentencesPerBatch: Int = MAX_SENTENCES_PER_BATCH,
        maxCharsPerBatch: Int = MAX_CHARS_PER_BATCH,
    ): List<List<String>> {
        if (sentences.isEmpty()) return emptyList()
        val batches = mutableListOf<List<String>>()
        val current = mutableListOf<String>()
        var currentChars = 0
        for (raw in sentences) {
            val s = raw.trim()
            if (s.isEmpty()) continue
            val wouldOverflow = current.isNotEmpty() &&
                (current.size >= maxSentencesPerBatch || currentChars + s.length > maxCharsPerBatch)
            if (wouldOverflow) {
                batches += current.toList()
                current.clear()
                currentChars = 0
            }
            current += s
            currentChars += s.length
        }
        if (current.isNotEmpty()) {
            batches += current.toList()
        }
        return batches
    }

    internal fun buildBatchSsml(
        sentences: List<String>,
        voiceName: String,
        speed: Float = 1.0f,
        pauseBetweenSentencesMs: Long = 160L,
    ): String {
        val cleanVoice = voiceName.trim().ifEmpty { AzureSpeechTtsConfig.DEFAULT_VOICE }
        val locale = inferVoiceLocale(cleanVoice)
        val rate = formatProsodyRate(speed)
        val breakMs = pauseBetweenSentencesMs.coerceIn(0L, 1_500L)
        val body = buildString {
            sentences.forEachIndexed { idx, s ->
                append(escapeXml(s.trim()))
                if (idx < sentences.lastIndex && breakMs > 0L) {
                    append("<break time='${breakMs}ms'/>")
                }
            }
        }
        return "<speak version='1.0' xml:lang='$locale'>" +
            "<voice name='${escapeXml(cleanVoice)}'>" +
            "<prosody rate='$rate'>$body</prosody>" +
            "</voice></speak>"
    }

    /**
     * Distributes a batch's exact PCM duration across its constituent sentences proportionally
     * to spoken weight while locking batch start/end to exact sample boundaries (zero drift).
     */
    internal fun distributeBatchSentenceTimings(
        sentences: List<String>,
        batchStartMs: Long,
        batchDurationMs: Long,
        pauseBetweenSentencesMs: Long = 160L,
    ): List<Pair<Long, Long>> {
        if (sentences.isEmpty()) return emptyList()
        val safeDur = batchDurationMs.coerceAtLeast(100L)
        if (sentences.size == 1) {
            return listOf(batchStartMs to (batchStartMs + safeDur))
        }
        val gapCount = sentences.size - 1
        val totalBreakMs = (gapCount * pauseBetweenSentencesMs.coerceIn(0L, 1_500L))
            .coerceAtMost(safeDur / 3L)
        val perBreakMs = if (gapCount > 0) totalBreakMs / gapCount else 0L
        val speechBudgetMs = (safeDur - totalBreakMs).coerceAtLeast(sentences.size * 80L)
        val weights = sentences.map { sentenceSpokenWeight(it) }
        val totalWeight = weights.sum().coerceAtLeast(1.0)

        val out = mutableListOf<Pair<Long, Long>>()
        var cursor = batchStartMs
        val batchEnd = batchStartMs + safeDur
        sentences.forEachIndexed { idx, _ ->
            if (idx == sentences.lastIndex) {
                val end = batchEnd.coerceAtLeast(cursor + 80L)
                out += cursor to end
            } else {
                val dur = ((speechBudgetMs.toDouble() * weights[idx]) / totalWeight)
                    .roundToInt()
                    .toLong()
                    .coerceAtLeast(80L)
                val end = (cursor + dur).coerceAtMost(batchEnd)
                out += cursor to end
                cursor = (end + perBreakMs).coerceAtMost(batchEnd)
            }
        }
        return out
    }

    private fun sentenceSpokenWeight(sentence: String): Double {
        var w = 0.0
        for (ch in sentence) {
            when {
                ch.isWhitespace() -> Unit
                ch == '，' || ch == ',' || ch == '、' || ch == '；' || ch == ';' -> w += 1.4
                else -> w += 1.0
            }
        }
        return w.coerceAtLeast(1.0)
    }

    /**
     * Synthesizes a single sentence/chunk via Azure AI Speech REST API and returns raw
     * 24 kHz mono 16-bit little-endian PCM bytes.
     */
    suspend fun synthesizeSentencePcm(
        config: AzureSpeechTtsConfig,
        text: String,
        voiceOverride: String? = null,
        speed: Float = 1.0f,
    ): ByteArray = synthesizeBatchPcm(
        config = config,
        sentences = listOf(text),
        voiceOverride = voiceOverride,
        speed = speed,
        pauseBetweenSentencesMs = 0L,
    )

    /**
     * Synthesizes a small batch of sentences in one Azure Speech REST call (with single
     * backoff retry on transient HTTP 429) and returns raw 24 kHz mono 16-bit PCM bytes.
     */
    suspend fun synthesizeBatchPcm(
        config: AzureSpeechTtsConfig,
        sentences: List<String>,
        voiceOverride: String? = null,
        speed: Float = 1.0f,
        pauseBetweenSentencesMs: Long = 160L,
    ): ByteArray = withContext(Dispatchers.IO) {
        val apiKey = config.apiKey.trim()
        require(apiKey.isNotEmpty()) { "请先配置 Azure 语音服务 API Key" }
        val url = buildEndpointUrl(config.region)
        val voice = voiceOverride?.takeIf { isAzureVoiceId(it) } ?: config.voice
        val ssml = buildBatchSsml(
            sentences = sentences,
            voiceName = voice,
            speed = speed,
            pauseBetweenSentencesMs = pauseBetweenSentencesMs,
        )

        var attempt = 0
        while (true) {
            attempt += 1
            val request = Request.Builder()
                .url(url)
                .header("Ocp-Apim-Subscription-Key", apiKey)
                .header("X-Microsoft-OutputFormat", OUTPUT_FORMAT_24K_PCM)
                .header("User-Agent", "Agclio")
                .post(ssml.toRequestBody(SSML_MEDIA_TYPE))
                .build()

            var retryAfter429 = false
            val resultBytes = httpClient.newCall(request).execute().use { resp ->
                val bytes = resp.body?.bytes() ?: ByteArray(0)
                if (resp.isSuccessful) {
                    if (bytes.isEmpty()) throw IOException("Azure 语音返回空音频数据")
                    return@use bytes
                }
                if (resp.code == 429 && attempt == 1) {
                    retryAfter429 = true
                    return@use null
                }
                val hint = when (resp.code) {
                    401, 403 -> "Azure 语音密钥无效或区域（${config.region}）不匹配，请检查配置"
                    429 -> "Azure 语音请求过于频繁或已达本月免费额度上限（F0 50万字/月）"
                    400 -> "Azure 语音参数或音色名（$voice）不被支持"
                    else -> "Azure 语音合成失败（HTTP ${resp.code}）"
                }
                throw IOException(hint)
            }
            if (resultBytes != null) return@withContext resultBytes
            if (retryAfter429) {
                delay(2_000L)
            }
        }
        error("Unreachable")
    }
}
