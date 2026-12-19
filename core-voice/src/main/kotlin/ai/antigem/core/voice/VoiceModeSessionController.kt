package ai.antigem.core.voice

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Orchestrates full-duplex Voice Mode across five interchangeable engines:
 * - AGENT_CASCADED: local/API/Hub STT -> Agclio coding agent -> streaming sentence-by-sentence TTS
 * - AGY_NATIVE: Antigravity Hub native `jetski-voice-proto` WebSocket (16kHz-in / 24kHz-out)
 * - CODEX_NATIVE: Codex CLI experimental `thread/realtime` WebSocket bridge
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
    },
    transcribeViaAgyHub: (suspend (wavBytes: ByteArray, language: String) -> Result<String>)? = null,
    private val resolveAutoSttConfig: ((autoStopOnSilence: Boolean) -> DictationRequestConfig)? = null,
    private val resolveFallbackSttConfig: ((autoStopOnSilence: Boolean) -> DictationRequestConfig)? = null,
    private val resolveAutoTtsConfig: ((VoiceSettings) -> TtsRequestConfig)? = null,
    private val canFallbackToCascaded: () -> Boolean = { true }
) {
    private val appContext = context.applicationContext
    private val dictationController = VoiceDictationController(
        context = appContext,
        scope = scope,
        resolveClaudeAccessToken = resolveClaudeAccessToken,
        transcribeViaAgyHub = transcribeViaAgyHub,
        resolveAutoConfig = resolveAutoSttConfig,
        resolveFallbackConfig = resolveFallbackSttConfig
    )
    private val readAloudController = VoiceReadAloudController(appContext, scope, resolveAutoTtsConfig)
    private val realtimeClient = OpenAiRealtimeClient()
    private val geminiLiveClient = GeminiLiveClient()
    private val agyVoiceClient = AgyVoiceClient()
    private var agyPrepareJob: Job? = null
    private var codexTransport: CodexRealtimeTransport? = null
    private var codexAudioChannel: Channel<ByteArray>? = null
    private var codexAudioJob: Job? = null

    private val _state = MutableStateFlow(VoiceSessionState())
    val state: StateFlow<VoiceSessionState> = _state.asStateFlow()

    private val engineLock = Any()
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
    private var reconnectAttempts = 0
    private var reconnectJob: Job? = null
    private var pendingTranscript: String? = null
    private var awaitingAnswer = false
    private var lastBoundAgyCascadeId: String? = null
    private var lastAgyAssistantSeq: Int = -1

    private fun zh(): Boolean = java.util.Locale.getDefault().language == "zh"

    private fun voiceNameFor(engine: VoiceModeEngine, settings: VoiceSettings): String = when (engine) {
        VoiceModeEngine.AGY_NATIVE -> AgyVoiceClient.sanitizeVoiceName(settings.agyVoiceName)
        VoiceModeEngine.GEMINI_LIVE -> settings.geminiLiveVoice.ifBlank { "Puck" }
        VoiceModeEngine.OPENAI_REALTIME -> settings.realtimeVoice.ifBlank { "marin" }
        VoiceModeEngine.AGENT_CASCADED -> settings.ttsVoice.ifBlank { "marin" }
        VoiceModeEngine.CODEX_NATIVE -> ""
        VoiceModeEngine.AUTO -> ""
    }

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
            statusDetail = if (zh()) "正在连接…" else "Connecting...",
            isReconnecting = false,
            activeVoiceName = voiceNameFor(resolvedEngine, settings)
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
        }.onFailure { err ->
            failSession(
                err.message?.takeIf { it.isNotBlank() }
                    ?: if (zh()) "语音启动失败，请检查服务端点与设备设置。"
                    else "Voice startup failed. Check the endpoint and device settings."
            )
        }
    }

    fun updateVoice(voiceName: String) {
        val clean = voiceName.trim()
        if (clean.isEmpty()) return
        val targetEngine = activeEngine
        VoicePreferences.update(appContext) { current ->
            when (targetEngine) {
                VoiceModeEngine.AGY_NATIVE -> current.copy(agyVoiceName = AgyVoiceClient.sanitizeVoiceName(clean))
                VoiceModeEngine.GEMINI_LIVE -> current.copy(geminiLiveVoice = clean)
                VoiceModeEngine.OPENAI_REALTIME -> current.copy(realtimeVoice = clean)
                VoiceModeEngine.AGENT_CASCADED -> current.copy(ttsVoice = clean)
                VoiceModeEngine.CODEX_NATIVE,
                VoiceModeEngine.AUTO -> current
            }
        }
        val updated = VoicePreferences.settings.value
        activeSettings = updated
        _state.value = _state.value.copy(activeVoiceName = voiceNameFor(targetEngine, updated))

        if (sessionActive && (
                targetEngine == VoiceModeEngine.AGY_NATIVE ||
                    targetEngine == VoiceModeEngine.GEMINI_LIVE ||
                    targetEngine == VoiceModeEngine.OPENAI_REALTIME
                )
        ) {
            start()
        }
    }

    fun stop() {
        reconnectJob?.cancel()
        reconnectJob = null
        reconnectAttempts = 0
        val engineToStop: DuplexAudioEngine?
        synchronized(engineLock) {
            generation++
            sessionActive = false
            liveReady = false
            engineToStop = duplexEngine
            duplexEngine = null
        }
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
        agyPrepareJob?.cancel()
        agyPrepareJob = null
        agyVoiceClient.disconnect()
        codexAudioJob?.cancel()
        codexAudioJob = null
        codexAudioChannel?.close()
        codexAudioChannel = null
        val prevCodex = codexTransport
        codexTransport = null
        if (prevCodex != null) scope.launch(Dispatchers.IO) { runCatching { prevCodex.stop() } }
        engineToStop?.stop()

        _state.value = VoiceSessionState(
            phase = VoiceSessionPhase.IDLE,
            engine = activeEngine,
            activeVoiceName = voiceNameFor(activeEngine, activeSettings)
        )
    }

    fun toggleMute() {
        if (!sessionActive) return
        val nextMuted = !_state.value.isMuted
        _state.value = _state.value.copy(
            isMuted = nextMuted,
            inputAmplitude = if (nextMuted) 0f else _state.value.inputAmplitude
        )
        synchronized(engineLock) { duplexEngine }?.setMuted(nextMuted)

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
                    statusDetail = if (zh()) "已打断" else "Interrupted"
                )
                beginCascadedListening(activeSettings)
            }

            VoiceModeEngine.OPENAI_REALTIME -> {
                synchronized(engineLock) { duplexEngine }?.flushPlayback()
                realtimeClient.cancelResponse()
                _state.value = _state.value.copy(
                    phase = VoiceSessionPhase.LISTENING,
                    outputAmplitude = 0f,
                    statusDetail = if (zh()) "正在聆听" else "Listening"
                )
            }

            VoiceModeEngine.AGY_NATIVE,
            VoiceModeEngine.CODEX_NATIVE,
            VoiceModeEngine.GEMINI_LIVE -> {
                synchronized(engineLock) { duplexEngine }?.flushPlayback()
                _state.value = _state.value.copy(
                    phase = VoiceSessionPhase.LISTENING,
                    outputAmplitude = 0f,
                    statusDetail = if (zh()) "正在聆听" else "Listening"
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
                    if (dState.needsVoiceModelSetup) {
                        _state.value = _state.value.copy(
                            phase = VoiceSessionPhase.ERROR,
                            error = null,
                            needsVoiceModelSetup = true,
                            inputAmplitude = 0f,
                            outputAmplitude = 0f,
                            statusDetail = null
                        )
                        return@collect
                    }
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
            statusDetail = if (zh()) "正在聆听" else "Listening",
            error = null,
            needsVoiceModelSetup = false
        )
        val config = if (settings.voiceModeSttProvider == SttProviderKind.AUTO) {
            resolveAutoSttConfig?.invoke(settings.autoSendOnSilence) ?: DictationRequestConfig(
                provider = SttProviderKind.SYSTEM_OFFLINE,
                baseUrl = settings.voiceModeSttBaseUrl,
                model = settings.voiceModeSttModel,
                apiKeySlot = VoiceCredentialSlot.VOICE_MODE_STT,
                language = settings.dictationLanguage,
                promptHint = settings.dictationPromptHint,
                hardwareAecEnabled = settings.hardwareAecEnabled,
                autoStopOnSilence = settings.autoSendOnSilence,
                allowAutoFallback = true
            )
        } else {
            DictationRequestConfig(
                provider = settings.voiceModeSttProvider,
                baseUrl = settings.voiceModeSttBaseUrl,
                model = settings.voiceModeSttModel,
                apiKeySlot = VoiceCredentialSlot.VOICE_MODE_STT,
                language = settings.dictationLanguage,
                promptHint = settings.dictationPromptHint,
                hardwareAecEnabled = settings.hardwareAecEnabled,
                autoStopOnSilence = settings.autoSendOnSilence
            )
        }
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
                if (err.contains("No speech", ignoreCase = true) ||
                    err.contains("timed out", ignoreCase = true) ||
                    err.contains("未检测到语音") ||
                    err.contains("超时")
                ) {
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
                    failSession(if (zh()) "朗读失败。" else "Read-aloud failed.")
                    break
                }
                _state.value = _state.value.copy(outputAmplitude = 0f)
            }
        }
    }

    private fun startOpenAiRealtimeSession(settings: VoiceSettings) {
        val apiKey = VoicePreferences.getApiKey(appContext, VoiceCredentialSlot.OPENAI_REALTIME)
        if (apiKey.isBlank()) {
            failSession(
                if (zh()) "未配置 OpenAI Realtime API Key。"
                else "OpenAI Realtime API key is not configured."
            )
            return
        }
        val ticket = generation
        startDuplexAudio(ticket = ticket, captureRate = 24_000, hardwareAec = settings.hardwareAecEnabled) { pcm, _ ->
            realtimeClient.sendAudioPcm24k(pcm)
        } ?: return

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
            onClosed = { reason ->
                scope.launch {
                    if (sessionActive && generation == ticket) {
                        val msg = reason ?: if (zh()) "语音连接已断开。" else "Voice connection closed."
                        if (!scheduleReconnectIfAllowed(VoiceModeEngine.OPENAI_REALTIME, settings, ticket, msg)) {
                            failSession(msg)
                        }
                    }
                }
            }
        )
    }

    private fun handleRealtimeEvent(event: RealtimeServerEvent, settings: VoiceSettings, ticket: Long) {
        if (!sessionActive) return
        when (event) {
            RealtimeServerEvent.SessionReady -> {
                liveReady = true
                reconnectAttempts = 0
                _state.value = _state.value.copy(
                    phase = VoiceSessionPhase.LISTENING,
                    isReconnecting = false,
                    error = null,
                    statusDetail = if (zh()) "已连接 · 聆听中" else "Connected · Listening"
                )
            }

            RealtimeServerEvent.SpeechStarted -> {
                if (settings.bargeInEnabled) synchronized(engineLock) { duplexEngine }?.flushPlayback()
                _state.value = _state.value.copy(
                    phase = VoiceSessionPhase.LISTENING,
                    outputAmplitude = 0f,
                    assistantTranscript = "",
                    statusDetail = if (zh()) "正在聆听" else "Listening"
                )
            }

            RealtimeServerEvent.SpeechStopped ->
                _state.value = _state.value.copy(
                    phase = VoiceSessionPhase.THINKING,
                    statusDetail = if (zh()) "思考中…" else "Thinking..."
                )

            is RealtimeServerEvent.InputTranscriptCompleted ->
                _state.value = _state.value.copy(userTranscript = event.transcript)

            is RealtimeServerEvent.OutputAudioDelta -> {
                val outRms = synchronized(engineLock) { duplexEngine }?.writePlayback(event.pcm24k) ?: 0f
                _state.value = _state.value.copy(
                    phase = VoiceSessionPhase.SPEAKING,
                    outputAmplitude = outRms,
                    statusDetail = if (zh()) "正在说话" else "Speaking"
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
                    statusDetail = if (zh()) "正在聆听" else "Listening"
                )

            is RealtimeServerEvent.Error -> {
                if (isPermanentReconnectError(event.message) ||
                    !scheduleReconnectIfAllowed(VoiceModeEngine.OPENAI_REALTIME, settings, ticket, event.message)
                ) {
                    failSession(event.message)
                }
            }
        }
    }

    private fun startGeminiLiveSession(settings: VoiceSettings) {
        val apiKey = VoicePreferences.getApiKey(appContext, VoiceCredentialSlot.GEMINI_LIVE)
        if (apiKey.isBlank()) {
            failSession(
                if (zh()) "未配置 Gemini Live API Key。"
                else "Gemini Live API key is not configured."
            )
            return
        }
        val ticket = generation
        startDuplexAudio(ticket = ticket, captureRate = 16_000, hardwareAec = settings.hardwareAecEnabled) { pcm, _ ->
            geminiLiveClient.sendAudioPcm16k(pcm)
        } ?: return

        val bridgeEnabled = settings.liveAgentBridgeEnabled && onExecuteAgentTask != null
        geminiLiveClient.connect(
            apiKey = apiKey,
            model = settings.geminiLiveModel,
            voiceName = settings.geminiLiveVoice,
            systemPrompt = buildTalkerSystemPrompt(settings.systemPrompt, bridgeEnabled),
            bargeInEnabled = settings.bargeInEnabled,
            enableAgentBridge = bridgeEnabled,
            onEvent = { event -> if (generation == ticket) handleGeminiLiveEvent(event, settings, ticket) },
            onClosed = { reason ->
                scope.launch {
                    if (sessionActive && generation == ticket) {
                        val msg = reason ?: if (zh()) "语音连接已断开。" else "Voice connection closed."
                        if (!scheduleReconnectIfAllowed(VoiceModeEngine.GEMINI_LIVE, settings, ticket, msg)) {
                            failSession(msg)
                        }
                    }
                }
            }
        )
    }

    private fun handleGeminiLiveEvent(event: GeminiLiveEvent, settings: VoiceSettings, ticket: Long) {
        if (!sessionActive) return
        when (event) {
            GeminiLiveEvent.SetupComplete -> {
                liveReady = true
                reconnectAttempts = 0
                _state.value = _state.value.copy(
                    phase = VoiceSessionPhase.LISTENING,
                    isReconnecting = false,
                    error = null,
                    statusDetail = if (zh()) "已连接 · 聆听中" else "Connected · Listening"
                )
            }

            GeminiLiveEvent.Interrupted -> {
                synchronized(engineLock) { duplexEngine }?.flushPlayback()
                _state.value = _state.value.copy(
                    phase = VoiceSessionPhase.INTERRUPTED,
                    outputAmplitude = 0f,
                    statusDetail = if (zh()) "已打断" else "Interrupted"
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
                val outRms = synchronized(engineLock) { duplexEngine }?.writePlayback(event.pcm24k) ?: 0f
                _state.value = _state.value.copy(
                    phase = VoiceSessionPhase.SPEAKING,
                    outputAmplitude = outRms,
                    statusDetail = if (zh()) "正在说话" else "Speaking"
                )
            }

            GeminiLiveEvent.TurnComplete ->
                _state.value = _state.value.copy(
                    phase = VoiceSessionPhase.LISTENING,
                    outputAmplitude = 0f,
                    statusDetail = if (zh()) "正在聆听" else "Listening"
                )

            is GeminiLiveEvent.Error -> {
                if (isPermanentReconnectError(event.message) ||
                    !scheduleReconnectIfAllowed(VoiceModeEngine.GEMINI_LIVE, settings, ticket, event.message)
                ) {
                    failSession(event.message)
                }
            }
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
        _state.value = _state.value.copy(
            phase = VoiceSessionPhase.THINKING,
            statusDetail = if (zh()) "正在执行 Agent 任务…" else "Running agent task..."
        )
        scope.launch(Dispatchers.IO) {
            val raw = runCatching { executor(clean) }
                .getOrElse { err -> "Task failed: ${err.message ?: "unknown error"}" }
            if (sessionActive && generation == ticket) {
                respond(raw.trim().ifEmpty { "Task completed with no text reply." }.take(MAX_TOOL_RESULT_CHARS))
            }
        }
    }

    private fun fallbackToCascadedIfAllowed(settings: VoiceSettings, ticket: Long, reasonNote: String): Boolean {
        if (!sessionActive || generation != ticket) return false
        if (settings.voiceModeEngine != VoiceModeEngine.AUTO || !canFallbackToCascaded()) return false
        activeEngine = VoiceModeEngine.AGENT_CASCADED
        _state.value = _state.value.copy(
            phase = VoiceSessionPhase.CONNECTING,
            engine = VoiceModeEngine.AGENT_CASCADED,
            manualSend = !settings.autoSendOnSilence,
            statusDetail = reasonNote,
            error = null,
            isReconnecting = false,
            activeVoiceName = voiceNameFor(VoiceModeEngine.AGENT_CASCADED, settings)
        )
        startCascadedSession(settings)
        return true
    }

    private fun startAgyNativeSession(settings: VoiceSettings) {
        val ticket = generation
        val preparer = prepareAgyVoiceTarget
        if (preparer != null) {
            agyPrepareJob = scope.launch(Dispatchers.IO) {
                val target = preparer().getOrElse { err ->
                    if (sessionActive && generation == ticket) {
                        val kind = AgyVoiceClient.classifyFailure(
                            rawMessage = err.message.orEmpty(),
                            throwable = err
                        )
                        if (kind == AgyVoiceFailureReason.CLOUD_CHAT_UNSUPPORTED &&
                            fallbackToCascadedIfAllowed(settings, ticket, "云端对话已自动切换为级联语音")
                        ) {
                            return@launch
                        }
                        val msg = AgyVoiceClient.formatFailureMessage(
                            reason = kind,
                            rawMessage = err.message.orEmpty(),
                            throwable = err
                        )
                        failSession(msg)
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
        scope.launch(Dispatchers.IO) {
            if (sessionActive && generation == ticket) {
                connectAgyVoiceTarget(target, settings, ticket)
            }
        }
    }

    private suspend fun connectAgyVoiceTarget(target: AgyVoiceTarget, settings: VoiceSettings, ticket: Long) {
        if (target.hubUrl.isBlank()) {
            failSession("AGY native voice requires an active AGY Hub chat.")
            return
        }
        if (target.conversationId.isBlank()) {
            failSession("Open or create an AGY chat before starting native voice.")
            return
        }
        val normalizedTarget = target.copy(
            voiceName = AgyVoiceClient.sanitizeVoiceName(settings.agyVoiceName.ifBlank { target.voiceName }),
            acceptLanguage = target.acceptLanguage.ifBlank {
                AgyVoiceClient.buildAcceptLanguage(settings.dictationLanguage)
            }
        )
        _state.value = _state.value.copy(
            phase = VoiceSessionPhase.CONNECTING,
            statusDetail = "Checking AGY Hub voice service…"
        )
        if (!normalizedTarget.isCurrent()) {
            failSession("The original AGY voice connection is no longer active.")
            return
        }
        val audioDeferred = scope.async(Dispatchers.IO) {
            startDuplexAudio(
                ticket = ticket,
                captureRate = AgyVoiceClient.DEFAULT_SAMPLE_RATE,
                hardwareAec = settings.hardwareAecEnabled
            ) { pcm, _ ->
                agyVoiceClient.sendAudioPcm(pcm)
            }
        }
        suspend fun abortAudioSetup() {
            val startedEngine = if (audioDeferred.isCompleted && !audioDeferred.isCancelled) {
                runCatching { audioDeferred.await() }.getOrNull()
            } else {
                audioDeferred.cancel()
                null
            }
            if (startedEngine != null) {
                synchronized(engineLock) { if (duplexEngine === startedEngine) duplexEngine = null }
                startedEngine.stop()
            }
        }
        val health = agyVoiceClient.checkHealth(normalizedTarget)
        if (!sessionActive || generation != ticket) {
            abortAudioSetup()
            return
        }
        if (!normalizedTarget.isCurrent()) {
            abortAudioSetup()
            failSession("The original AGY voice connection is no longer active.")
            return
        }
        when (health) {
            AgyVoiceHealth.Ready -> Unit
            AgyVoiceHealth.Missing -> {
                abortAudioSetup()
                if (!sessionActive || generation != ticket) return
                if (fallbackToCascadedIfAllowed(settings, ticket, "AGY Hub 未开启原生语音，已自动切换为级联语音")) return
                failSession(AgyVoiceClient.formatFailureMessage(AgyVoiceFailureReason.HUB_VOICE_UNAVAILABLE))
                return
            }
            is AgyVoiceHealth.Unreachable -> {
                abortAudioSetup()
                if (!sessionActive || generation != ticket) return
                failSession(
                    AgyVoiceClient.formatFailureMessage(
                        reason = AgyVoiceFailureReason.NETWORK_OR_PROXY,
                        rawMessage = health.message
                    )
                )
                return
            }
            is AgyVoiceHealth.Busy -> {
                abortAudioSetup()
                if (!sessionActive || generation != ticket) return
                failSession(
                    AgyVoiceClient.formatFailureMessage(
                        reason = AgyVoiceFailureReason.SERVER_UNAVAILABLE,
                        httpCode = health.httpCode
                    )
                )
                return
            }
        }
        if (!sessionActive || generation != ticket) {
            abortAudioSetup()
            return
        }

        val engine = audioDeferred.await() ?: return

        if (!sessionActive || generation != ticket) {
            synchronized(engineLock) { if (duplexEngine === engine) duplexEngine = null }
            engine.stop()
            return
        }
        if (!normalizedTarget.isCurrent()) {
            synchronized(engineLock) { if (duplexEngine === engine) duplexEngine = null }
            engine.stop()
            failSession("The original AGY voice connection is no longer active.")
            return
        }
        agyVoiceClient.connect(
            target = normalizedTarget,
            sampleRate = AgyVoiceClient.DEFAULT_SAMPLE_RATE,
            onOpen = {
                if (sessionActive && generation == ticket) {
                    // Stream mic frames immediately after WebSocket open (matches AntiGem AgyVoiceCall).
                    liveReady = true
                }
            },
            onEvent = { event -> if (generation == ticket) handleAgyVoiceEvent(event, settings, ticket) },
            onClosed = { reason ->
                scope.launch {
                    if (sessionActive && generation == ticket) {
                        val msg = reason ?: if (zh()) "AGY 语音连接已断开。" else "AGY voice connection closed."
                        if (!scheduleReconnectIfAllowed(VoiceModeEngine.AGY_NATIVE, settings, ticket, msg)) {
                            failSession(msg)
                        }
                    }
                }
            }
        )
    }

    private fun handleAgyVoiceEvent(event: AgyVoiceEvent, settings: VoiceSettings, ticket: Long) {
        if (!sessionActive) return
        when (event) {
            is AgyVoiceEvent.Status -> {
                if (event.cascadeId.isNotBlank() && event.cascadeId != lastBoundAgyCascadeId) {
                    lastBoundAgyCascadeId = event.cascadeId
                    scope.launch { onAgyConversationBound(event.cascadeId) }
                }
                when (event.state) {
                    AgyVoiceState.STARTING -> {
                        _state.value = _state.value.copy(
                            phase = VoiceSessionPhase.CONNECTING,
                            statusDetail = event.message.ifBlank { if (zh()) "正在连接…" else "Connecting..." }
                        )
                    }
                    AgyVoiceState.RETRYING -> {
                        if (event.failureKind.isPermanent) {
                            failSession(event.userFacingError())
                        } else {
                            val retryLabel = if (event.attempt > 0 && event.maxAttempts > 0) {
                                if (zh()) "正在重连 (${event.attempt}/${event.maxAttempts})…"
                                else "Reconnecting (${event.attempt}/${event.maxAttempts})…"
                            } else {
                                if (zh()) "正在重连…" else "Reconnecting…"
                            }
                            _state.value = _state.value.copy(
                                phase = VoiceSessionPhase.CONNECTING,
                                isReconnecting = true,
                                statusDetail = event.message.ifBlank { retryLabel }
                            )
                        }
                    }
                    AgyVoiceState.LISTENING -> {
                        liveReady = true
                        reconnectAttempts = 0
                        _state.value = _state.value.copy(
                            phase = VoiceSessionPhase.LISTENING,
                            outputAmplitude = 0f,
                            isReconnecting = false,
                            statusDetail = if (zh()) "已连接 · 聆听中" else "Connected · Listening",
                            error = null
                        )
                    }
                    AgyVoiceState.STOPPING -> scope.launch { stop() }
                    AgyVoiceState.FAILED -> {
                        val msg = event.userFacingError()
                        if (event.failureKind.isPermanent ||
                            !scheduleReconnectIfAllowed(VoiceModeEngine.AGY_NATIVE, settings, ticket, msg)
                        ) {
                            failSession(msg)
                        }
                    }
                    AgyVoiceState.UNSPECIFIED -> Unit
                }
            }

            is AgyVoiceEvent.OutputAudioChunk -> {
                val outRms = synchronized(engineLock) { duplexEngine }?.writePlayback(event.pcm24k) ?: 0f
                _state.value = _state.value.copy(
                    phase = VoiceSessionPhase.SPEAKING,
                    outputAmplitude = outRms,
                    statusDetail = if (zh()) "正在说话" else "Speaking"
                )
            }

            AgyVoiceEvent.ClearAudio -> {
                if (settings.bargeInEnabled) synchronized(engineLock) { duplexEngine }?.flushPlayback()
                _state.value = _state.value.copy(
                    phase = VoiceSessionPhase.LISTENING,
                    outputAmplitude = 0f,
                    statusDetail = if (zh()) "正在聆听" else "Listening"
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

            is AgyVoiceEvent.Error -> {
                if (isPermanentReconnectError(event.message) ||
                    !scheduleReconnectIfAllowed(VoiceModeEngine.AGY_NATIVE, settings, ticket, event.message)
                ) {
                    failSession(event.message)
                }
            }
        }
    }

    private fun cleanupCodexTransportResources() {
        codexAudioJob?.cancel()
        codexAudioJob = null
        codexAudioChannel?.close()
        codexAudioChannel = null
        val transport = codexTransport
        codexTransport = null
        if (transport != null) {
            scope.launch(Dispatchers.IO) { runCatching { transport.stop() } }
        }
        val engine = synchronized(engineLock) { duplexEngine.also { duplexEngine = null } }
        engine?.stop()
    }

    private fun startCodexNativeSession(settings: VoiceSettings) {
        val ticket = generation
        val transport = resolveCodexTransport()
        if (transport == null) {
            if (fallbackToCascadedIfAllowed(settings, ticket, "Codex 已自动切换为级联语音")) return
            failSession("Codex native realtime requires an active Codex thread.")
            return
        }
        codexTransport = transport
        scope.launch(Dispatchers.IO) {
            val res = transport.start { ev -> if (generation == ticket) handleCodexRealtimeEvent(ev, settings, ticket) }
            if (!sessionActive || generation != ticket) {
                runCatching { transport.stop() }
                return@launch
            }
            if (res.isFailure) {
                cleanupCodexTransportResources()
                if (fallbackToCascadedIfAllowed(settings, ticket, "Codex 原生实时语音暂不可用，已自动切换为级联语音")) {
                    return@launch
                }
                failSession(res.exceptionOrNull()?.message ?: "Failed to start Codex realtime.")
                return@launch
            }
            val audioChannel = Channel<ByteArray>(Channel.UNLIMITED)
            codexAudioChannel = audioChannel
            val engine = startDuplexAudio(ticket = ticket, captureRate = 24_000, hardwareAec = settings.hardwareAecEnabled) { pcm, _ ->
                audioChannel.trySend(pcm)
            } ?: return@launch
            if (!sessionActive || generation != ticket) {
                engine.stop()
                return@launch
            }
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
        }
    }

    private fun handleCodexRealtimeEvent(event: CodexRealtimeEvent, settings: VoiceSettings, ticket: Long) {
        if (!sessionActive || generation != ticket) return
        when (event) {
            CodexRealtimeEvent.Started -> {
                liveReady = true
                _state.value = _state.value.copy(
                    phase = VoiceSessionPhase.LISTENING,
                    outputAmplitude = 0f,
                    isReconnecting = false,
                    statusDetail = if (zh()) "已连接 · 聆听中" else "Connected · Listening",
                    error = null
                )
            }
            is CodexRealtimeEvent.OutputAudioDelta -> {
                val outRms = synchronized(engineLock) { duplexEngine }?.writePlayback(event.pcm24k) ?: 0f
                _state.value = _state.value.copy(
                    phase = VoiceSessionPhase.SPEAKING,
                    outputAmplitude = outRms,
                    statusDetail = if (zh()) "正在说话" else "Speaking"
                )
            }
            is CodexRealtimeEvent.TranscriptDelta -> {
                if (event.role.equals("user", ignoreCase = true)) {
                    _state.value = _state.value.copy(userTranscript = _state.value.userTranscript + event.delta)
                } else {
                    _state.value = _state.value.copy(assistantTranscript = _state.value.assistantTranscript + event.delta)
                }
            }
            is CodexRealtimeEvent.Error -> {
                if (!liveReady) {
                    cleanupCodexTransportResources()
                    if (fallbackToCascadedIfAllowed(settings, ticket, "Codex 原生实时语音暂不可用，已自动切换为级联语音")) {
                        return
                    }
                }
                failSession(event.message)
            }
            is CodexRealtimeEvent.Closed -> scope.launch {
                if (!sessionActive || generation != ticket) return@launch
                if (!liveReady) {
                    cleanupCodexTransportResources()
                    if (fallbackToCascadedIfAllowed(settings, ticket, "Codex 原生实时语音连接中断，已自动切换为级联语音")) {
                        return@launch
                    }
                }
                failSession(event.reason ?: "Codex realtime closed.")
            }
        }
    }

    private fun isPermanentReconnectError(message: String): Boolean {
        val lower = message.lowercase()
        return lower.contains("401") ||
            lower.contains("403") ||
            lower.contains("unauthorized") ||
            lower.contains("forbidden") ||
            lower.contains("invalid api key") ||
            lower.contains("api key") ||
            lower.contains("auth") ||
            lower.contains("quota") ||
            lower.contains("billing") ||
            lower.contains("insufficient_quota")
    }

    private fun scheduleReconnectIfAllowed(
        engine: VoiceModeEngine,
        settings: VoiceSettings,
        ticket: Long,
        reason: String
    ): Boolean {
        if (!sessionActive || generation != ticket) return false
        if (engine != VoiceModeEngine.AGY_NATIVE &&
            engine != VoiceModeEngine.GEMINI_LIVE &&
            engine != VoiceModeEngine.OPENAI_REALTIME
        ) {
            return false
        }
        if (isPermanentReconnectError(reason)) return false
        if (reconnectAttempts >= MAX_RECONNECT_ATTEMPTS) return false

        val attempt = reconnectAttempts + 1
        reconnectAttempts = attempt
        val delayMs = RECONNECT_DELAYS_MS[(attempt - 1).coerceIn(0, RECONNECT_DELAYS_MS.lastIndex)]

        val engineToStop: DuplexAudioEngine?
        val nextTicket: Long
        synchronized(engineLock) {
            generation++
            nextTicket = generation
            liveReady = false
            engineToStop = duplexEngine
            duplexEngine = null
        }

        realtimeClient.disconnect()
        geminiLiveClient.disconnect()
        agyPrepareJob?.cancel()
        agyPrepareJob = null
        agyVoiceClient.disconnect()
        engineToStop?.stop()

        _state.value = _state.value.copy(
            phase = VoiceSessionPhase.CONNECTING,
            isReconnecting = true,
            inputAmplitude = 0f,
            outputAmplitude = 0f,
            error = null,
            statusDetail = if (zh()) "网络波动，正在重连 ($attempt/$MAX_RECONNECT_ATTEMPTS)…"
            else "Network hiccup, reconnecting ($attempt/$MAX_RECONNECT_ATTEMPTS)…"
        )

        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            delay(delayMs)
            if (!sessionActive || generation != nextTicket) return@launch
            runCatching {
                when (engine) {
                    VoiceModeEngine.AGY_NATIVE -> startAgyNativeSession(settings)
                    VoiceModeEngine.GEMINI_LIVE -> startGeminiLiveSession(settings)
                    VoiceModeEngine.OPENAI_REALTIME -> startOpenAiRealtimeSession(settings)
                    else -> Unit
                }
            }.onFailure { err ->
                if (sessionActive && generation == nextTicket) {
                    failSession(
                        err.message?.takeIf { it.isNotBlank() }
                            ?: if (zh()) "重连失败。" else "Reconnect failed."
                    )
                }
            }
        }
        return true
    }

    private fun startDuplexAudio(
        ticket: Long, captureRate: Int, hardwareAec: Boolean, onUnmutedFrame: (ByteArray, Float) -> Unit
    ): DuplexAudioEngine? {
        if (!sessionActive || generation != ticket) return null
        val engine = DuplexAudioEngine(appContext, captureRate, 24_000, hardwareAec, automaticGainControlEnabled = false)
        return runCatching {
            engine.start(
                scope = scope, enablePlayback = true,
                onCaptureFrame = { pcm, rms ->
                    _state.value = _state.value.copy(inputAmplitude = rms)
                    val isCurrent = synchronized(engineLock) { duplexEngine === engine }
                    if (sessionActive && liveReady && isCurrent && !engine.isMuted()) onUnmutedFrame(pcm, rms)
                },
                onError = { err ->
                    scope.launch {
                        if (synchronized(engineLock) { duplexEngine === engine }) {
                            failSession(err.message ?: if (zh()) "音频采集出错。" else "Audio capture error")
                        }
                    }
                },
                onFocusPaused = { paused ->
                    scope.launch {
                        if (sessionActive && synchronized(engineLock) { duplexEngine === engine }) {
                            _state.value = _state.value.copy(
                                inputAmplitude = if (paused) 0f else _state.value.inputAmplitude,
                                outputAmplitude = if (paused) 0f else _state.value.outputAmplitude,
                                statusDetail = if (paused) {
                                    if (zh()) "音频焦点暂时中断，已暂停…" else "Audio focus paused..."
                                } else {
                                    if (zh()) "已恢复 · 聆听中" else "Resumed · Listening"
                                }
                            )
                        }
                    }
                }
            )
            val bound = synchronized(engineLock) {
                if (sessionActive && generation == ticket) { duplexEngine = engine; true } else false
            }
            if (!bound) { engine.stop(); return null }
            engine
        }.getOrElse { err ->
            engine.stop()
            failSession(err.message ?: if (zh()) "无法启动双工音频。" else "Unable to start duplex audio.")
            null
        }
    }

    private fun failSession(message: String) {
        stop()
        _state.value = _state.value.copy(
            phase = VoiceSessionPhase.ERROR, inputAmplitude = 0f, outputAmplitude = 0f,
            statusDetail = message, error = message, isReconnecting = false
        )
    }

    private companion object {
        // 100 ms of 24 kHz mono PCM16 (4800 bytes) to avoid flooding bridge /rpc with 20 ms frames.
        const val CODEX_AUDIO_BATCH_BYTES = 4_800
        const val MAX_TOOL_RESULT_CHARS = 2_000
        const val MAX_RECONNECT_ATTEMPTS = 3
        val RECONNECT_DELAYS_MS = longArrayOf(1_200L, 2_500L, 5_000L)
    }
}
