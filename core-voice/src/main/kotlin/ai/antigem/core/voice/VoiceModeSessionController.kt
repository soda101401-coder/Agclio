package ai.antigem.core.voice

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Orchestrates full-duplex Voice Mode across four interchangeable engines:
 * - AGENT_CASCADED: local/API STT -> Agclio coding agent -> streaming sentence-by-sentence TTS
 * - AGY_NATIVE: Antigravity Hub native `jetski-voice-proto` WebSocket (16kHz-in / 24kHz-out)
 * - OPENAI_REALTIME: GA OpenAI Realtime 24kHz PCM WebSocket with server_vad barge-in
 * - GEMINI_LIVE: Gemini Live BidiGenerateContent 16kHz-in / 24kHz-out WebSocket
 */
class VoiceModeSessionController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onDispatchAgentPrompt: (String) -> Boolean,
    private val onInterruptAgent: () -> Unit,
    private val resolveAutoEngine: () -> VoiceModeEngine = { VoiceModeEngine.AGENT_CASCADED },
    private val resolveAgyVoiceTarget: () -> AgyVoiceTarget? = { null },
    private val prepareAgyVoiceTarget: (suspend () -> Result<AgyVoiceTarget>)? = null,
    private val onAgyConversationBound: (String) -> Unit = {},
    private val resolveCodexTransport: () -> CodexRealtimeTransport? = { null },
    private val onExecuteAgentTask: (suspend (String) -> String)? = null,
    resolveClaudeAccessToken: suspend () -> Result<String> = {
        Result.failure(IllegalStateException("Claude Code OAuth is not configured."))
    }
) {
    private val appContext = context.applicationContext
    private val dictationController = VoiceDictationController(appContext, scope, resolveClaudeAccessToken)
    private val readAloudController = VoiceReadAloudController(appContext, scope)
    private val realtimeClient = OpenAiRealtimeClient()
    private val geminiLiveClient = GeminiLiveClient()
    private val agyVoiceClient = AgyVoiceClient()
    private var codexTransport: CodexRealtimeTransport? = null
    private var codexAudioChannel: Channel<ByteArray>? = null
    private var codexAudioJob: Job? = null

    private val _state = MutableStateFlow(VoiceSessionState())
    val state: StateFlow<VoiceSessionState> = _state.asStateFlow()

    private var duplexEngine: DuplexAudioEngine? = null
    private var sentenceChannel: Channel<String>? = null
    private var ttsConsumerJob: Job? = null
    private var amplitudeCollectorJob: Job? = null

    private var activeSettings: VoiceSettings = VoiceSettings()
    private var activeEngine: VoiceModeEngine = VoiceModeEngine.AGENT_CASCADED
    private var spokenSentenceCount = 0
    @Volatile private var sessionActive = false
    @Volatile private var generation = 0L
    @Volatile private var liveReady = false
    private var pendingTranscript: String? = null
    private var awaitingAnswer = false
    private var lastBoundAgyCascadeId: String? = null
    private var lastAgyAssistantSeq: Int = -1

    fun start() {
        stop()
        VoicePreferences.init(appContext)
        val settings = VoicePreferences.settings.value
        activeSettings = settings
        sessionActive = true
        spokenSentenceCount = 0

        val resolvedEngine = when (settings.voiceModeEngine) {
            VoiceModeEngine.AUTO -> resolveAutoEngine().takeIf { it != VoiceModeEngine.AUTO }
                ?: VoiceModeEngine.AGENT_CASCADED
            else -> settings.voiceModeEngine
        }
        activeEngine = resolvedEngine

        _state.value = VoiceSessionState(
            phase = VoiceSessionPhase.CONNECTING,
            engine = resolvedEngine,
            isMuted = false,
            manualSend = resolvedEngine == VoiceModeEngine.AGENT_CASCADED && !settings.autoSendOnSilence,
            statusDetail = "Starting ${resolvedEngine.name.lowercase().replace('_', ' ')}..."
        )

        runCatching {
            when (resolvedEngine) {
                VoiceModeEngine.AUTO,
                VoiceModeEngine.AGENT_CASCADED -> startCascadedSession(settings)
                VoiceModeEngine.AGY_NATIVE -> startAgyNativeSession(settings)
                VoiceModeEngine.CODEX_NATIVE -> startCodexNativeSession(settings)
                VoiceModeEngine.OPENAI_REALTIME -> startOpenAiRealtimeSession(settings)
                VoiceModeEngine.GEMINI_LIVE -> startGeminiLiveSession(settings)
            }
        }.onFailure { failSession("Voice startup failed. Check the endpoint and device settings.") }
    }

    fun stop() {
        generation++
        sessionActive = false
        liveReady = false
        pendingTranscript = null
        awaitingAnswer = false
        spokenSentenceCount = 0
        lastBoundAgyCascadeId = null
        lastAgyAssistantSeq = -1

        amplitudeCollectorJob?.cancel()
        amplitudeCollectorJob = null
        ttsConsumerJob?.cancel()
        ttsConsumerJob = null
        sentenceChannel?.close()
        sentenceChannel = null

        dictationController.cancel()
        readAloudController.stop()
        realtimeClient.disconnect()
        geminiLiveClient.disconnect()
        agyVoiceClient.disconnect()
        codexAudioJob?.cancel()
        codexAudioJob = null
        codexAudioChannel?.close()
        codexAudioChannel = null
        val prevCodex = codexTransport
        codexTransport = null
        if (prevCodex != null) scope.launch(Dispatchers.IO) { runCatching { prevCodex.stop() } }
        duplexEngine?.stop()
        duplexEngine = null

        _state.value = VoiceSessionState(
            phase = VoiceSessionPhase.IDLE,
            engine = activeEngine
        )
    }

    fun toggleMute() {
        if (!sessionActive) return
        val nextMuted = !_state.value.isMuted
        _state.value = _state.value.copy(
            isMuted = nextMuted,
            inputAmplitude = if (nextMuted) 0f else _state.value.inputAmplitude
        )
        duplexEngine?.setMuted(nextMuted)

        if (activeEngine == VoiceModeEngine.AGENT_CASCADED) {
            if (nextMuted) {
                pendingTranscript = null
                dictationController.cancel()
            } else if (_state.value.phase == VoiceSessionPhase.LISTENING) {
                beginCascadedListening(activeSettings)
            }
        }
    }

    fun interrupt() {
        if (!sessionActive) return
        when (activeEngine) {
            VoiceModeEngine.AUTO,
            VoiceModeEngine.AGENT_CASCADED -> {
                readAloudController.stop()
                ttsConsumerJob?.cancel()
                sentenceChannel?.close()
                startCascadedTtsConsumer(activeSettings)
                spokenSentenceCount = 0
                awaitingAnswer = false
                onInterruptAgent()
                _state.value = _state.value.copy(
                    phase = VoiceSessionPhase.INTERRUPTED,
                    outputAmplitude = 0f,
                    statusDetail = "Interrupted"
                )
                beginCascadedListening(activeSettings)
            }

            VoiceModeEngine.OPENAI_REALTIME -> {
                duplexEngine?.flushPlayback()
                realtimeClient.cancelResponse()
                _state.value = _state.value.copy(
                    phase = VoiceSessionPhase.LISTENING,
                    outputAmplitude = 0f,
                    statusDetail = "Listening"
                )
            }

            VoiceModeEngine.AGY_NATIVE,
            VoiceModeEngine.CODEX_NATIVE,
            VoiceModeEngine.GEMINI_LIVE -> {
                duplexEngine?.flushPlayback()
                _state.value = _state.value.copy(
                    phase = VoiceSessionPhase.LISTENING,
                    outputAmplitude = 0f,
                    statusDetail = "Listening"
                )
            }
        }
    }

    fun onAgentStreamingText(fullText: String, isStreaming: Boolean) {
        if (!sessionActive || !awaitingAnswer || activeEngine != VoiceModeEngine.AGENT_CASCADED) return

        val filtered = SpeakableTextFilter.toSpeakableText(
            raw = fullText,
            skipCodeBlocks = activeSettings.speakableCodeFilterEnabled
        )
        _state.value = _state.value.copy(assistantTranscript = filtered)

        val sentences = SpeakableTextFilter.splitSentences(filtered)
        val readyCount = if (isStreaming) (sentences.size - 1).coerceAtLeast(0) else sentences.size

        if (readyCount > spokenSentenceCount) {
            val channel = sentenceChannel
            for (index in spokenSentenceCount until readyCount) {
                channel?.trySend(sentences[index])
            }
            spokenSentenceCount = readyCount
        }

        if (!isStreaming) {
            awaitingAnswer = false
            // Queue an end-of-turn marker behind the last utterance, including an empty reply.
            sentenceChannel?.trySend("")
        }
    }

    fun release() {
        stop()
        dictationController.release()
        readAloudController.release()
    }

    private fun startCascadedSession(settings: VoiceSettings) {
        startCascadedTtsConsumer(settings)
        amplitudeCollectorJob = scope.launch {
            dictationController.state.collect { dState ->
                if (sessionActive && activeEngine == VoiceModeEngine.AGENT_CASCADED) {
                    _state.value = _state.value.copy(inputAmplitude = dState.amplitude)
                }
            }
        }
        beginCascadedListening(settings)
    }

    private var confirmed = false

    fun submitTranscript() {
        if (!sessionActive || _state.value.isMuted || _state.value.phase != VoiceSessionPhase.LISTENING ||
            activeEngine != VoiceModeEngine.AGENT_CASCADED) return
        val text = pendingTranscript
        if (text == null) {
            confirmed = true
            dictationController.stop()
            return
        }
        pendingTranscript = null
        spokenSentenceCount = 0
        awaitingAnswer = true
        _state.value = _state.value.copy(
            phase = VoiceSessionPhase.THINKING, assistantTranscript = "", statusDetail = null
        )
        val dispatched = formatCascadedVoicePrompt(text, activeSettings.voiceConcisePromptEnabled)
        if (!onDispatchAgentPrompt(dispatched)) failSession("The current conversation is not ready to send.")
    }

    private fun beginCascadedListening(settings: VoiceSettings) {
        confirmed = false
        if (!sessionActive) return
        if (_state.value.isMuted) {
            _state.value = _state.value.copy(phase = VoiceSessionPhase.LISTENING, statusDetail = null)
            return
        }
        _state.value = _state.value.copy(
            phase = VoiceSessionPhase.LISTENING,
            statusDetail = "Listening",
            error = null
        )
        val config = DictationRequestConfig(
            provider = settings.voiceModeSttProvider,
            baseUrl = settings.voiceModeSttBaseUrl,
            model = settings.voiceModeSttModel,
            apiKeySlot = VoiceCredentialSlot.VOICE_MODE_STT,
            language = settings.dictationLanguage,
            promptHint = settings.dictationPromptHint,
            hardwareAecEnabled = settings.hardwareAecEnabled,
            autoStopOnSilence = settings.autoSendOnSilence
        )
        dictationController.startWithConfig(
            config = config,
            onPartial = { partial -> _state.value = _state.value.copy(userTranscript = partial) },
            onFinal = { finalText ->
                if (!sessionActive || _state.value.isMuted) return@startWithConfig
                pendingTranscript = finalText
                _state.value = _state.value.copy(userTranscript = finalText, inputAmplitude = 0f, statusDetail = null)
                if (settings.autoSendOnSilence || confirmed) submitTranscript()
            },
            onError = { err ->
                if (!sessionActive) return@startWithConfig
                if (err.contains("No speech", ignoreCase = true) || err.contains("timed out", ignoreCase = true)) {
                    beginCascadedListening(settings)
                } else {
                    _state.value = _state.value.copy(
                        phase = VoiceSessionPhase.ERROR,
                        error = err,
                        statusDetail = err
                    )
                }
            }
        )
    }

    private fun startCascadedTtsConsumer(settings: VoiceSettings) {
        val channel = Channel<String>(Channel.UNLIMITED)
        sentenceChannel = channel
        ttsConsumerJob = scope.launch {
            for (sentence in channel) {
                if (!isActive || !sessionActive) break
                if (sentence.isEmpty()) {
                    beginCascadedListening(settings)
                    continue
                }
                _state.value = _state.value.copy(phase = VoiceSessionPhase.SPEAKING, statusDetail = null)
                try {
                    kotlinx.coroutines.withContext(Dispatchers.IO) {
                        readAloudController.speakSentence(sentence, settings) { amp ->
                            _state.value = _state.value.copy(outputAmplitude = amp)
                        }
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    failSession("Read-aloud failed.")
                    break
                }
                _state.value = _state.value.copy(outputAmplitude = 0f)
            }
        }
    }

    private fun startOpenAiRealtimeSession(settings: VoiceSettings) {
        val apiKey = VoicePreferences.getApiKey(appContext, VoiceCredentialSlot.OPENAI_REALTIME)
        if (apiKey.isBlank()) {
            failSession("OpenAI Realtime API key is not configured.")
            return
        }
        val engine = startDuplexAudio(captureRate = 24_000, hardwareAec = settings.hardwareAecEnabled) { pcm, _ ->
            realtimeClient.sendAudioPcm24k(pcm)
        } ?: return

        val ticket = generation
        val bridgeEnabled = settings.liveAgentBridgeEnabled && onExecuteAgentTask != null
        realtimeClient.connect(
            baseUrl = settings.realtimeBaseUrl,
            apiKey = apiKey,
            model = settings.realtimeModel,
            voice = settings.realtimeVoice,
            instructions = buildTalkerSystemPrompt(settings.systemPrompt, bridgeEnabled),
            bargeInEnabled = settings.bargeInEnabled,
            enableAgentBridge = bridgeEnabled,
            onEvent = { event -> if (generation == ticket) handleRealtimeEvent(event, settings, ticket) },
            onClosed = { scope.launch { if (sessionActive && generation == ticket) failSession("Voice connection closed.") } }
        )
        duplexEngine = engine
    }

    private fun handleRealtimeEvent(event: RealtimeServerEvent, settings: VoiceSettings, ticket: Long) {
        if (!sessionActive) return
        when (event) {
            RealtimeServerEvent.SessionReady -> {
                liveReady = true
                _state.value = _state.value.copy(phase = VoiceSessionPhase.LISTENING, statusDetail = "Connected · Listening")
            }

            RealtimeServerEvent.SpeechStarted -> {
                if (settings.bargeInEnabled) duplexEngine?.flushPlayback()
                _state.value = _state.value.copy(
                    phase = VoiceSessionPhase.LISTENING,
                    outputAmplitude = 0f,
                    assistantTranscript = "",
                    statusDetail = "Listening"
                )
            }

            RealtimeServerEvent.SpeechStopped ->
                _state.value = _state.value.copy(phase = VoiceSessionPhase.THINKING, statusDetail = "Thinking...")

            is RealtimeServerEvent.InputTranscriptCompleted ->
                _state.value = _state.value.copy(userTranscript = event.transcript)

            is RealtimeServerEvent.OutputAudioDelta -> {
                val outRms = duplexEngine?.writePlayback(event.pcm24k) ?: 0f
                _state.value = _state.value.copy(
                    phase = VoiceSessionPhase.SPEAKING,
                    outputAmplitude = outRms,
                    statusDetail = "Speaking"
                )
            }

            is RealtimeServerEvent.OutputTranscriptDelta ->
                _state.value = _state.value.copy(assistantTranscript = _state.value.assistantTranscript + event.delta)

            is RealtimeServerEvent.ToolCall -> runLiveAgentToolCall(ticket, event.instruction) { result ->
                realtimeClient.sendToolOutput(event.callId, result)
            }

            RealtimeServerEvent.ResponseDone ->
                _state.value = _state.value.copy(
                    phase = VoiceSessionPhase.LISTENING,
                    outputAmplitude = 0f,
                    statusDetail = "Listening"
                )

            is RealtimeServerEvent.Error -> failSession(event.message)
        }
    }

    private fun startGeminiLiveSession(settings: VoiceSettings) {
        val apiKey = VoicePreferences.getApiKey(appContext, VoiceCredentialSlot.GEMINI_LIVE)
        if (apiKey.isBlank()) {
            failSession("Gemini Live API key is not configured.")
            return
        }
        val engine = startDuplexAudio(captureRate = 16_000, hardwareAec = settings.hardwareAecEnabled) { pcm, _ ->
            geminiLiveClient.sendAudioPcm16k(pcm)
        } ?: return

        val ticket = generation
        val bridgeEnabled = settings.liveAgentBridgeEnabled && onExecuteAgentTask != null
        geminiLiveClient.connect(
            apiKey = apiKey,
            model = settings.geminiLiveModel,
            voiceName = settings.geminiLiveVoice,
            systemPrompt = buildTalkerSystemPrompt(settings.systemPrompt, bridgeEnabled),
            bargeInEnabled = settings.bargeInEnabled,
            enableAgentBridge = bridgeEnabled,
            onEvent = { event -> if (generation == ticket) handleGeminiLiveEvent(event, ticket) },
            onClosed = { scope.launch { if (sessionActive && generation == ticket) failSession("Voice connection closed.") } }
        )
        duplexEngine = engine
    }

    private fun handleGeminiLiveEvent(event: GeminiLiveEvent, ticket: Long) {
        if (!sessionActive) return
        when (event) {
            GeminiLiveEvent.SetupComplete -> {
                liveReady = true
                _state.value = _state.value.copy(phase = VoiceSessionPhase.LISTENING, statusDetail = "Connected · Listening")
            }

            GeminiLiveEvent.Interrupted -> {
                duplexEngine?.flushPlayback()
                _state.value = _state.value.copy(
                    phase = VoiceSessionPhase.INTERRUPTED,
                    outputAmplitude = 0f,
                    statusDetail = "Interrupted"
                )
            }

            is GeminiLiveEvent.InputTranscript ->
                _state.value = _state.value.copy(userTranscript = (_state.value.userTranscript + " " + event.text).trim())

            is GeminiLiveEvent.OutputTranscript ->
                _state.value = _state.value.copy(assistantTranscript = _state.value.assistantTranscript + event.text)

            is GeminiLiveEvent.ToolCall -> runLiveAgentToolCall(ticket, event.instruction) { result ->
                geminiLiveClient.sendToolResponse(event.id, event.name, result)
            }

            is GeminiLiveEvent.OutputAudioChunk -> {
                val outRms = duplexEngine?.writePlayback(event.pcm24k) ?: 0f
                _state.value = _state.value.copy(
                    phase = VoiceSessionPhase.SPEAKING,
                    outputAmplitude = outRms,
                    statusDetail = "Speaking"
                )
            }

            GeminiLiveEvent.TurnComplete ->
                _state.value = _state.value.copy(
                    phase = VoiceSessionPhase.LISTENING,
                    outputAmplitude = 0f,
                    statusDetail = "Listening"
                )

            is GeminiLiveEvent.Error -> failSession(event.message)
        }
    }

    private fun runLiveAgentToolCall(ticket: Long, instruction: String, respond: (String) -> Unit) {
        val executor = onExecuteAgentTask ?: run {
            respond("Background coding agent is unavailable.")
            return
        }
        val clean = instruction.trim()
        if (clean.isEmpty()) {
            respond("No task instruction was provided.")
            return
        }
        _state.value = _state.value.copy(phase = VoiceSessionPhase.THINKING, statusDetail = "Running agent task...")
        scope.launch(Dispatchers.IO) {
            val raw = runCatching { executor(clean) }
                .getOrElse { err -> "Task failed: ${err.message ?: "unknown error"}" }
            if (sessionActive && generation == ticket) {
                respond(raw.trim().ifEmpty { "Task completed with no text reply." }.take(MAX_TOOL_RESULT_CHARS))
            }
        }
    }

    private fun startAgyNativeSession(settings: VoiceSettings) {
        val ticket = generation
        val preparer = prepareAgyVoiceTarget
        if (preparer != null) {
            scope.launch(Dispatchers.IO) {
                val target = preparer().getOrElse { err ->
                    if (sessionActive && generation == ticket) {
                        failSession(err.message ?: "AGY native voice requires an active AGY Hub chat.")
                    }
                    return@launch
                }
                if (!sessionActive || generation != ticket) return@launch
                connectAgyVoiceTarget(target, settings, ticket)
            }
            return
        }
        val target = resolveAgyVoiceTarget()
        if (target == null || target.hubUrl.isBlank()) {
            failSession("AGY native voice requires an active AGY Hub chat.")
            return
        }
        if (target.conversationId.isBlank()) {
            failSession("Open or create an AGY chat before starting native voice.")
            return
        }
        connectAgyVoiceTarget(target, settings, ticket)
    }

    private fun connectAgyVoiceTarget(target: AgyVoiceTarget, settings: VoiceSettings, ticket: Long) {
        if (target.hubUrl.isBlank()) {
            failSession("AGY native voice requires an active AGY Hub chat.")
            return
        }
        if (target.conversationId.isBlank()) {
            failSession("Open or create an AGY chat before starting native voice.")
            return
        }
        val engine = startDuplexAudio(
            captureRate = AgyVoiceClient.DEFAULT_SAMPLE_RATE,
            hardwareAec = settings.hardwareAecEnabled
        ) { pcm, _ ->
            agyVoiceClient.sendAudioPcm(pcm)
        } ?: return

        agyVoiceClient.connect(
            target = target.copy(voiceName = settings.agyVoiceName.ifBlank { target.voiceName }),
            sampleRate = AgyVoiceClient.DEFAULT_SAMPLE_RATE,
            onEvent = { event -> if (generation == ticket) handleAgyVoiceEvent(event, settings) },
            onClosed = { reason ->
                scope.launch {
                    if (sessionActive && generation == ticket) {
                        failSession(reason ?: "AGY voice connection closed.")
                    }
                }
            }
        )
        duplexEngine = engine
    }

    private fun handleAgyVoiceEvent(event: AgyVoiceEvent, settings: VoiceSettings) {
        if (!sessionActive) return
        when (event) {
            is AgyVoiceEvent.Status -> {
                if (event.cascadeId.isNotBlank() && event.cascadeId != lastBoundAgyCascadeId) {
                    lastBoundAgyCascadeId = event.cascadeId
                    scope.launch { onAgyConversationBound(event.cascadeId) }
                }
                when (event.state) {
                    AgyVoiceState.STARTING, AgyVoiceState.RETRYING -> {
                        _state.value = _state.value.copy(
                            phase = VoiceSessionPhase.CONNECTING,
                            statusDetail = event.message.ifBlank {
                                if (event.state == AgyVoiceState.RETRYING) "Retrying..." else "Connecting..."
                            }
                        )
                    }
                    AgyVoiceState.LISTENING -> {
                        liveReady = true
                        _state.value = _state.value.copy(
                            phase = VoiceSessionPhase.LISTENING,
                            outputAmplitude = 0f,
                            statusDetail = "Connected · Listening",
                            error = null
                        )
                    }
                    AgyVoiceState.STOPPING -> scope.launch { stop() }
                    AgyVoiceState.FAILED -> failSession(event.message.ifBlank { "AGY voice session failed." })
                    AgyVoiceState.UNSPECIFIED -> Unit
                }
            }

            is AgyVoiceEvent.OutputAudioChunk -> {
                val outRms = duplexEngine?.writePlayback(event.pcm24k) ?: 0f
                _state.value = _state.value.copy(
                    phase = VoiceSessionPhase.SPEAKING,
                    outputAmplitude = outRms,
                    statusDetail = "Speaking"
                )
            }

            AgyVoiceEvent.ClearAudio -> {
                if (settings.bargeInEnabled) duplexEngine?.flushPlayback()
                _state.value = _state.value.copy(
                    phase = VoiceSessionPhase.LISTENING,
                    outputAmplitude = 0f,
                    statusDetail = "Listening"
                )
            }

            is AgyVoiceEvent.InputTranscript -> {
                _state.value = _state.value.copy(
                    userTranscript = event.text,
                    assistantTranscript = if (!event.interim) "" else _state.value.assistantTranscript
                )
            }

            is AgyVoiceEvent.OutputTranscript -> {
                if (event.seq > 0 && event.seq == lastAgyAssistantSeq) return
                lastAgyAssistantSeq = event.seq
                _state.value = _state.value.copy(assistantTranscript = _state.value.assistantTranscript + event.text)
            }

            is AgyVoiceEvent.Error -> failSession(event.message)
        }
    }

    private fun startCodexNativeSession(settings: VoiceSettings) {
        val transport = resolveCodexTransport()
        if (transport == null) {
            failSession("Codex native realtime requires an active Codex thread.")
            return
        }
        codexTransport = transport
        val audioChannel = Channel<ByteArray>(Channel.UNLIMITED)
        codexAudioChannel = audioChannel
        val engine = startDuplexAudio(captureRate = 24_000, hardwareAec = settings.hardwareAecEnabled) { pcm, _ ->
            audioChannel.trySend(pcm)
        } ?: return

        val ticket = generation
        codexAudioJob = scope.launch(Dispatchers.IO) {
            val batch = java.io.ByteArrayOutputStream(CODEX_AUDIO_BATCH_BYTES * 2)
            for (frame in audioChannel) {
                if (!isActive || generation != ticket) break
                batch.write(frame)
                if (batch.size() >= CODEX_AUDIO_BATCH_BYTES) {
                    val chunk = batch.toByteArray()
                    batch.reset()
                    transport.appendAudio(chunk)
                }
            }
        }
        scope.launch(Dispatchers.IO) {
            val res = transport.start { ev -> if (generation == ticket) handleCodexRealtimeEvent(ev) }
            if (res.isFailure && sessionActive && generation == ticket) {
                failSession(res.exceptionOrNull()?.message ?: "Failed to start Codex realtime.")
            }
        }
        duplexEngine = engine
    }

    private fun handleCodexRealtimeEvent(event: CodexRealtimeEvent) {
        if (!sessionActive) return
        when (event) {
            CodexRealtimeEvent.Started -> {
                liveReady = true
                _state.value = _state.value.copy(
                    phase = VoiceSessionPhase.LISTENING,
                    outputAmplitude = 0f,
                    statusDetail = "Connected · Listening",
                    error = null
                )
            }
            is CodexRealtimeEvent.OutputAudioDelta -> {
                val outRms = duplexEngine?.writePlayback(event.pcm24k) ?: 0f
                _state.value = _state.value.copy(
                    phase = VoiceSessionPhase.SPEAKING,
                    outputAmplitude = outRms,
                    statusDetail = "Speaking"
                )
            }
            is CodexRealtimeEvent.TranscriptDelta -> {
                if (event.role.equals("user", ignoreCase = true)) {
                    _state.value = _state.value.copy(userTranscript = _state.value.userTranscript + event.delta)
                } else {
                    _state.value = _state.value.copy(assistantTranscript = _state.value.assistantTranscript + event.delta)
                }
            }
            is CodexRealtimeEvent.Error -> failSession(event.message)
            is CodexRealtimeEvent.Closed -> scope.launch {
                if (sessionActive) failSession(event.reason ?: "Codex realtime closed.")
            }
        }
    }

    private fun startDuplexAudio(
        captureRate: Int,
        hardwareAec: Boolean,
        onUnmutedFrame: (ByteArray, Float) -> Unit
    ): DuplexAudioEngine? {
        val engine = DuplexAudioEngine(
            context = appContext,
            captureSampleRate = captureRate,
            playbackSampleRate = 24_000,
            hardwareAecEnabled = hardwareAec
        )
        return runCatching {
            engine.start(
                scope = scope,
                enablePlayback = true,
                onCaptureFrame = { pcm, rms ->
                    _state.value = _state.value.copy(inputAmplitude = rms)
                    if (sessionActive && liveReady && duplexEngine === engine && !engine.isMuted()) onUnmutedFrame(pcm, rms)
                },
                onError = { scope.launch { if (duplexEngine === engine) failSession("Audio capture error") } }
            )
            duplexEngine = engine
            engine
        }.getOrElse { err ->
            failSession(err.message ?: "Unable to start duplex audio.")
            null
        }
    }

    private fun failSession(message: String) {
        stop()
        _state.value = _state.value.copy(
            phase = VoiceSessionPhase.ERROR,
            inputAmplitude = 0f,
            outputAmplitude = 0f,
            statusDetail = message,
            error = message
        )
    }

    private companion object {
        // 100 ms of 24 kHz mono PCM16 (4800 bytes) to avoid flooding bridge /rpc with 20 ms frames.
        const val CODEX_AUDIO_BATCH_BYTES = 4_800
        const val MAX_TOOL_RESULT_CHARS = 2_000
    }
}
