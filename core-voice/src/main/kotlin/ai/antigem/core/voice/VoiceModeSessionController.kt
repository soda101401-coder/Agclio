package ai.antigem.core.voice

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.CancellationException
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Orchestrates full-duplex Voice Mode across five interchangeable engines:
 * - AGENT_CASCADED: local/API/Hub STT -> Agclio coding agent -> streaming sentence-by-sentence TTS
 * - AGY_NATIVE: Antigravity Hub native `jetski-voice-proto` WebSocket (16kHz-in / 24kHz-out)
 * - CODEX_NATIVE: Codex CLI experimental `thread/realtime` WebSocket bridge
 * - OPENAI_REALTIME: GA OpenAI Realtime 24kHz PCM WebSocket with server_vad barge-in
 * - GEMINI_LIVE: Gemini Live BidiGenerateContent 16kHz-in / 24kHz-out WebSocket
 */
data class CascadedCallSummarySnapshot(
    val durationMs: Long,
    val lastUserTranscript: String,
    val lastAssistantTranscript: String,
    val activeVoiceName: String,
)

class VoiceModeSessionController(
    private val context: Context,
    internal val scope: CoroutineScope,
    private val onDispatchAgentPrompt: (String, String?) -> Boolean,
    private val onInterruptAgent: () -> Unit,
    private val resolveAutoEngine: () -> VoiceModeEngine = { VoiceModeEngine.AGENT_CASCADED },
    internal val resolveAgyVoiceTarget: () -> AgyVoiceTarget? = { null },
    internal val prepareAgyVoiceTarget: (suspend () -> Result<AgyVoiceTarget>)? = null,
    internal val onAgyConversationBound: (String) -> Unit = {},
    private val prepareCodexTransport: suspend () -> Result<CodexRealtimeTransport> = {
        Result.failure(IllegalStateException("Codex native realtime requires an active Codex thread."))
    },
    private val onExecuteAgentTask: (suspend (String) -> String)? = null,
    resolveClaudeAccessToken: suspend () -> Result<ClaudeVoiceAccess> = {
        Result.failure(IllegalStateException("Claude Code OAuth is not configured."))
    },
    transcribeViaAgyHub: (suspend (wavBytes: ByteArray, language: String) -> Result<String>)? = null,
    private val resolveAutoSttConfig: ((autoStopOnSilence: Boolean) -> DictationRequestConfig)? = null,
    private val resolveFallbackSttConfig: ((autoStopOnSilence: Boolean) -> DictationRequestConfig)? = null,
    private val resolveAutoTtsConfig: ((VoiceSettings) -> TtsRequestConfig)? = null,
    private val canFallbackToCascaded: () -> Boolean = { true },
    private val onCascadedCallEnded: ((CascadedCallSummarySnapshot) -> Unit)? = null,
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
    internal val agyVoiceClient = AgyVoiceClient()
    internal var agyPrepareJob: Job? = null
    private var codexJob: Job? = null
    private var codexPlaybackJob: Job? = null

    internal val _state = MutableStateFlow(VoiceSessionState())
    val state: StateFlow<VoiceSessionState> = _state.asStateFlow()

    internal val _inputAmplitude = MutableStateFlow(0f)
    val inputAmplitudeFlow: StateFlow<Float> = _inputAmplitude.asStateFlow()

    internal val _outputAmplitude = MutableStateFlow(0f)
    val outputAmplitudeFlow: StateFlow<Float> = _outputAmplitude.asStateFlow()

    private val streamingTextMutex = Mutex()

    private data class CascadedSentence(val turnGen: Long, val text: String)

    internal val engineLock = Any()
    internal var duplexEngine: DuplexAudioEngine? = null
    private var sentenceChannel: Channel<CascadedSentence>? = null
    private var playbackChannel: Channel<CascadedPlaybackItem>? = null
    private var ttsSynthesizerJob: Job? = null
    private var ttsPlayerJob: Job? = null
    private var cascadedTtsSession: CascadedTtsSession? = null
    private val ttsTurnGeneration = AtomicLong(0L)
    private var amplitudeCollectorJob: Job? = null

    private var activeSettings: VoiceSettings = VoiceSettings()
    private var activeEngine: VoiceModeEngine = VoiceModeEngine.AGENT_CASCADED
    private var spokenSentenceCount = 0
    private var cascadedStartedAtMs = 0L
    @Volatile internal var sessionActive = false
    @Volatile internal var generation = 0L
    @Volatile internal var liveReady = false
    internal var reconnectAttempts = 0
    private var reconnectJob: Job? = null
    private var pendingTranscript: String? = null
    private var awaitingAnswer = false
    internal var lastBoundAgyCascadeId: String? = null
    internal var lastAgyAssistantSeq: Int = -1

    internal fun zh(): Boolean = java.util.Locale.getDefault().language == "zh"

    private fun voiceNameFor(engine: VoiceModeEngine, settings: VoiceSettings): String = when (engine) {
        VoiceModeEngine.AGY_NATIVE -> AgyVoiceClient.sanitizeVoiceName(settings.agyVoiceName)
        VoiceModeEngine.GEMINI_LIVE -> settings.geminiLiveVoice.ifBlank { "Puck" }
        VoiceModeEngine.OPENAI_REALTIME -> settings.realtimeVoice.ifBlank { "marin" }
        VoiceModeEngine.AGENT_CASCADED -> settings.ttsVoice.ifBlank { "marin" }
        VoiceModeEngine.CODEX_NATIVE -> ""
        VoiceModeEngine.AUTO -> ""
    }

    fun start(engineOverride: VoiceModeEngine? = null) {
        stop()
        VoicePreferences.init(appContext)
        val settings = VoicePreferences.settings.value
        activeSettings = settings
        sessionActive = true
        spokenSentenceCount = 0

        val resolvedEngine = when {
            engineOverride != null && engineOverride != VoiceModeEngine.AUTO -> engineOverride
            settings.voiceModeEngine == VoiceModeEngine.AUTO -> resolveAutoEngine().takeIf { it != VoiceModeEngine.AUTO }
                ?: VoiceModeEngine.AGENT_CASCADED
            else -> settings.voiceModeEngine
        }
        activeEngine = resolvedEngine
        cascadedStartedAtMs = if (resolvedEngine == VoiceModeEngine.AGENT_CASCADED) System.currentTimeMillis() else 0L

        _inputAmplitude.value = 0f
        _outputAmplitude.value = 0f
        _state.value = VoiceSessionState(
            phase = VoiceSessionPhase.CONNECTING,
            engine = resolvedEngine,
            isMuted = false,
            manualSend = resolvedEngine == VoiceModeEngine.AGENT_CASCADED && !settings.autoSendOnSilence,
            discussOnly = resolvedEngine == VoiceModeEngine.AGENT_CASCADED && settings.voiceCallDiscussOnly,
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
        _state.update { it.copy(activeVoiceName = voiceNameFor(targetEngine, updated)) }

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
        val endedSnapshot = if (
            sessionActive &&
            activeEngine == VoiceModeEngine.AGENT_CASCADED &&
            cascadedStartedAtMs > 0L
        ) {
            val cur = _state.value
            CascadedCallSummarySnapshot(
                durationMs = (System.currentTimeMillis() - cascadedStartedAtMs).coerceAtLeast(0L),
                lastUserTranscript = cur.userTranscript,
                lastAssistantTranscript = cur.assistantTranscript,
                activeVoiceName = cur.activeVoiceName,
            )
        } else null
        cascadedStartedAtMs = 0L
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
        if (endedSnapshot != null) {
            onCascadedCallEnded?.invoke(endedSnapshot)
        }
        pendingTranscript = null
        awaitingAnswer = false
        spokenSentenceCount = 0
        lastBoundAgyCascadeId = null
        lastAgyAssistantSeq = -1

        amplitudeCollectorJob?.cancel()
        amplitudeCollectorJob = null
        ttsTurnGeneration.incrementAndGet()
        ttsSynthesizerJob?.cancel()
        ttsSynthesizerJob = null
        ttsPlayerJob?.cancel()
        ttsPlayerJob = null
        sentenceChannel?.close()
        sentenceChannel = null
        playbackChannel?.close()
        playbackChannel = null
        cascadedTtsSession?.close()
        cascadedTtsSession = null

        dictationController.cancel()
        readAloudController.stop()
        realtimeClient.disconnect()
        geminiLiveClient.disconnect()
        agyPrepareJob?.cancel()
        agyPrepareJob = null
        agyVoiceClient.disconnect()
        codexJob?.cancel()
        codexPlaybackJob?.cancel()
        codexPlaybackJob = null
        engineToStop?.stop()

        _inputAmplitude.value = 0f
        _outputAmplitude.value = 0f
        _state.value = VoiceSessionState(
            phase = VoiceSessionPhase.IDLE,
            engine = activeEngine,
            activeVoiceName = voiceNameFor(activeEngine, activeSettings)
        )
    }

    fun toggleDiscussOnly() {
        if (!sessionActive || activeEngine != VoiceModeEngine.AGENT_CASCADED) return
        var next = false
        _state.update { cur ->
            next = !cur.discussOnly
            cur.copy(discussOnly = next)
        }
        VoicePreferences.update(appContext) { it.copy(voiceCallDiscussOnly = next) }
    }

    fun updatePhoneCallThinkingTier(tier: VoiceCallThinkingTier?) {
        if (sessionActive && activeEngine == VoiceModeEngine.AGENT_CASCADED) {
            _state.update { it.copy(activeThinkingTier = tier) }
        }
    }

    fun updatePhoneCallTeam(count: Int, announcement: String?) {
        if (!sessionActive || activeEngine != VoiceModeEngine.AGENT_CASCADED) return
        var current = _state.value
        _state.update { cur ->
            cur.copy(activeTeamTasks = count, teamUpdate = announcement ?: cur.teamUpdate).also { current = it }
        }
        if (announcement == null || current.isMuted || current.phase != VoiceSessionPhase.LISTENING ||
            _inputAmplitude.value > 0f || pendingTranscript != null || awaitingAnswer) return
        val channel = sentenceChannel ?: return
        dictationController.cancel()
        _inputAmplitude.value = 0f
        _state.update { it.copy(phase = VoiceSessionPhase.SPEAKING, inputAmplitude = 0f) }
        val turnGen = ttsTurnGeneration.get()
        channel.trySend(CascadedSentence(turnGen, announcement))
        channel.trySend(CascadedSentence(turnGen, ""))
    }

    fun updateCascadedWorkingStatus(toolLabel: String?) {
        if (!sessionActive || activeEngine != VoiceModeEngine.AGENT_CASCADED) return
        if (_state.value.phase != VoiceSessionPhase.THINKING) return
        val detail = if (!toolLabel.isNullOrBlank()) {
            if (zh()) "正在处理：$toolLabel…" else "Working: $toolLabel…"
        } else {
            null
        }
        _state.update { cur -> if (cur.statusDetail != detail) cur.copy(statusDetail = detail) else cur }
    }

    fun toggleMute() {
        if (!sessionActive) return
        var nextMuted = false
        _state.update { cur ->
            nextMuted = !cur.isMuted
            cur.copy(isMuted = nextMuted, inputAmplitude = 0f)
        }
        if (nextMuted) _inputAmplitude.value = 0f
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
                ttsTurnGeneration.incrementAndGet()
                cascadedTtsSession?.flushImmediate()
                readAloudController.stopSystemTts()
                ttsSynthesizerJob?.cancel()
                ttsPlayerJob?.cancel()
                sentenceChannel?.close()
                playbackChannel?.close()
                startCascadedTtsPipeline()
                spokenSentenceCount = 0
                awaitingAnswer = false
                onInterruptAgent()
                _outputAmplitude.value = 0f
                _state.update {
                    it.copy(
                        phase = VoiceSessionPhase.INTERRUPTED,
                        outputAmplitude = 0f,
                        statusDetail = if (zh()) "已打断" else "Interrupted"
                    )
                }
                beginCascadedListening(activeSettings)
            }

            VoiceModeEngine.OPENAI_REALTIME -> {
                synchronized(engineLock) { duplexEngine }?.flushPlayback()
                realtimeClient.cancelResponse()
                _outputAmplitude.value = 0f
                _state.update {
                    it.copy(
                        phase = VoiceSessionPhase.LISTENING,
                        outputAmplitude = 0f,
                        statusDetail = if (zh()) "正在聆听" else "Listening"
                    )
                }
            }

            VoiceModeEngine.AGY_NATIVE,
            VoiceModeEngine.CODEX_NATIVE,
            VoiceModeEngine.GEMINI_LIVE -> {
                synchronized(engineLock) { duplexEngine }?.flushPlayback()
                _outputAmplitude.value = 0f
                _state.update {
                    it.copy(
                        phase = VoiceSessionPhase.LISTENING,
                        outputAmplitude = 0f,
                        statusDetail = if (zh()) "正在聆听" else "Listening"
                    )
                }
            }
        }
    }

    fun onAgentStreamingText(fullText: String, isStreaming: Boolean) {
        if (!sessionActive || !awaitingAnswer || activeEngine != VoiceModeEngine.AGENT_CASCADED) return
        val expectedTurnGen = ttsTurnGeneration.get()
        val skipCode = activeSettings.speakableCodeFilterEnabled
        scope.launch(Dispatchers.Default) {
            streamingTextMutex.withLock {
                if (!sessionActive || !awaitingAnswer || activeEngine != VoiceModeEngine.AGENT_CASCADED ||
                    expectedTurnGen != ttsTurnGeneration.get()
                ) return@withLock

                val filtered = SpeakableTextFilter.toSpeakableText(
                    raw = fullText,
                    skipCodeBlocks = skipCode
                )
                _state.update { it.copy(assistantTranscript = filtered) }

                val sentences = SpeakableTextFilter.splitStreamingChunks(filtered, aggressiveFirstClause = true)
                val readyCount = if (isStreaming) (sentences.size - 1).coerceAtLeast(0) else sentences.size
                val turnGen = ttsTurnGeneration.get()
                if (turnGen != expectedTurnGen || !sessionActive || !awaitingAnswer) return@withLock

                if (readyCount > spokenSentenceCount) {
                    val channel = sentenceChannel
                    for (index in spokenSentenceCount until readyCount) {
                        channel?.trySend(CascadedSentence(turnGen, sentences[index]))
                    }
                    spokenSentenceCount = readyCount
                }

                if (!isStreaming) {
                    awaitingAnswer = false
                    // Queue an end-of-turn marker behind the last utterance, including an empty reply.
                    sentenceChannel?.trySend(CascadedSentence(turnGen, ""))
                }
            }
        }
    }

    /**
     * Recovers cleanly from THINKING back to LISTENING when the underlying agent turn errors,
     * cancels, or ends without producing any assistant message.
     */
    fun onAgentTurnEndedWithoutReply() {
        if (!sessionActive || !awaitingAnswer || activeEngine != VoiceModeEngine.AGENT_CASCADED) return
        awaitingAnswer = false
        spokenSentenceCount = 0
        val channel = sentenceChannel
        if (channel != null) {
            channel.trySend(CascadedSentence(ttsTurnGeneration.get(), ""))
        } else {
            beginCascadedListening(activeSettings)
        }
    }

    fun release() {
        stop()
        dictationController.release()
        readAloudController.release()
    }

    private fun startCascadedSession(settings: VoiceSettings) {
        cascadedTtsSession?.close()
        cascadedTtsSession = readAloudController.openCascadedTtsSession()
        startCascadedTtsPipeline()
        amplitudeCollectorJob = scope.launch {
            launch {
                dictationController.amplitudeFlow.collect { amp ->
                    if (sessionActive && activeEngine == VoiceModeEngine.AGENT_CASCADED) {
                        _inputAmplitude.value = amp
                    }
                }
            }
            launch {
                dictationController.state.collect { dState ->
                    if (sessionActive && activeEngine == VoiceModeEngine.AGENT_CASCADED && dState.needsVoiceModelSetup) {
                        _inputAmplitude.value = 0f
                        _outputAmplitude.value = 0f
                        _state.update {
                            it.copy(
                                phase = VoiceSessionPhase.ERROR,
                                error = null,
                                needsVoiceModelSetup = true,
                                inputAmplitude = 0f,
                                outputAmplitude = 0f,
                                statusDetail = null
                            )
                        }
                    }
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
        _state.update {
            it.copy(
                phase = VoiceSessionPhase.THINKING, assistantTranscript = "", statusDetail = null, teamUpdate = null
            )
        }
        val directive = cascadedVoiceInstruction(activeSettings.voiceConcisePromptEnabled, _state.value.discussOnly)
        if (!onDispatchAgentPrompt(text, directive)) failSession("The current conversation is not ready to send.")
    }

    fun submitTextTurn(rawText: String): Boolean {
        val text = rawText.trim()
        if (text.isEmpty() || !sessionActive || activeEngine != VoiceModeEngine.AGENT_CASCADED) return false
        if (_state.value.phase == VoiceSessionPhase.SPEAKING) {
            ttsTurnGeneration.incrementAndGet()
            cascadedTtsSession?.flushImmediate()
            readAloudController.stopSystemTts()
            ttsSynthesizerJob?.cancel()
            ttsPlayerJob?.cancel()
            sentenceChannel?.close()
            playbackChannel?.close()
            startCascadedTtsPipeline()
            onInterruptAgent()
        } else {
            dictationController.stop()
        }
        pendingTranscript = null
        confirmed = false
        spokenSentenceCount = 0
        awaitingAnswer = true
        _outputAmplitude.value = 0f
        _state.update {
            it.copy(
                phase = VoiceSessionPhase.THINKING,
                userTranscript = text,
                assistantTranscript = "",
                outputAmplitude = 0f,
                statusDetail = null,
                teamUpdate = null
            )
        }
        val directive = cascadedVoiceInstruction(activeSettings.voiceConcisePromptEnabled, _state.value.discussOnly)
        val ok = onDispatchAgentPrompt(text, directive)
        if (!ok) failSession("The current conversation is not ready to send.")
        return ok
    }

    private fun beginCascadedListening(settings: VoiceSettings) {
        confirmed = false
        if (!sessionActive) return
        if (_state.value.isMuted) {
            _state.update { it.copy(phase = VoiceSessionPhase.LISTENING, statusDetail = null) }
            return
        }
        _state.update {
            it.copy(
                phase = VoiceSessionPhase.LISTENING,
                statusDetail = if (zh()) "正在聆听" else "Listening",
                error = null,
                needsVoiceModelSetup = false
            )
        }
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
            onPartial = { partial -> _state.update { it.copy(userTranscript = partial) } },
            onFinal = { finalText ->
                if (!sessionActive || _state.value.isMuted) return@startWithConfig
                pendingTranscript = finalText
                _inputAmplitude.value = 0f
                _state.update { it.copy(userTranscript = finalText, inputAmplitude = 0f, statusDetail = null) }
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
                    _state.update {
                        it.copy(
                            phase = VoiceSessionPhase.ERROR,
                            error = err,
                            statusDetail = err
                        )
                    }
                }
            }
        )
    }

    private fun startCascadedTtsPipeline() {
        val sentences = Channel<CascadedSentence>(Channel.UNLIMITED)
        val playback = Channel<CascadedPlaybackItem>(capacity = 2)
        sentenceChannel = sentences
        playbackChannel = playback
        val ttsSession = cascadedTtsSession ?: readAloudController.openCascadedTtsSession().also {
            cascadedTtsSession = it
        }

        // Coroutine 1: Prefetch synthesizer — streams current clause PCM and pre-synthesizes up to 2 next clauses.
        ttsSynthesizerJob = scope.launch(Dispatchers.IO) {
            try {
                for (entry in sentences) {
                    if (!isActive || !sessionActive) break
                    if (entry.turnGen != ttsTurnGeneration.get()) continue
                    if (entry.text.isEmpty()) {
                        playback.send(CascadedPlaybackItem.EndOfTurn(entry.turnGen))
                        continue
                    }
                    val config = readAloudController.resolveEffectiveTtsConfig(activeSettings)
                    if (config.provider == TtsProviderKind.OPENAI_COMPATIBLE) {
                        val chunks = Channel<ByteArray>(capacity = 32)
                        val synthesisError = CompletableDeferred<Throwable?>()
                        playback.send(
                            CascadedPlaybackItem.OpenAiStream(
                                turnGen = entry.turnGen,
                                sentence = entry.text,
                                config = config,
                                chunks = chunks,
                                synthesisError = synthesisError
                            )
                        )
                        try {
                            readAloudController.synthesizeOpenAiPcm(entry.text, config) { pcm ->
                                if (entry.turnGen == ttsTurnGeneration.get()) {
                                    chunks.send(pcm)
                                }
                            }
                            synthesisError.complete(null)
                            chunks.close()
                        } catch (cancelled: CancellationException) {
                            synthesisError.complete(cancelled)
                            chunks.close(cancelled)
                            throw cancelled
                        } catch (err: Throwable) {
                            synthesisError.complete(err)
                            chunks.close()
                        }
                    } else {
                        playback.send(
                            CascadedPlaybackItem.SystemSpeak(
                                turnGen = entry.turnGen,
                                sentence = entry.text,
                                speed = config.speed
                            )
                        )
                    }
                }
            } finally {
                playback.close()
            }
        }

        // Coroutine 2: Continuous player — writes prefetched PCM to the single persistent AudioTrack.
        ttsPlayerJob = scope.launch(Dispatchers.IO) {
            for (item in playback) {
                if (!isActive || !sessionActive) break
                if (item.turnGen != ttsTurnGeneration.get()) {
                    if (item is CascadedPlaybackItem.OpenAiStream) item.chunks.cancel()
                    continue
                }
                when (item) {
                    is CascadedPlaybackItem.EndOfTurn -> {
                        kotlinx.coroutines.withContext(Dispatchers.Main.immediate) {
                            if (sessionActive && item.turnGen == ttsTurnGeneration.get()) {
                                beginCascadedListening(activeSettings)
                            }
                        }
                    }

                    is CascadedPlaybackItem.OpenAiStream -> {
                        _state.update { it.copy(phase = VoiceSessionPhase.SPEAKING, statusDetail = null) }
                        try {
                            for (pcm in item.chunks) {
                                if (!isActive || !sessionActive || item.turnGen != ttsTurnGeneration.get()) break
                                ttsSession.writePcm(pcm, item.turnGen, ttsTurnGeneration::get) { amp ->
                                    _outputAmplitude.value = amp
                                }
                            }
                            val synthErr = item.synthesisError.await()
                            if (synthErr != null && synthErr !is CancellationException &&
                                sessionActive && item.turnGen == ttsTurnGeneration.get()
                            ) {
                                if (item.config.allowSystemFallback) {
                                    readAloudController.speakSystemSentence(item.sentence, item.config.speed)
                                } else {
                                    throw synthErr
                                }
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            failSession(if (zh()) "朗读失败。" else "Read-aloud failed.")
                            break
                        } finally {
                            _outputAmplitude.value = 0f
                        }
                    }

                    is CascadedPlaybackItem.SystemSpeak -> {
                        _state.update { it.copy(phase = VoiceSessionPhase.SPEAKING, statusDetail = null) }
                        try {
                            readAloudController.speakSystemSentence(item.sentence, item.speed)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            failSession(if (zh()) "朗读失败。" else "Read-aloud failed.")
                            break
                        } finally {
                            _outputAmplitude.value = 0f
                        }
                    }
                }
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
                _state.update {
                    it.copy(
                        phase = VoiceSessionPhase.LISTENING,
                        isReconnecting = false,
                        error = null,
                        statusDetail = if (zh()) "已连接 · 聆听中" else "Connected · Listening"
                    )
                }
            }

            RealtimeServerEvent.SpeechStarted -> {
                if (settings.bargeInEnabled) synchronized(engineLock) { duplexEngine }?.flushPlayback()
                _outputAmplitude.value = 0f
                _state.update {
                    it.copy(
                        phase = VoiceSessionPhase.LISTENING,
                        outputAmplitude = 0f,
                        assistantTranscript = "",
                        statusDetail = if (zh()) "正在聆听" else "Listening"
                    )
                }
            }

            RealtimeServerEvent.SpeechStopped ->
                _state.update {
                    it.copy(
                        phase = VoiceSessionPhase.THINKING,
                        statusDetail = if (zh()) "思考中…" else "Thinking..."
                    )
                }

            is RealtimeServerEvent.InputTranscriptCompleted ->
                _state.update { it.copy(userTranscript = event.transcript) }

            is RealtimeServerEvent.OutputAudioDelta -> {
                synchronized(engineLock) { duplexEngine }?.writePlayback(event.pcm24k)
                val speakingLabel = if (zh()) "正在说话" else "Speaking"
                _state.update { cur ->
                    if (cur.phase == VoiceSessionPhase.SPEAKING && cur.statusDetail == speakingLabel) cur
                    else cur.copy(phase = VoiceSessionPhase.SPEAKING, statusDetail = speakingLabel)
                }
            }

            is RealtimeServerEvent.OutputTranscriptDelta ->
                _state.update { it.copy(assistantTranscript = it.assistantTranscript + event.delta) }

            is RealtimeServerEvent.ToolCall -> runLiveAgentToolCall(ticket, event.instruction) { result ->
                realtimeClient.sendToolOutput(event.callId, result)
            }

            RealtimeServerEvent.ResponseDone -> {
                _outputAmplitude.value = 0f
                _state.update {
                    it.copy(
                        phase = VoiceSessionPhase.LISTENING,
                        outputAmplitude = 0f,
                        statusDetail = if (zh()) "正在聆听" else "Listening"
                    )
                }
            }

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
                _state.update {
                    it.copy(
                        phase = VoiceSessionPhase.LISTENING,
                        isReconnecting = false,
                        error = null,
                        statusDetail = if (zh()) "已连接 · 聆听中" else "Connected · Listening"
                    )
                }
            }

            GeminiLiveEvent.Interrupted -> {
                synchronized(engineLock) { duplexEngine }?.flushPlayback()
                _outputAmplitude.value = 0f
                _state.update {
                    it.copy(
                        phase = VoiceSessionPhase.INTERRUPTED,
                        outputAmplitude = 0f,
                        statusDetail = if (zh()) "已打断" else "Interrupted"
                    )
                }
            }

            is GeminiLiveEvent.InputTranscript ->
                _state.update { it.copy(userTranscript = (it.userTranscript + " " + event.text).trim()) }

            is GeminiLiveEvent.OutputTranscript ->
                _state.update { it.copy(assistantTranscript = it.assistantTranscript + event.text) }

            is GeminiLiveEvent.ToolCall -> runLiveAgentToolCall(ticket, event.instruction) { result ->
                geminiLiveClient.sendToolResponse(event.id, event.name, result)
            }

            is GeminiLiveEvent.OutputAudioChunk -> {
                synchronized(engineLock) { duplexEngine }?.writePlayback(event.pcm24k)
                val speakingLabel = if (zh()) "正在说话" else "Speaking"
                _state.update { cur ->
                    if (cur.phase == VoiceSessionPhase.SPEAKING && cur.statusDetail == speakingLabel) cur
                    else cur.copy(phase = VoiceSessionPhase.SPEAKING, statusDetail = speakingLabel)
                }
            }

            GeminiLiveEvent.TurnComplete -> {
                _outputAmplitude.value = 0f
                _state.update {
                    it.copy(
                        phase = VoiceSessionPhase.LISTENING,
                        outputAmplitude = 0f,
                        statusDetail = if (zh()) "正在聆听" else "Listening"
                    )
                }
            }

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
        _state.update {
            it.copy(
                phase = VoiceSessionPhase.THINKING,
                statusDetail = if (zh()) "正在执行 Agent 任务…" else "Running agent task..."
            )
        }
        scope.launch(Dispatchers.IO) {
            val raw = runCatching { executor(clean) }
                .getOrElse { err -> "Task failed: ${err.message ?: "unknown error"}" }
            if (sessionActive && generation == ticket) {
                respond(raw.trim().ifEmpty { "Task completed with no text reply." }.take(MAX_TOOL_RESULT_CHARS))
            }
        }
    }

    internal fun fallbackToCascadedIfAllowed(settings: VoiceSettings, ticket: Long, reasonNote: String): Boolean {
        if (!sessionActive || generation != ticket) return false
        if (settings.voiceModeEngine != VoiceModeEngine.AUTO || !canFallbackToCascaded()) return false
        activeEngine = VoiceModeEngine.AGENT_CASCADED
        _state.update {
            it.copy(
                phase = VoiceSessionPhase.CONNECTING,
                engine = VoiceModeEngine.AGENT_CASCADED,
                manualSend = !settings.autoSendOnSilence,
                statusDetail = reasonNote,
                error = null,
                isReconnecting = false,
                activeVoiceName = voiceNameFor(VoiceModeEngine.AGENT_CASCADED, settings)
            )
        }
        startCascadedSession(settings)
        return true
    }

    private fun startCodexNativeSession(settings: VoiceSettings) {
        val ticket = generation
        val previous = codexJob
        codexJob = scope.launch {
            previous?.join()
            try {
                val transport = prepareCodexTransport().getOrThrow()
                runCodexVoiceSession(
                    transport = transport,
                    startAudio = { capture ->
                        startDuplexAudio(ticket, 24_000, settings.hardwareAecEnabled) { pcm, _ -> capture(pcm) } != null
                    },
                    onEvent = { if (generation == ticket) handleCodexRealtimeEvent(it, ticket) },
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (sessionActive && generation == ticket) {
                    if (!liveReady) {
                        val engine = synchronized(engineLock) { duplexEngine.also { duplexEngine = null } }
                        engine?.stop()
                        val detail = if (zh()) "Codex 原生实时语音暂不可用，已自动切换为级联语音"
                        else "Codex realtime unavailable. Switching to cascaded voice…"
                        if (fallbackToCascadedIfAllowed(settings, ticket, detail)) return@launch
                    }
                    failSession(failure.message ?: "Failed to start Codex realtime.")
                }
            }
        }
    }

    private fun handleCodexRealtimeEvent(event: CodexRealtimeEvent, ticket: Long) {
        if (!sessionActive) return
        when (event) {
            CodexRealtimeEvent.Started -> {
                liveReady = true
                _outputAmplitude.value = 0f
                _state.update {
                    it.copy(
                        phase = VoiceSessionPhase.LISTENING,
                        outputAmplitude = 0f,
                        isReconnecting = false,
                        statusDetail = if (zh()) "已连接 · 聆听中" else "Connected · Listening",
                        error = null
                    )
                }
            }
            is CodexRealtimeEvent.OutputAudioDelta -> {
                liveReady = true
                synchronized(engineLock) { duplexEngine }?.writePlayback(event.pcm24k)
                val speakingLabel = if (zh()) "正在说话" else "Speaking"
                _state.update { cur ->
                    if (cur.phase == VoiceSessionPhase.SPEAKING && cur.statusDetail == speakingLabel) cur
                    else cur.copy(phase = VoiceSessionPhase.SPEAKING, statusDetail = speakingLabel)
                }
                codexPlaybackJob?.cancel()
                codexPlaybackJob = scope.launch {
                    delay(700L)
                    if (sessionActive && generation == ticket && _state.value.phase == VoiceSessionPhase.SPEAKING) {
                        _outputAmplitude.value = 0f
                        _state.update {
                            it.copy(
                                phase = VoiceSessionPhase.LISTENING,
                                outputAmplitude = 0f,
                                statusDetail = if (zh()) "已连接 · 聆听中" else "Connected · Listening",
                            )
                        }
                    }
                }
            }
            is CodexRealtimeEvent.TranscriptDelta -> {
                if (event.role.equals("user", ignoreCase = true)) {
                    _state.update { it.copy(userTranscript = it.userTranscript + event.delta) }
                } else {
                    _state.update { it.copy(assistantTranscript = it.assistantTranscript + event.delta) }
                }
            }
            is CodexRealtimeEvent.TranscriptDone -> {
                val isUser = event.role.equals("user", ignoreCase = true)
                _state.update { cur ->
                    if (isUser) cur.copy(userTranscript = event.text) else cur.copy(assistantTranscript = event.text)
                }
            }
            is CodexRealtimeEvent.Error, is CodexRealtimeEvent.Closed -> Unit
        }
    }

    internal fun isPermanentReconnectError(message: String): Boolean {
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

    internal fun scheduleReconnectIfAllowed(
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

        _inputAmplitude.value = 0f
        _outputAmplitude.value = 0f
        _state.update {
            it.copy(
                phase = VoiceSessionPhase.CONNECTING,
                isReconnecting = true,
                inputAmplitude = 0f,
                outputAmplitude = 0f,
                error = null,
                statusDetail = if (zh()) "网络波动，正在重连 ($attempt/$MAX_RECONNECT_ATTEMPTS)…"
                else "Network hiccup, reconnecting ($attempt/$MAX_RECONNECT_ATTEMPTS)…"
            )
        }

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

    internal fun startDuplexAudio(
        ticket: Long, captureRate: Int, hardwareAec: Boolean, onUnmutedFrame: (ByteArray, Float) -> Unit
    ): DuplexAudioEngine? {
        if (!sessionActive || generation != ticket) return null
        val engine = DuplexAudioEngine(appContext, captureRate, 24_000, hardwareAec, automaticGainControlEnabled = false)
        return runCatching {
            engine.start(
                scope = scope, enablePlayback = true,
                onCaptureFrame = { pcm, rms ->
                    _inputAmplitude.value = rms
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
                            if (paused) {
                                _inputAmplitude.value = 0f
                                _outputAmplitude.value = 0f
                            }
                            _state.update {
                                it.copy(
                                    inputAmplitude = 0f,
                                    outputAmplitude = 0f,
                                    statusDetail = if (paused) {
                                        if (zh()) "音频焦点暂时中断，已暂停…" else "Audio focus paused..."
                                    } else {
                                        if (zh()) "已恢复 · 聆听中" else "Resumed · Listening"
                                    }
                                )
                            }
                        }
                    }
                },
                onPlaybackAmplitude = { rms ->
                    if (sessionActive && synchronized(engineLock) { duplexEngine === engine }) {
                        _outputAmplitude.value = rms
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

    internal fun failSession(message: String) {
        stop()
        _inputAmplitude.value = 0f
        _outputAmplitude.value = 0f
        _state.update {
            it.copy(
                phase = VoiceSessionPhase.ERROR, inputAmplitude = 0f, outputAmplitude = 0f,
                statusDetail = message, error = message, isReconnecting = false
            )
        }
    }

    private companion object {
        const val MAX_TOOL_RESULT_CHARS = 2_000
        const val MAX_RECONNECT_ATTEMPTS = 3
        val RECONNECT_DELAYS_MS = longArrayOf(1_200L, 2_500L, 5_000L)
    }
}
