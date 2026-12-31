package com.agclio.core.voice

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.CancellationException
import java.util.concurrent.atomic.AtomicLong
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
 * - CODEX_NATIVE: Codex CLI experimental `thread/realtime` with WebRTC or API-key PCM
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
    internal val onAgyConversationBound: (suspend (String, String, () -> Boolean) -> Boolean) = { from, to, _ -> from == to },
    internal val prepareCodexTransport: suspend () -> Result<CodexRealtimeTransport> = {
        Result.failure(IllegalStateException("Codex native realtime requires an active Codex thread."))
    },
    internal val onExecuteAgentTask: (suspend (String) -> String)? = null,
    resolveClaudeAccessToken: suspend () -> Result<ClaudeVoiceAccess> = {
        Result.failure(IllegalStateException("Claude Code OAuth is not configured."))
    },
    streamViaAgyHub: (() -> AgyDictationStream)? = null,
    private val resolveAutoSttConfig: ((autoStopOnSilence: Boolean) -> DictationRequestConfig)? = null,
    private val resolveFallbackSttConfig: ((autoStopOnSilence: Boolean) -> DictationRequestConfig)? = null,
    private val resolveAutoTtsConfig: ((VoiceSettings) -> TtsRequestConfig)? = null,
    private val canFallbackToCascaded: () -> Boolean = { true },
    private val onCascadedCallEnded: ((CascadedCallSummarySnapshot) -> Unit)? = null,
) {
    internal val appContext = context.applicationContext
    private val dictationController = VoiceDictationController(
        context = appContext,
        scope = scope,
        resolveClaudeAccessToken = resolveClaudeAccessToken,
        streamViaAgyHub = streamViaAgyHub,
        resolveAutoConfig = resolveAutoSttConfig,
        resolveFallbackConfig = resolveFallbackSttConfig
    )
    private val readAloudController = VoiceReadAloudController(appContext, scope, resolveAutoTtsConfig)
    internal val realtimeClient = OpenAiRealtimeClient()
    internal val geminiLiveClient = GeminiLiveClient()
    internal val agyVoiceClient = AgyVoiceClient()
    internal val agyPreview = AgyCallVoicePreview(appContext, scope, agyVoiceClient)
    val previewingAgyVoice = agyPreview.playing

    fun previewAgyVoice(voice: String, onError: (String) -> Unit) {
        if (sessionActive && activeEngine == VoiceModeEngine.AGY_NATIVE) {
            val target = agyCallTarget
            if (target != null) agyPreview.play(target, voice, onError)
            else onError(if (zh()) "AGY 原生通话尚未就绪。" else "AGY native voice is not ready.")
        } else onError(if (zh()) "AGY 原生通话尚未就绪。" else "AGY native voice is not ready.")
    }

    fun stopVoicePreview() = agyPreview.stop()
    internal var agyPrepareJob: Job? = null
    internal var codexJob: Job? = null
    internal var codexTransport: CodexRealtimeTransport? = null
    internal var codexPlaybackJob: Job? = null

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
    internal var reconnectJob: Job? = null
    private var pendingTranscript: String? = null
    private var awaitingAnswer = false
    @Volatile internal var agyCallTarget: AgyVoiceTarget? = null
    @Volatile internal var pendingAgyVoiceStatus: AgyVoiceEvent.Status? = null
    internal var lastBoundAgyCascadeId: String? = null
    internal var lastAgyAssistantSeq: Int = -1

    internal fun zh(): Boolean = java.util.Locale.getDefault().language == "zh"

    private fun voiceNameFor(engine: VoiceModeEngine, settings: VoiceSettings): String = when (engine) {
        VoiceModeEngine.AGY_NATIVE -> AgyVoiceClient.sanitizeVoiceName(settings.agyVoiceName)
        VoiceModeEngine.GEMINI_LIVE -> settings.geminiLiveVoice.ifBlank { "Puck" }
        VoiceModeEngine.OPENAI_REALTIME -> settings.realtimeVoice.ifBlank { "marin" }
        VoiceModeEngine.AGENT_CASCADED -> readAloudController.resolveEffectiveTtsConfig(settings).voice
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
                VoiceModeEngine.AGENT_CASCADED ->
                    if (readAloudController.resolveEffectiveTtsConfig(current).provider == TtsProviderKind.APP_LOCAL)
                        current.copy(localTtsVoice = clean) else current.copy(ttsVoice = clean)
                VoiceModeEngine.CODEX_NATIVE,
                VoiceModeEngine.AUTO -> current
            }
        }
        val updated = VoicePreferences.settings.value
        activeSettings = updated
        _state.update { it.copy(activeVoiceName = voiceNameFor(targetEngine, updated)) }

        if (sessionActive && targetEngine == VoiceModeEngine.AGY_NATIVE) {
            switchAgyCallVoice(updated)
        } else if (sessionActive && (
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
        agyPreview.stop()
        agyCallTarget = null
        pendingAgyVoiceStatus = null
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
        codexTransport = null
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
        if (!sessionActive || _state.value.phase != VoiceSessionPhase.THINKING) return
        if (activeEngine != VoiceModeEngine.AGENT_CASCADED &&
            activeEngine != VoiceModeEngine.OPENAI_REALTIME &&
            activeEngine != VoiceModeEngine.GEMINI_LIVE
        ) return
        val detail = if (!toolLabel.isNullOrBlank()) {
            if (zh()) "正在处理：$toolLabel…" else "Working: $toolLabel…"
        } else null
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
        codexTransport?.setMuted(nextMuted)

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
                val peer = codexTransport?.takeIf { activeEngine == VoiceModeEngine.CODEX_NATIVE && it.usesPeerAudio }
                if (peer != null) {
                    peer.interruptOutput()
                    return // The provider's output-buffer event confirms that remote playback stopped.
                }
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

    fun onAgentStreamingText(fullText: String, isStreaming: Boolean, confirmedTail: Boolean = false) {
        if (!sessionActive || !awaitingAnswer || activeEngine != VoiceModeEngine.AGENT_CASCADED) return
        val expectedTurnGen = ttsTurnGeneration.get()
        val skipCode = activeSettings.speakableCodeFilterEnabled
        // Acquire/queue the same mutex in callback order before jumping to Default.
        // In particular a terminal receipt must not overtake a public audio item.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            streamingTextMutex.withLock {
                withContext(Dispatchers.Default) {
                    if (!sessionActive || !awaitingAnswer || activeEngine != VoiceModeEngine.AGENT_CASCADED ||
                        expectedTurnGen != ttsTurnGeneration.get()
                    ) return@withContext

                    val filtered = SpeakableTextFilter.toSpeakableText(raw = fullText, skipCodeBlocks = skipCode)
                    val ready = SpeakableTextFilter.readyStreamingChunks(filtered, isStreaming, confirmedTail)
                    val turnGen = ttsTurnGeneration.get()
                    if (turnGen != expectedTurnGen || !sessionActive || !awaitingAnswer) return@withContext
                    _state.update { it.copy(assistantTranscript = filtered) }
                    if (ready.size > spokenSentenceCount) {
                        val channel = sentenceChannel
                        for (index in spokenSentenceCount until ready.size) {
                            channel?.trySend(CascadedSentence(turnGen, ready[index]))
                        }
                        spokenSentenceCount = ready.size
                    }
                    if (!isStreaming) {
                        awaitingAnswer = false
                        // A turn receipt ends the turn, not each completed public message.
                        sentenceChannel?.trySend(CascadedSentence(turnGen, ""))
                    }
                }
            }
        }
    }

    /** On an actual failure/empty terminal receipt drain already admitted public speech first. */
    fun onAgentTurnEndedWithoutReply() {
        if (!sessionActive || !awaitingAnswer || activeEngine != VoiceModeEngine.AGENT_CASCADED) return
        val expectedTurnGen = ttsTurnGeneration.get()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            streamingTextMutex.withLock {
                if (!sessionActive || !awaitingAnswer || expectedTurnGen != ttsTurnGeneration.get()) return@withLock
                awaitingAnswer = false
                spokenSentenceCount = 0
                val channel = sentenceChannel
                if (channel != null) channel.trySend(CascadedSentence(expectedTurnGen, ""))
                else withContext(Dispatchers.Main.immediate) { beginCascadedListening(activeSettings) }
            }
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
        val effectiveTts = readAloudController.resolveEffectiveTtsConfig(settings)
        val useLocalStt = settings.voiceModeSttProvider == SttProviderKind.APP_LOCAL ||
            (settings.voiceModeSttProvider == SttProviderKind.AUTO &&
                resolveAutoSttConfig?.invoke(settings.autoSendOnSilence)?.provider == SttProviderKind.APP_LOCAL)
        val useLocalTts = effectiveTts.provider == TtsProviderKind.APP_LOCAL
        if (useLocalStt || useLocalTts) {
            com.agclio.data.local.AndroidVoiceInference.prewarm(
                context = appContext,
                sttLanguage = settings.dictationLanguage,
                includeStt = useLocalStt,
                includeTts = useLocalTts,
                ttsVoice = effectiveTts.voice,
            )
            if (useLocalStt) scope.launch(Dispatchers.IO) { com.agclio.data.local.AppVoiceModels.ensureVadModel(appContext) }
        }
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
                                error = dState.error,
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
        ttsTurnGeneration.incrementAndGet()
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
        val auto = settings.voiceModeSttProvider == SttProviderKind.AUTO
        val baseConfig = (if (auto) resolveAutoSttConfig?.invoke(settings.autoSendOnSilence) else null)
            ?: DictationRequestConfig(
                provider = if (auto) SttProviderKind.SYSTEM_OFFLINE else settings.voiceModeSttProvider,
                baseUrl = settings.voiceModeSttBaseUrl,
                model = settings.voiceModeSttModel,
                apiKeySlot = VoiceCredentialSlot.VOICE_MODE_STT,
                language = settings.dictationLanguage,
                promptHint = settings.dictationPromptHint,
                hardwareAecEnabled = settings.hardwareAecEnabled,
                autoStopOnSilence = settings.autoSendOnSilence,
                allowAutoFallback = auto,
            )
        val config = baseConfig.copy(
            silenceAutoStopMs = DictationRequestConfig.VOICE_CALL_SILENCE_AUTO_STOP_MS,
            requestedProvider = settings.voiceModeSttProvider,
        )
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
                    if (config.provider == TtsProviderKind.OPENAI_COMPATIBLE || config.provider == TtsProviderKind.APP_LOCAL) {
                        val chunks = Channel<ByteArray>(capacity = 32)
                        val synthesisError = CompletableDeferred<Throwable?>()
                        playback.send(
                            CascadedPlaybackItem.PcmStream(
                                turnGen = entry.turnGen,
                                sentence = entry.text,
                                config = config,
                                chunks = chunks,
                                synthesisError = synthesisError
                            )
                        )
                        try {
                            readAloudController.synthesizePcm(entry.text, config) { pcm ->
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
                    if (item is CascadedPlaybackItem.PcmStream) item.chunks.cancel()
                    continue
                }
                when (item) {
                    is CascadedPlaybackItem.EndOfTurn -> {
                        try {
                            ttsSession.awaitDrained(item.turnGen, ttsTurnGeneration::get)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (err: Exception) {
                            failSession(if (zh()) "音频播放未完成。" else "Audio playback did not finish.")
                            break
                        }
                        kotlinx.coroutines.withContext(Dispatchers.Main.immediate) {
                            if (sessionActive && item.turnGen == ttsTurnGeneration.get()) {
                                beginCascadedListening(activeSettings)
                            }
                        }
                    }

                    is CascadedPlaybackItem.PcmStream -> {
                        _state.update { it.copy(phase = VoiceSessionPhase.SPEAKING, statusDetail = null) }
                        var submittedAudio = false
                        try {
                            for (pcm in item.chunks) {
                                if (!isActive || !sessionActive || item.turnGen != ttsTurnGeneration.get()) break
                                ttsSession.writePcm(pcm, item.turnGen, ttsTurnGeneration::get) { _outputAmplitude.value = it }
                                submittedAudio = submittedAudio || pcm.isNotEmpty()
                            }
                            if (submittedAudio) ttsSession.finishSegment(item.turnGen, ttsTurnGeneration::get) { _outputAmplitude.value = it }
                            val synthErr = item.synthesisError.await()
                            if (synthErr != null && synthErr !is CancellationException &&
                                sessionActive && item.turnGen == ttsTurnGeneration.get()
                            ) {
                                if (item.config.allowSystemFallback && !submittedAudio) {
                                    ttsSession.awaitDrained(item.turnGen, ttsTurnGeneration::get)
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

    internal fun fallbackToCascadedIfAllowed(settings: VoiceSettings, ticket: Long, reasonNote: String): Boolean {
        if (!sessionActive || generation != ticket) return false
        if (!allowsCascadedVoiceFallback(settings.voiceModeEngine, activeEngine) || !canFallbackToCascaded()) return false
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

}
