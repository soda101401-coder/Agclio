package com.agclio.core.video

import android.content.Context
import com.agclio.data.local.KeystoreSecretPrefs
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import com.agclio.data.local.SharedHttpClient
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

data class OpenAiTtsPreset(
    val id: String,
    val displayName: String,
    val subtitle: String,
    val baseUrl: String,
    val model: String,
    val voice: String,
)

data class OpenAiCompatibleTtsConfig(
    val baseUrl: String = "",
    val apiKey: String = "",
    val model: String = DEFAULT_MODEL,
    val voice: String = DEFAULT_VOICE,
    val instructions: String = "",
) {
    val isConfigured: Boolean
        get() = baseUrl.trim().isNotEmpty()

    companion object {
        const val DEFAULT_MODEL: String = "Qwen/Qwen3-TTS-12Hz-1.7B-VoiceDesign"
        const val DEFAULT_VOICE: String = "alloy"
    }
}

/**
 * OpenAI-compatible `/v1/audio/speech` TTS client supporting:
 * - Self-hosted open-source controllable models via vLLM-Omni / SGLang-Omni
 *   (e.g. Qwen3-TTS VoiceDesign/CustomVoice, VoxCPM2, Ming-3.0-tts, CosyVoice 3)
 * - Cloud OpenAI-compatible gateways (OpenAI `gpt-4o-mini-tts`, DashScope, Fish Audio, etc.)
 *
 * Requests 24 kHz mono 16-bit PCM (`response_format = "pcm"`), automatically unwrapping
 * RIFF/WAVE containers and resampling to 24 kHz mono 16-bit PCM if a server returns WAV
 * at another sample rate (e.g. 48 kHz from VoxCPM2).
 */
object OpenAiCompatibleTtsClient {
    private const val PREFS_NAME = "agclio_video_custom_tts"
    private const val SECRET_NAMESPACE = "video_custom_tts"
    private const val KEY_BASE_URL = "base_url"
    private const val KEY_API_KEY = "api_key"
    private const val KEY_MODEL = "model"
    private const val KEY_VOICE = "voice"
    private const val KEY_INSTRUCTIONS = "instructions"

    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
        explicitNulls = false
    }

    val CURATED_PRESETS: List<OpenAiTtsPreset> = listOf(
        OpenAiTtsPreset(
            id = "qwen3_tts",
            displayName = "Qwen3-TTS 自托管",
            subtitle = "自然语言捏音色与情绪",
            baseUrl = "http://127.0.0.1:8000",
            model = "Qwen/Qwen3-TTS-12Hz-1.7B-VoiceDesign",
            voice = "Vivian",
        ),
        OpenAiTtsPreset(
            id = "voxcpm2",
            displayName = "VoxCPM2 自托管",
            subtitle = "48kHz 高清 · 文本控音色",
            baseUrl = "http://127.0.0.1:8000",
            model = "openbmb/VoxCPM2",
            voice = "default",
        ),
        OpenAiTtsPreset(
            id = "openai_tts",
            displayName = "OpenAI 兼容接口",
            subtitle = "gpt-4o-mini-tts · 支持指令",
            baseUrl = "https://api.openai.com",
            model = "gpt-4o-mini-tts",
            voice = "alloy",
        ),
    )

    @Serializable
    private data class SpeechRequest(
        val model: String,
        val input: String,
        val voice: String,
        val response_format: String,
        val speed: Float,
        val instructions: String? = null,
    )

    private val httpClient: OkHttpClient by lazy {
        SharedHttpClient.root.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    fun loadConfig(context: Context): OpenAiCompatibleTtsConfig {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val baseUrl = prefs.getString(KEY_BASE_URL, "")?.trim().orEmpty()
        val model = prefs.getString(KEY_MODEL, OpenAiCompatibleTtsConfig.DEFAULT_MODEL)
            ?.trim()
            ?.ifEmpty { OpenAiCompatibleTtsConfig.DEFAULT_MODEL }
            ?: OpenAiCompatibleTtsConfig.DEFAULT_MODEL
        val voice = prefs.getString(KEY_VOICE, OpenAiCompatibleTtsConfig.DEFAULT_VOICE)
            ?.trim()
            ?.ifEmpty { OpenAiCompatibleTtsConfig.DEFAULT_VOICE }
            ?: OpenAiCompatibleTtsConfig.DEFAULT_VOICE
        val instructions = prefs.getString(KEY_INSTRUCTIONS, "")?.trim().orEmpty()
        val apiKey = KeystoreSecretPrefs.getOrMigratePlaintext(
            app,
            prefs,
            KEY_API_KEY,
            SECRET_NAMESPACE,
            KEY_API_KEY,
        ).trim()
        return OpenAiCompatibleTtsConfig(
            baseUrl = baseUrl,
            apiKey = apiKey,
            model = model,
            voice = voice,
            instructions = instructions,
        )
    }

    fun saveConfig(
        context: Context,
        baseUrl: String,
        apiKey: String,
        model: String,
        voice: String,
        instructions: String = "",
    ): OpenAiCompatibleTtsConfig {
        val app = context.applicationContext
        val cleanBase = baseUrl.trim()
        val cleanKey = apiKey.trim()
        val cleanModel = model.trim().ifEmpty { OpenAiCompatibleTtsConfig.DEFAULT_MODEL }
        val cleanVoice = voice.trim().ifEmpty { OpenAiCompatibleTtsConfig.DEFAULT_VOICE }
        val cleanInstructions = instructions.trim().take(400)
        KeystoreSecretPrefs.set(app, SECRET_NAMESPACE, KEY_API_KEY, cleanKey)
        app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_BASE_URL, cleanBase)
            .putString(KEY_MODEL, cleanModel)
            .putString(KEY_VOICE, cleanVoice)
            .putString(KEY_INSTRUCTIONS, cleanInstructions)
            .remove(KEY_API_KEY)
            .apply()
        return OpenAiCompatibleTtsConfig(
            baseUrl = cleanBase,
            apiKey = cleanKey,
            model = cleanModel,
            voice = cleanVoice,
            instructions = cleanInstructions,
        )
    }

    /** Normalizes a base URL or full endpoint URL into an OpenAI-compatible `/audio/speech` URL. */
    internal fun buildEndpointUrl(rawBaseUrl: String): String {
        val trimmed = rawBaseUrl.trim().trimEnd('/')
        require(trimmed.isNotEmpty()) { "请填写通用配音接口地址（如 http://127.0.0.1:8000）" }
        require(
            trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true),
        ) { "接口地址需以 http:// 或 https:// 开头" }
        return when {
            trimmed.endsWith("/audio/speech", ignoreCase = true) -> trimmed
            trimmed.endsWith("/v1", ignoreCase = true) -> "$trimmed/audio/speech"
            else -> "$trimmed/v1/audio/speech"
        }
    }

    /** Builds the JSON request body for `/v1/audio/speech`. */
    internal fun buildRequestJson(
        text: String,
        model: String,
        voice: String,
        speed: Float = 1.05f,
        instructions: String? = null,
    ): String {
        val cleanModel = model.trim().ifEmpty { OpenAiCompatibleTtsConfig.DEFAULT_MODEL }
        val cleanVoice = voice.trim().ifEmpty { OpenAiCompatibleTtsConfig.DEFAULT_VOICE }
        val cleanInst = instructions?.trim()?.take(400)?.ifEmpty { null }
        val payload = SpeechRequest(
            model = cleanModel,
            input = text.trim(),
            voice = cleanVoice,
            response_format = "pcm",
            speed = speed.coerceIn(0.5f, 2.0f),
            instructions = cleanInst,
        )
        return json.encodeToString(payload)
    }

    /**
     * Normalizes raw response bytes (raw 24 kHz mono 16-bit PCM or a RIFF/WAVE file of any
     * PCM sample rate / channel count) into 24 kHz mono 16-bit little-endian PCM bytes.
     */
    internal fun normalizeTo24kMonoPcm(rawBytes: ByteArray): ByteArray {
        if (rawBytes.size < 44 ||
            rawBytes[0] != 'R'.code.toByte() ||
            rawBytes[1] != 'I'.code.toByte() ||
            rawBytes[2] != 'F'.code.toByte() ||
            rawBytes[3] != 'F'.code.toByte()
        ) {
            val aligned = rawBytes.size and 1.inv()
            return if (aligned == rawBytes.size) rawBytes else rawBytes.copyOf(aligned)
        }

        val buf = ByteBuffer.wrap(rawBytes).order(ByteOrder.LITTLE_ENDIAN)
        var offset = 12
        var channels = 1
        var sampleRate = VideoVoiceoverSynthesizer.SAMPLE_RATE_HZ
        var bitsPerSample = 16
        var dataOffset = -1
        var dataSize = 0

        while (offset + 8 <= rawBytes.size) {
            val chunkId = String(rawBytes, offset, 4, Charsets.US_ASCII)
            val chunkSize = buf.getInt(offset + 4).coerceAtLeast(0)
            val bodyStart = offset + 8
            if (chunkId == "fmt " && bodyStart + 16 <= rawBytes.size) {
                channels = buf.getShort(bodyStart + 2).toInt().coerceAtLeast(1)
                sampleRate = buf.getInt(bodyStart + 4).coerceAtLeast(8_000)
                bitsPerSample = buf.getShort(bodyStart + 14).toInt().coerceAtLeast(8)
            } else if (chunkId == "data") {
                dataOffset = bodyStart
                dataSize = chunkSize.coerceAtMost((rawBytes.size - bodyStart).coerceAtLeast(0))
                break
            }
            val next = bodyStart + chunkSize + (chunkSize and 1)
            if (next <= offset) break
            offset = next
        }

        if (dataOffset < 0 || dataSize <= 0) {
            return ByteArray(0)
        }
        if (bitsPerSample != 16) {
            throw IOException("通用配音接口返回了不支持的 WAV 位深：${bitsPerSample}bit（需要 16bit PCM）")
        }

        val pcmData = rawBytes.copyOfRange(dataOffset, dataOffset + (dataSize and 1.inv()))
        val monoSamples = downmixToMono(pcmData, channels)
        val resampled = resampleLinear(monoSamples, sampleRate, VideoVoiceoverSynthesizer.SAMPLE_RATE_HZ)
        val out = ByteArray(resampled.size * 2)
        val outBuf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        for (s in resampled) {
            outBuf.putShort(s)
        }
        return out
    }

    private fun downmixToMono(pcmBytes: ByteArray, channels: Int): ShortArray {
        val totalShorts = pcmBytes.size / 2
        val buf = ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
        if (channels <= 1) {
            return ShortArray(totalShorts) { buf.short }
        }
        val frameCount = totalShorts / channels
        return ShortArray(frameCount) {
            var acc = 0
            for (c in 0 until channels) {
                acc += buf.short.toInt()
            }
            (acc / channels).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
    }

    private fun resampleLinear(input: ShortArray, srcRate: Int, dstRate: Int): ShortArray {
        if (input.isEmpty() || srcRate == dstRate) return input
        val outLen = ((input.size.toLong() * dstRate) / srcRate).toInt().coerceAtLeast(1)
        val ratio = srcRate.toDouble() / dstRate.toDouble()
        return ShortArray(outLen) { i ->
            val srcPos = i * ratio
            val idx0 = srcPos.toInt().coerceIn(0, input.lastIndex)
            val idx1 = (idx0 + 1).coerceAtMost(input.lastIndex)
            val frac = srcPos - idx0
            val sample = input[idx0] * (1.0 - frac) + input[idx1] * frac
            sample.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
    }

    suspend fun synthesizeSentencePcm(
        config: OpenAiCompatibleTtsConfig,
        text: String,
        voiceOverride: String? = null,
        speed: Float = 1.05f,
        instructionsOverride: String? = null,
    ): ByteArray = withContext(Dispatchers.IO) {
        val url = buildEndpointUrl(config.baseUrl)
        val effectiveVoice = voiceOverride?.trim()?.ifEmpty { null }
            ?: config.voice.trim().ifEmpty { OpenAiCompatibleTtsConfig.DEFAULT_VOICE }
        val effectiveInstructions = instructionsOverride?.trim()?.ifEmpty { null }
            ?: config.instructions.trim().ifEmpty { null }
        val bodyJson = buildRequestJson(
            text = text,
            model = config.model,
            voice = effectiveVoice,
            speed = speed,
            instructions = effectiveInstructions,
        )
        val reqBuilder = Request.Builder()
            .url(url)
            .header("Content-Type", "application/json")
            .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
        val key = config.apiKey.trim()
        if (key.isNotEmpty()) {
            reqBuilder.header("Authorization", "Bearer $key")
        }
        httpClient.newCall(reqBuilder.build()).execute().use { resp ->
            val bytes = resp.body?.bytes() ?: ByteArray(0)
            if (!resp.isSuccessful) {
                val snippet = bytes.decodeToString().trim().take(200)
                throw IOException("通用配音接口返回 HTTP ${resp.code}${if (snippet.isNotEmpty()) "：$snippet" else ""}")
            }
            val pcm = normalizeTo24kMonoPcm(bytes)
            if (pcm.isEmpty()) {
                throw IOException("通用配音接口未返回有效音频数据")
            }
            pcm
        }
    }
}
