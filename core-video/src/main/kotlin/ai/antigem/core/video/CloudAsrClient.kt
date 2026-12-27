package ai.antigem.core.video

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Pluggable ASR contract producing word/character-level [Transcript] tokens.
 */
interface AsrTranscriber {
    suspend fun transcribe(wavFile: File, language: String = "zh"): Transcript
}

/**
 * Cloud ASR client supporting OpenAI-compatible `/v1/audio/transcriptions`
 * (including DashScope compatible-mode, Groq Whisper, and OpenAI Whisper)
 * with word-level timestamps (`verbose_json` + `timestamp_granularities[]=word`).
 */
class CloudAsrClient(
    private val endpointUrl: String,
    private val apiKey: String,
    private val model: String = "whisper-large-v3-turbo",
    private val httpClient: OkHttpClient = defaultClient(),
) : AsrTranscriber {

    override suspend fun transcribe(wavFile: File, language: String): Transcript =
        withContext(Dispatchers.IO) {
            require(wavFile.isFile) { "WAV file does not exist: ${wavFile.absolutePath}" }
            require(apiKey.isNotBlank()) { "ASR API Key 不能为空" }

            val multipart = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart(
                    "file",
                    wavFile.name,
                    wavFile.asRequestBody("audio/wav".toMediaType()),
                )
                .addFormDataPart("model", model)
                .addFormDataPart("response_format", "verbose_json")
                .addFormDataPart("timestamp_granularities[]", "word")
                .apply {
                    if (language.isNotBlank()) {
                        addFormDataPart("language", language)
                    }
                }
                .build()

            val request = Request.Builder()
                .url(endpointUrl)
                .header("Authorization", "Bearer $apiKey")
                .post(multipart)
                .build()

            httpClient.newCall(request).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw IOException("云端 ASR 请求失败 (${resp.code}): ${raw.take(300)}")
                }
                parseVerboseJson(raw, defaultLanguage = language.ifBlank { "zh" })
            }
        }

    companion object {
        private val parser = Json { ignoreUnknownKeys = true }

        /**
         * Parses Whisper / DashScope compatible `verbose_json` responses into Agclio [Transcript].
         * Falls back to segment-level interpolation when word-level timestamps are absent.
         */
        fun parseVerboseJson(rawJson: String, defaultLanguage: String = "zh"): Transcript {
            val root = parser.parseToJsonElement(rawJson).jsonObject
            val lang = root["language"]?.jsonPrimitive?.contentOrNull?.ifBlank { null }
                ?: defaultLanguage

            val tokens = mutableListOf<Token>()
            val words = root["words"] as? JsonArray
            if (words != null && words.isNotEmpty()) {
                for (item in words) {
                    val obj = item as? JsonObject ?: continue
                    val text = (obj["word"] ?: obj["text"])?.jsonPrimitive?.contentOrNull
                        ?.trim()
                        .orEmpty()
                    if (text.isEmpty()) continue
                    val startMs = ((obj["start"]?.jsonPrimitive?.doubleOrNull ?: 0.0) * 1000.0)
                        .toLong()
                        .coerceAtLeast(0L)
                    val endMs = ((obj["end"]?.jsonPrimitive?.doubleOrNull ?: (startMs / 1000.0)) * 1000.0)
                        .toLong()
                        .coerceAtLeast(startMs)
                    val conf = obj["confidence"]?.jsonPrimitive?.floatOrNull
                    tokens += Token(
                        id = tokens.size,
                        text = text,
                        startMs = startMs,
                        endMs = endMs,
                        kind = TokenKind.WORD,
                        deleted = false,
                        confidence = conf,
                    )
                }
            } else {
                // Segment-level fallback: distribute duration evenly across phrases/words.
                val segments = root["segments"]?.jsonArray.orEmpty()
                for (segEl in segments) {
                    val seg = segEl as? JsonObject ?: continue
                    val segText = seg["text"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    if (segText.isEmpty()) continue
                    val segStartMs = ((seg["start"]?.jsonPrimitive?.doubleOrNull ?: 0.0) * 1000.0)
                        .toLong()
                        .coerceAtLeast(0L)
                    val segEndMs = ((seg["end"]?.jsonPrimitive?.doubleOrNull ?: (segStartMs / 1000.0)) * 1000.0)
                        .toLong()
                        .coerceAtLeast(segStartMs + 100L)
                    val parts = splitRoughTokens(segText)
                    if (parts.isEmpty()) continue
                    val step = ((segEndMs - segStartMs).coerceAtLeast(1L)) / parts.size
                    parts.forEachIndexed { idx, part ->
                        val s = segStartMs + idx * step
                        val e = if (idx == parts.lastIndex) segEndMs else (s + step).coerceAtLeast(s)
                        tokens += Token(
                            id = tokens.size,
                            text = part,
                            startMs = s,
                            endMs = e,
                            kind = TokenKind.WORD,
                        )
                    }
                }
            }

            return Transcript(language = lang, tokens = tokens)
        }

        private fun splitRoughTokens(text: String): List<String> {
            val spaced = text.split(Regex("\\s+")).filter { it.isNotBlank() }
            return if (spaced.size > 1) spaced else listOf(text)
        }

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(180, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .build()
    }
}
