package ai.antigem.core.voice

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collect
import ai.antigem.data.local.RustVoiceAudioHost
import org.json.JSONObject
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException

/**
 * OpenAI-compatible HTTP audio client for /audio/transcriptions (STT) and /audio/speech (streaming PCM TTS).
 */
class OpenAiAudioClient {
    @Serializable
    private data class SpeechRequestPayload(val model:String,val input:String,val voice:String,val response_format:String="pcm",val speed:Float=1.0f)
    @Serializable
    private data class TranscriptionResponsePayload(val text:String="")

    private fun endpoint(baseUrl:String,apiKey:String,model:String)=JSONObject().put("baseUrl",normalizeBaseUrl(baseUrl))
        .put("apiKey",apiKey).put("model",model)

    suspend fun transcribe(baseUrl:String,apiKey:String,model:String,wavBytes:ByteArray,
        language:String="",prompt:String="",slot:VoiceCredentialSlot=VoiceCredentialSlot.DICTATION_STT):Result<String> = runCatching {
        val request=JSONObject().put("operation","transcribe").put("endpoint",endpoint(baseUrl,apiKey,model.ifBlank{"gpt-4o-mini-transcribe"}))
            .put("input",JSONObject().put("audioBase64",android.util.Base64.encodeToString(wavBytes,android.util.Base64.NO_WRAP)).put("language",language.trim()).put("prompt",prompt.trim()))
        var text:String?=null
        RustVoiceAudioHost.execute(VoicePreferences.requireVoiceContext(),if(slot==VoiceCredentialSlot.VOICE_MODE_STT)"callStt" else "dictation",request).collect{event->
            if(event is RustVoiceAudioHost.Event.Header)text=event.value.getString("text")
        }
        checkNotNull(text){"Rust voice transcription receipt is missing"}.trim()
    }.onFailure { if(it is CancellationException)throw it }

    suspend fun synthesizeToStream(baseUrl:String,apiKey:String,model:String,voice:String,text:String,speed:Float=1.0f,
        onPcmChunk:suspend(ByteArray)->Unit):Result<Unit> = runCatching {
        val request=JSONObject().put("operation","synthesize").put("endpoint",endpoint(baseUrl,apiKey,model.ifBlank{"gpt-4o-mini-tts"}))
            .put("input",JSONObject().put("text",text).put("voice",voice.ifBlank{"marin"}).put("speed",speed.coerceIn(0.25f,4.0f)))
        var received=false
        RustVoiceAudioHost.execute(VoicePreferences.requireVoiceContext(),"speech",request).collect{event->
            if(event is RustVoiceAudioHost.Event.Pcm){received=true;onPcmChunk(event.bytes)}
        }
        check(received){"Rust voice synthesis ended without audio"}
    }.onFailure{if(it is CancellationException)throw it}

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

    }
}
