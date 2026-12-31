package com.agclio.core.voice

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private const val MAX_TOOL_RESULT_CHARS = 2_000

internal fun VoiceModeSessionController.startOpenAiRealtimeSession(settings: VoiceSettings) {
    val apiKey = VoicePreferences.getRealtimeCallApiKey(appContext, VoiceModeEngine.OPENAI_REALTIME, settings)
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

private fun VoiceModeSessionController.handleRealtimeEvent(event: RealtimeServerEvent, settings: VoiceSettings, ticket: Long) {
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

internal fun VoiceModeSessionController.startGeminiLiveSession(settings: VoiceSettings) {
    val apiKey = VoicePreferences.getRealtimeCallApiKey(appContext, VoiceModeEngine.GEMINI_LIVE, settings)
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

private fun VoiceModeSessionController.handleGeminiLiveEvent(event: GeminiLiveEvent, settings: VoiceSettings, ticket: Long) {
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

private fun VoiceModeSessionController.runLiveAgentToolCall(ticket: Long, instruction: String, respond: (String) -> Unit) {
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

internal fun VoiceModeSessionController.startCodexNativeSession(settings: VoiceSettings) {
    val ticket = generation
    val previous = codexJob
    codexJob = scope.launch {
        previous?.join()
        try {
            val transport = prepareCodexTransport().getOrThrow()
            codexTransport = transport
            transport.setMuted(_state.value.isMuted)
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
        } finally {
            if (generation == ticket) codexTransport = null
        }
    }
}

private fun VoiceModeSessionController.handleCodexRealtimeEvent(event: CodexRealtimeEvent, ticket: Long) {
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
        CodexRealtimeEvent.PeerListening -> _state.update {
            it.copy(phase = VoiceSessionPhase.LISTENING, statusDetail = if (zh()) "已连接 · 聆听中" else "Connected · Listening")
        }
        CodexRealtimeEvent.PeerThinking -> _state.update {
            it.copy(phase = VoiceSessionPhase.THINKING, statusDetail = if (zh()) "正在处理…" else "Thinking…")
        }
        CodexRealtimeEvent.PeerSpeaking -> _state.update {
            it.copy(phase = VoiceSessionPhase.SPEAKING, statusDetail = if (zh()) "正在说话" else "Speaking")
        }
        is CodexRealtimeEvent.Error, is CodexRealtimeEvent.Closed -> Unit
    }
}
