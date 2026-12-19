package ai.antigem.core.voice

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import java.util.Locale
import javax.net.ssl.SSLHandshakeException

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
            model = "gpt-4o-mini-realtime-preview",
            apiKey = "sk-test-123"
        )
        assertEquals(
            "https://api.openai.com/v1/realtime?model=gpt-4o-mini-realtime-preview",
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
            model = "models/gemini-2.5-flash-native-audio-preview-12-2025",
            voiceName = "Puck",
            systemPrompt = "Concise voice coding assistant.",
            bargeInEnabled = true
        )
        val setup = json.parseToJsonElement(setupJson).jsonObject["setup"]!!.jsonObject
        assertEquals("models/gemini-2.5-flash-native-audio-preview-12-2025", setup["model"]?.jsonPrimitive?.content)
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
    fun `voice settings defaults and AGY_NATIVE dictation round-trip through kotlinx serialization`() {
        val original = VoiceSettings()
        val encoded = json.encodeToString(VoiceSettings.serializer(), original)
        val decoded = json.decodeFromString(VoiceSettings.serializer(), encoded)
        assertEquals(original, decoded)
        assertEquals(SttProviderKind.AUTO, decoded.dictationProvider)
        assertEquals(TtsProviderKind.AUTO, decoded.ttsProvider)
        assertEquals(decoded.dictationProvider, decoded.voiceModeSttProvider)
        assertEquals(VoiceSettings.DEFAULT_AGY_VOICE, decoded.agyVoiceName)

        val agyStt = VoiceSettings(
            dictationProvider = SttProviderKind.AGY_NATIVE,
            voiceModeSttProvider = SttProviderKind.AGY_NATIVE
        )
        val agyDecoded = json.decodeFromString(
            VoiceSettings.serializer(),
            json.encodeToString(VoiceSettings.serializer(), agyStt)
        )
        assertEquals(SttProviderKind.AGY_NATIVE, agyDecoded.dictationProvider)
        assertEquals(SttProviderKind.AGY_NATIVE, agyDecoded.voiceModeSttProvider)
    }

    @Test
    fun `agy voice client builds websocket request with auth headers and decodes proto3 server frames`() {
        val target = AgyVoiceTarget(
            hubUrl = "http://127.0.0.1:1241/",
            conversationId = "cascade-123",
            planModelNumber = 42,
            voiceName = "Puck",
            acceptLanguage = "zh-CN,en;q=0.5",
            headers = mapOf("x-ag1234567890ab_9qx" to "csrf-token-xyz")
        )
        assertEquals("http://127.0.0.1:1241/voice/health", AgyVoiceClient.buildHealthUrl(target))
        val wsUrl = AgyVoiceClient.buildWebSocketUrl(target, 16_000)
        assertTrue(wsUrl.startsWith("ws://127.0.0.1:1241/voice/ws?"))
        val req = AgyVoiceClient.buildWebSocketRequest(target, 16_000)
        assertEquals(AgyVoiceClient.SUBPROTOCOL, req.header("Sec-WebSocket-Protocol"))
        assertEquals("zh-CN,en;q=0.5", req.header("Accept-Language"))
        assertEquals("csrf-token-xyz", req.header("x-ag1234567890ab_9qx"))
        assertEquals("antiGem-Android-Native", req.header("User-Agent"))
        assertEquals("cascade-123", req.url.queryParameter("conversation_id"))
        assertEquals("42", req.url.queryParameter("plan_model"))
        assertEquals("16000", req.url.queryParameter("sample_rate"))
        // Invalid legacy Gemini voice name "Puck" is sanitized to official AGY voice "Fola".
        assertEquals("Fola", req.url.queryParameter("voice"))

        val pcmIn = byteArrayOf(1, 2, 3, 4)
        val encoded = AgyVoiceClient.encodeMicAudio(pcmIn).toByteArray()
        assertArrayEquals(byteArrayOf(0x12, 0x04, 1, 2, 3, 4), encoded)

        // VoiceServerMessage: voice_audio(1)=[9,8], status(2)={state=2,cascade_id="c1"}, clear_audio(9)={}
        val serverBytes = byteArrayOf(
            0x0A, 0x02, 9, 8,
            0x12, 0x06, 0x08, 0x02, 0x32, 0x02, 'c'.code.toByte(), '1'.code.toByte(),
            0x4A, 0x00
        )
        val events = AgyVoiceClient.parseServerMessage(serverBytes)
        val audio = events.filterIsInstance<AgyVoiceEvent.OutputAudioChunk>().single()
        assertArrayEquals(byteArrayOf(9, 8), audio.pcm24k)
        val status = events.filterIsInstance<AgyVoiceEvent.Status>().single()
        assertEquals(AgyVoiceState.LISTENING, status.state)
        assertEquals("c1", status.cascadeId)
        assertTrue(events.any { it is AgyVoiceEvent.ClearAudio })
    }

    @Test
    fun `agy voice client classifies structured failureReason and formats bilingual guidance`() {
        // VoiceServerMessage: status(2)={state=5(FAILED), failure_reason=5(ACCESS_DENIED)}
        val failedFrame = byteArrayOf(
            0x12, 0x04, 0x08, 0x05, 0x10, 0x05
        )
        val status = AgyVoiceClient.parseServerMessage(failedFrame)
            .filterIsInstance<AgyVoiceEvent.Status>()
            .single()
        assertEquals(AgyVoiceState.FAILED, status.state)
        assertEquals(AgyVoiceFailureReason.ACCESS_DENIED, status.failureKind)
        assertTrue(status.failureKind.isPermanent)
        assertTrue(status.userFacingError(Locale.SIMPLIFIED_CHINESE).contains("权限"))
        assertTrue(status.userFacingError(Locale.US).contains("sign in", ignoreCase = true))

        // Wire failure_reason=1 (SERVER_UNAVAILABLE) and 2 (THROTTLED) must be retryable (not permanent)
        assertEquals(AgyVoiceFailureReason.SERVER_UNAVAILABLE, AgyVoiceFailureReason.fromWire(1))
        assertFalse(AgyVoiceFailureReason.SERVER_UNAVAILABLE.isPermanent)
        assertEquals(AgyVoiceFailureReason.THROTTLED, AgyVoiceFailureReason.fromWire(2))
        assertFalse(AgyVoiceFailureReason.THROTTLED.isPermanent)
        assertEquals(AgyVoiceFailureReason.CONVERSATION_GONE, AgyVoiceFailureReason.fromWire(9))
        assertTrue(AgyVoiceFailureReason.CONVERSATION_GONE.isPermanent)

        // Proxy / TLS inspection / HTTP/2 classification
        val tlsReason = AgyVoiceClient.classifyFailure(
            throwable = SSLHandshakeException("PKIX path building failed")
        )
        assertEquals(AgyVoiceFailureReason.NETWORK_OR_PROXY, tlsReason)
        assertTrue(AgyVoiceClient.formatFailureMessage(tlsReason, locale = Locale.SIMPLIFIED_CHINESE).contains("代理"))
        assertTrue(AgyVoiceClient.formatFailureMessage(tlsReason, locale = Locale.US).contains("proxy", ignoreCase = true))

        // Active stream limit
        val streamReason = AgyVoiceClient.classifyFailure(rawMessage = "active stream limit reached")
        assertEquals(AgyVoiceFailureReason.ACTIVE_STREAM_LIMIT, streamReason)

        // Server unavailable / overloaded
        val demandReason = AgyVoiceClient.classifyFailure(httpCode = 503, rawMessage = "model overloaded")
        assertEquals(AgyVoiceFailureReason.SERVER_UNAVAILABLE, demandReason)

        // Cloud chat unsupported
        val cloudReason = AgyVoiceClient.classifyFailure(rawMessage = "cloud_chat_no_voice")
        assertEquals(AgyVoiceFailureReason.CLOUD_CHAT_UNSUPPORTED, cloudReason)
        assertTrue(cloudReason.isPermanent)

        // Auth required
        val authReason = AgyVoiceClient.classifyFailure(httpCode = 401, rawMessage = "unauthenticated")
        assertEquals(AgyVoiceFailureReason.ACCESS_DENIED, authReason)
        assertTrue(authReason.isPermanent)
    }

    @Test
    fun `agy dictation availability supports Business licenses and hides when dictation models unavailable`() {
        // Consumer account before catalog loads
        assertTrue(
            AgyVoiceClient.isAgyDictationAvailable(
                isLoggedIn = true,
                isOffline = false,
                modelsLoaded = false
            )
        )
        // Business / Enterprise account with Gemini model enabled (v1.6.0)
        assertTrue(
            AgyVoiceClient.isAgyDictationAvailable(
                isLoggedIn = true,
                isOffline = false,
                teamsTier = "BUSINESS",
                planName = "Enterprise",
                enabledModelIds = listOf("gemini-2.5-flash"),
                modelsLoaded = true
            )
        )
        // Catalog loaded but no dictation-capable models enabled -> auto-hide
        assertFalse(
            AgyVoiceClient.isAgyDictationAvailable(
                isLoggedIn = true,
                isOffline = false,
                teamsTier = "BUSINESS",
                enabledModelIds = listOf("claude-sonnet-4"),
                modelsLoaded = true
            )
        )
        // Offline / unauthenticated / API-key-only -> auto-hide
        assertFalse(AgyVoiceClient.isAgyDictationAvailable(isLoggedIn = false, isOffline = false))
        assertFalse(AgyVoiceClient.isAgyDictationAvailable(isLoggedIn = true, isOffline = true))
        assertFalse(AgyVoiceClient.isAgyDictationAvailable(isLoggedIn = true, isOffline = false, isApiKeyOnly = true))
    }

    @Test
    fun `claude voice client builds request and parses transcript frames`() {
        val url = ClaudeVoiceClient.buildWebSocketUrl("zh")
        assertTrue(url.startsWith("wss://api.anthropic.com/api/ws/speech_to_text/voice_stream?"))
        val req = ClaudeVoiceClient.buildWebSocketRequest("tok-123", "zh")
        assertEquals("Bearer tok-123", req.header("Authorization"))
        assertEquals("cli", req.header("x-app"))
        assertEquals("zh", req.url.queryParameter("language"))

        val partial = ClaudeVoiceClient.parseServerFrame("""{"type":"TranscriptText","data":"hello"}""")
        assertEquals(ClaudeVoiceEvent.Partial("hello"), partial)
        val endpoint = ClaudeVoiceClient.parseServerFrame("""{"type":"TranscriptEndpoint","data":"hello"}""")
        assertEquals(ClaudeVoiceEvent.Endpoint("hello"), endpoint)
        val err = ClaudeVoiceClient.parseServerFrame("""{"type":"TranscriptError","description":"bad"}""")
        assertEquals(ClaudeVoiceEvent.Error("bad"), err)
    }

    @Test
    fun `live talker tool calls and cascaded spoken prompt work`() {
        val geminiSetup = GeminiLiveClient.buildSetupPayload("gemini-2.5-flash-native-audio-preview-12-2025", "Puck", "Base", true, enableAgentBridge = true)
        assertTrue(geminiSetup.contains(AGENT_TASK_TOOL_NAME))
        val geminiCall = GeminiLiveClient.parseServerMessage(
            """{"toolCall":{"functionCalls":[{"id":"c1","name":"$AGENT_TASK_TOOL_NAME","args":{"instruction":"run tests"}}]}}"""
        ).filterIsInstance<GeminiLiveEvent.ToolCall>().single()
        assertEquals("c1", geminiCall.id)
        assertEquals("run tests", geminiCall.instruction)
        assertTrue(GeminiLiveClient.buildToolResponsePayload("c1", AGENT_TASK_TOOL_NAME, "ok").contains("\"toolResponse\""))

        val oaiSetup = OpenAiRealtimeClient.buildSessionUpdatePayload("marin", "Base", true, enableAgentBridge = true)
        assertTrue(oaiSetup.contains(AGENT_TASK_TOOL_NAME))
        val oaiCall = OpenAiRealtimeClient.parseServerEvent(
            """{"type":"response.function_call_arguments.done","call_id":"c2","name":"$AGENT_TASK_TOOL_NAME","arguments":"{\"instruction\":\"fix bug\"}"}"""
        ) as RealtimeServerEvent.ToolCall
        assertEquals("c2", oaiCall.callId)
        assertEquals("fix bug", oaiCall.instruction)
        assertTrue(OpenAiRealtimeClient.buildToolOutputPayload("c2", "done").contains("function_call_output"))

        assertNull(cascadedVoiceInstruction(conciseEnabled = false, discussOnly = false))
        assertTrue(cascadedVoiceInstruction(conciseEnabled = true, discussOnly = false)
            ?.startsWith("[Phone Call Turn —") == true)
        assertTrue(cascadedVoiceInstruction(conciseEnabled = false, discussOnly = true)
            ?.startsWith("[Phone Call Turn (Light Chat)") == true)
    }

    @Test
    fun voiceSettingsDefaultsToAutoAndAgyLoopbackDetectionWorks() {
        assertEquals(VoiceModeEngine.AUTO, VoiceSettings().voiceModeEngine)
        assertEquals(VoiceCallThinkingTier.OFF, VoiceSettings().voiceCallThinkingTier)
        assertTrue(VoiceSettings().voiceCallDiscussOnly)
        assertTrue(AgyVoiceClient.isLoopbackHost("127.0.0.1"))
        assertTrue(AgyVoiceClient.isLoopbackHost("localhost"))
        assertTrue(AgyVoiceClient.isLoopbackHost("::1"))
        assertFalse(AgyVoiceClient.isLoopbackHost("hub.example.com"))
    }

    @Test
    fun openAiAudioClientAllowsLoopbackHttpAndRejectsRemoteHttp() {
        assertEquals(
            "http://127.0.0.1:18765/v1",
            OpenAiAudioClient.normalizeBaseUrl("http://127.0.0.1:18765/v1/")
        )
        assertEquals(
            "http://localhost:18765/v1",
            OpenAiAudioClient.normalizeBaseUrl("http://localhost:18765/v1")
        )
        assertTrue(OpenAiAudioClient.isLoopbackUrl("http://127.0.0.1:18765/v1"))
        assertFalse(OpenAiAudioClient.isLoopbackUrl("https://api.openai.com/v1"))
        val remoteHttpRejected = runCatching {
            OpenAiAudioClient.normalizeBaseUrl("http://api.openai.com/v1")
        }.isFailure
        assertTrue(remoteHttpRejected)
    }

    @Test
    fun `speakable text filter splits aggressive first clause deterministically while preserving punctuation`() {
        val cjk = "你好，我正在帮你检查这次构建失败的原因，稍等片刻。我已经定位到问题，正在修复中。"
        val chunks = SpeakableTextFilter.splitStreamingChunks(cjk, aggressiveFirstClause = true)
        // First short comma ("你好，") is below the 10-CJK floor; flushes on the second comma and keeps punctuation.
        assertEquals(
            listOf(
                "你好，我正在帮你检查这次构建失败的原因，",
                "稍等片刻。",
                "我已经定位到问题，正在修复中。"
            ),
            chunks
        )
        // Subsequent chunks use hard sentence boundaries (do not split the third chunk's comma).
        assertEquals(chunks[0], SpeakableTextFilter.splitStreamingChunks(cjk.substring(0, 22), aggressiveFirstClause = true)[0])

        // Legacy splitSentences remains hard-sentence only.
        assertEquals(
            listOf("你好，我正在帮你检查这次构建失败的原因，稍等片刻。", "我已经定位到问题，正在修复中。"),
            SpeakableTextFilter.splitSentences(cjk)
        )

        // English decimal, thousand separator, and time must not trigger false splits.
        val en = "At 12:30 we processed 1,000 records for v2.5, then we deployed cleanly. Next step is verification, and monitoring."
        val enChunks = SpeakableTextFilter.splitStreamingChunks(en, aggressiveFirstClause = true)
        assertEquals(
            listOf(
                "At 12:30 we processed 1,000 records for v2.5,",
                "then we deployed cleanly.",
                "Next step is verification, and monitoring."
            ),
            enChunks
        )
    }
}
