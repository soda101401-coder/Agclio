package ai.antigem.core.voice

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class VoiceProtocolTest {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Test
    fun `wav encoder writes valid RIFF WAVE header and computes RMS`() {
        val pcm = byteArrayOf(0x00, 0x40, 0x00, 0x40) // two samples of +16384 (~0.5 amplitude)
        val wav = WavEncoder.encodePcm16ToWav(pcm, sampleRate = 16_000, channels = 1)

        assertEquals(44 + pcm.size, wav.size)
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(wav, 12, 4, Charsets.US_ASCII))
        assertEquals("data", String(wav, 36, 4, Charsets.US_ASCII))

        val rms = WavEncoder.computeRmsAmplitude(pcm)
        assertEquals(0.5f, rms, 0.01f)
    }

    @Test
    fun `openai audio client builds pcm speech payload and parses transcription`() {
        assertEquals(
            "https://api.openai.com/v1",
            OpenAiAudioClient.normalizeBaseUrl("https://api.openai.com/v1///")
        )
        val payload = OpenAiAudioClient.buildSpeechRequestJson(
            model = "gpt-4o-mini-tts",
            input = "Hello world",
            voice = "marin",
            speed = 1.25f
        )
        val obj = json.parseToJsonElement(payload).jsonObject
        assertEquals("pcm", obj["response_format"]?.jsonPrimitive?.content)
        assertEquals("marin", obj["voice"]?.jsonPrimitive?.content)
        assertEquals("Hello world", OpenAiAudioClient.parseTranscriptionText("""{"text":"  Hello world "}"""))
    }

    @Test
    fun `openai realtime client builds GA request without OpenAI-Beta header and parses events`() {
        val request = OpenAiRealtimeClient.buildWebSocketRequest(
            baseUrl = "wss://api.openai.com/v1/realtime",
            model = "gpt-realtime-2.1-mini",
            apiKey = "sk-test-123"
        )
        assertEquals(
            "https://api.openai.com/v1/realtime?model=gpt-realtime-2.1-mini",
            request.url.toString()
        )
        assertEquals("Bearer sk-test-123", request.header("Authorization"))
        assertNull(request.header("OpenAI-Beta"))

        val update = OpenAiRealtimeClient.buildSessionUpdatePayload(
            voice = "marin",
            instructions = "Be concise.",
            bargeInEnabled = true
        )
        val root = json.parseToJsonElement(update).jsonObject
        assertEquals("session.update", root["type"]?.jsonPrimitive?.content)
        val session = root["session"]!!.jsonObject
        assertEquals("realtime", session["type"]?.jsonPrimitive?.content)
        assertEquals("audio", session["output_modalities"]!!.jsonArray[0].jsonPrimitive.content)
        val turnDetection = session["audio"]!!.jsonObject["input"]!!.jsonObject["turn_detection"]!!.jsonObject
        assertEquals("server_vad", turnDetection["type"]?.jsonPrimitive?.content)
        assertTrue(turnDetection["interrupt_response"]!!.jsonPrimitive.boolean)

        assertEquals(
            RealtimeServerEvent.SpeechStarted,
            OpenAiRealtimeClient.parseServerEvent("""{"type":"input_audio_buffer.speech_started"}""")
        )

        val pcmSample = byteArrayOf(1, 2, 3, 4)
        val audioEvent = OpenAiRealtimeClient.parseServerEvent(
            """{"type":"response.output_audio.delta","delta":"${Base64.getEncoder().encodeToString(pcmSample)}"}"""
        ) as RealtimeServerEvent.OutputAudioDelta
        assertArrayEquals(pcmSample, audioEvent.pcm24k)

        val transcriptEvent = OpenAiRealtimeClient.parseServerEvent(
            """{"type":"conversation.item.input_audio_transcription.completed","transcript":"Run gradle test"}"""
        ) as RealtimeServerEvent.InputTranscriptCompleted
        assertEquals("Run gradle test", transcriptEvent.transcript)
    }

    @Test
    fun `gemini live client builds setup and realtime audio frames and parses serverContent`() {
        val ws = GeminiLiveClient.buildWebSocketRequest("AIzaTestKey")
        assertEquals("generativelanguage.googleapis.com", ws.url.host)
        assertNull(ws.url.query)
        assertEquals("AIzaTestKey", ws.header("x-goog-api-key"))

        val setupJson = GeminiLiveClient.buildSetupPayload(
            model = "models/gemini-3.8-live",
            voiceName = "Puck",
            systemPrompt = "Concise voice coding assistant.",
            bargeInEnabled = true
        )
        val setup = json.parseToJsonElement(setupJson).jsonObject["setup"]!!.jsonObject
        assertEquals("models/gemini-3.8-live", setup["model"]?.jsonPrimitive?.content)
        assertEquals(
            "START_OF_ACTIVITY_INTERRUPTS",
            setup["realtimeInputConfig"]!!.jsonObject["activityHandling"]?.jsonPrimitive?.content
        )
        assertTrue(setup.containsKey("inputAudioTranscription"))
        assertTrue(setup.containsKey("outputAudioTranscription"))

        val audioFrame = GeminiLiveClient.buildRealtimeAudioPayload(byteArrayOf(5, 6))
        val rtAudio = json.parseToJsonElement(audioFrame).jsonObject["realtimeInput"]!!.jsonObject["audio"]!!.jsonObject
        assertEquals("audio/pcm;rate=16000", rtAudio["mimeType"]?.jsonPrimitive?.content)

        val pcmOut = byteArrayOf(10, 20, 30, 40)
        val b64 = Base64.getEncoder().encodeToString(pcmOut)
        val serverMsg = """
            {
              "serverContent": {
                "interrupted": true,
                "inputTranscription": { "text": "Stop" },
                "outputTranscription": { "text": "Okay" },
                "modelTurn": {
                  "parts": [
                    { "inlineData": { "mimeType": "audio/pcm;rate=24000", "data": "$b64" } }
                  ]
                }
              }
            }
        """.trimIndent()
        val events = GeminiLiveClient.parseServerMessage(serverMsg)
        assertTrue(events.any { it is GeminiLiveEvent.Interrupted })
        assertTrue(events.any { it is GeminiLiveEvent.InputTranscript && it.text == "Stop" })
        assertTrue(events.any { it is GeminiLiveEvent.OutputTranscript && it.text == "Okay" })
        val audioChunk = events.filterIsInstance<GeminiLiveEvent.OutputAudioChunk>().single()
        assertArrayEquals(pcmOut, audioChunk.pcm24k)
    }

    @Test
    fun `voice settings defaults round-trip through kotlinx serialization`() {
        val original = VoiceSettings()
        val encoded = json.encodeToString(VoiceSettings.serializer(), original)
        val decoded = json.decodeFromString(VoiceSettings.serializer(), encoded)
        assertEquals(original, decoded)
        assertEquals(SttProviderKind.SYSTEM_OFFLINE, decoded.dictationProvider)
        assertEquals(decoded.dictationProvider, decoded.voiceModeSttProvider)
    }
}
