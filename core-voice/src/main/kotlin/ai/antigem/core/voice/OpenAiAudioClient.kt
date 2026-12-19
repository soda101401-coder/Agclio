package ai.antigem.core.voice

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.TimeUnit

/**
 * OpenAI-compatible HTTP audio client for /audio/transcriptions (STT) and /audio/speech (streaming PCM TTS).
 */
class OpenAiAudioClient(
    private val httpClient: OkHttpClient = defaultHttpClient()
) {
    private val loopbackHttpClient: OkHttpClient by lazy {
        httpClient.newBuilder()
            .proxy(Proxy.NO_PROXY)
            .build()
    }

    @Serializable
    private data class SpeechRequestPayload(
        val model: String,
        val input: String,
        val voice: String,
        val response_format: String = "pcm",
        val speed: Float = 1.0f
    )

    @Serializable
    private data class TranscriptionResponsePayload(
        val text: String = ""
    )

    private fun clientFor(endpointUrl: String): OkHttpClient =
        if (isLoopbackUrl(endpointUrl)) loopbackHttpClient else httpClient

    private class NonRetryableHttpException(val code: Int, message: String) : IOException(message)

    suspend fun transcribe(
        baseUrl: String,
        apiKey: String,
        model: String,
        wavBytes: ByteArray,
        language: String = "",
        prompt: String = ""
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val endpoint = "${normalizeBaseUrl(baseUrl)}/audio/transcriptions"
            val multipart = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("model", model.ifBlank { "gpt-4o-mini-transcribe" })
                .addFormDataPart("response_format", "json")
                .addFormDataPart(
                    "file",
                    "audio.wav",
                    wavBytes.toRequestBody("audio/wav".toMediaType())
                )
                .apply {
                    val trimmedLang = language.trim()
                    if (trimmedLang.isNotEmpty()) {
                        addFormDataPart("language", trimmedLang)
                    }
                    val trimmedPrompt = prompt.trim()
                    if (trimmedPrompt.isNotEmpty()) {
                        addFormDataPart("prompt", trimmedPrompt)
                    }
                }
                .build()

            val request = Request.Builder()
                .url(endpoint)
                .apply {
                    if (apiKey.isNotBlank()) {
                        header("Authorization", "Bearer ${apiKey.trim()}")
                    }
                }
                .post(multipart)
                .build()

            val retryDelaysMs = longArrayOf(500L, 1200L)
            var attempt = 0
            while (true) {
                try {
                    return@runCatching clientFor(endpoint).newCall(request).execute().use { response ->
                        val bodyString = response.body?.string().orEmpty()
                        if (!response.isSuccessful) {
                            val code = response.code
                            val detail = bodyString.trim().replace(Regex("\\s+"), " ").take(140)
                            val msg = if (detail.isNotEmpty()) "Transcription failed ($code): $detail" else "Transcription failed ($code)"
                            if (code == 429 || code == 502 || code == 503 || code == 504) {
                                throw IOException(msg)
                            } else {
                                throw NonRetryableHttpException(code, msg)
                            }
                        }
                        parseTranscriptionText(bodyString)
                    }
                } catch (e: NonRetryableHttpException) {
                    throw e
                } catch (e: IOException) {
                    if (attempt >= retryDelaysMs.size) throw e
                    delay(retryDelaysMs[attempt])
                    attempt++
                }
            }
            error("Unreachable")
        }
    }

    /**
     * Streams raw 24kHz 16-bit signed little-endian mono PCM chunks directly from /audio/speech.
     */
    suspend fun synthesizeToStream(
        baseUrl: String,
        apiKey: String,
        model: String,
        voice: String,
        text: String,
        speed: Float = 1.0f,
        onPcmChunk: suspend (ByteArray) -> Unit
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val endpoint = "${normalizeBaseUrl(baseUrl)}/audio/speech"
            val payloadJson = buildSpeechRequestJson(
                model = model,
                input = text,
                voice = voice,
                speed = speed
            )
            val request = Request.Builder()
                .url(endpoint)
                .apply {
                    if (apiKey.isNotBlank()) {
                        header("Authorization", "Bearer ${apiKey.trim()}")
                    }
                }
                .post(payloadJson.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()

            val call = clientFor(endpoint).newCall(request)
            val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
                if (cause != null) call.cancel()
            }
            try {
                call.execute().use { response ->
                if (!response.isSuccessful) {
                    val detail = runCatching { response.body?.string().orEmpty() }.getOrDefault("")
                        .trim().replace(Regex("\\s+"), " ").take(140)
                    val msg = if (detail.isNotEmpty()) "Speech synthesis failed (${response.code}): $detail" else "Speech synthesis failed (${response.code})"
                    throw IOException(msg)
                }
                val stream = response.body?.byteStream()
                    ?: throw IOException("Empty response stream from /audio/speech")

                val readBuffer = ByteArray(4096)
                var leftoverByte: Byte? = null

                while (isActive) {
                    val count = stream.read(readBuffer)
                    if (count <= 0) break

                    val combined: ByteArray = if (leftoverByte != null) {
                        ByteArray(count + 1).apply {
                            this[0] = leftoverByte!!
                            System.arraycopy(readBuffer, 0, this, 1, count)
                        }.also { leftoverByte = null }
                    } else {
                        readBuffer.copyOf(count)
                    }

                    val evenLength = combined.size and 1.inv()
                    if (combined.size != evenLength) {
                        leftoverByte = combined[combined.size - 1]
                    }
                    if (evenLength > 0) {
                        onPcmChunk(
                            if (evenLength == combined.size) combined else combined.copyOf(evenLength)
                        )
                    }
                }
                if (!isActive) throw CancellationException("TTS synthesis cancelled")
            }
            Result.success(Unit)
            } finally {
                cancelHandle?.dispose()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Throwable) {
            if (!isActive) throw CancellationException("TTS synthesis cancelled", t)
            Result.failure(t)
        }
    }


    /**
     * Verifies an OpenAI-compatible /audio/transcriptions endpoint using a tiny 0.3s silent WAV probe.
     */
    suspend fun testTranscriptionConnection(
        baseUrl: String,
        apiKey: String,
        model: String
    ): Result<String> {
        val silentWav = WavEncoder.encodePcm16ToWav(ByteArray(16_000 * 2 * 3 / 10), 16_000)
        return transcribe(
            baseUrl = baseUrl,
            apiKey = apiKey,
            model = model,
            wavBytes = silentWav
        ).map { "OK" }
    }

    /**
     * Verifies an OpenAI-compatible /audio/speech endpoint by requesting a tiny PCM sample.
     */
    suspend fun testSpeechConnection(
        baseUrl: String,
        apiKey: String,
        model: String,
        voice: String
    ): Result<Int> {
        var totalBytes = 0
        return synthesizeToStream(
            baseUrl = baseUrl,
            apiKey = apiKey,
            model = model,
            voice = voice,
            text = "OK",
            speed = 1.0f
        ) { chunk ->
            totalBytes += chunk.size
        }.mapCatching {
            if (totalBytes <= 0) throw IOException("Speech endpoint returned empty audio.")
            totalBytes
        }
    }

    companion object {
        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        fun isLoopbackHost(host: String): Boolean {
            val normalized = host.trim().lowercase().removePrefix("[").removeSuffix("]")
            return normalized == "127.0.0.1" || normalized == "localhost" || normalized == "::1"
        }

        fun isLoopbackUrl(url: String): Boolean {
            val parsed = url.trim().toHttpUrlOrNull() ?: return false
            return isLoopbackHost(parsed.host)
        }

        fun normalizeBaseUrl(baseUrl: String): String =
            baseUrl.trim().trimEnd('/').also { value ->
                val url = value.toHttpUrlOrNull()
                val allowedScheme = url != null && (url.isHttps || isLoopbackHost(url.host))
                require(
                    allowedScheme &&
                        url!!.username.isEmpty() &&
                        url.password.isEmpty() &&
                        url.query == null &&
                        url.fragment == null
                ) { "Enter a valid HTTPS endpoint (or local loopback HTTP endpoint) without credentials." }
            }

        fun buildSpeechRequestJson(
            model: String,
            input: String,
            voice: String,
            speed: Float = 1.0f
        ): String = json.encodeToString(
            SpeechRequestPayload(
                model = model.ifBlank { "gpt-4o-mini-tts" },
                input = input,
                voice = voice.ifBlank { "marin" },
                response_format = "pcm",
                speed = speed.coerceIn(0.25f, 4.0f)
            )
        )

        fun parseTranscriptionText(responseJson: String): String =
            json.decodeFromString(TranscriptionResponsePayload.serializer(), responseJson).text.trim()

        private fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }
}
