package ai.antigem.core.voice

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal fun VoiceModeSessionController.startAgyNativeSession(settings: VoiceSettings) {
    val ticket = generation
    agyCallTarget?.let { retained ->
        agyPrepareJob = scope.launch(Dispatchers.IO) {
            if (sessionActive && generation == ticket) connectAgyVoiceTarget(retained, settings, ticket)
        }
        return
    }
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

private suspend fun VoiceModeSessionController.connectAgyVoiceTarget(target: AgyVoiceTarget, settings: VoiceSettings, ticket: Long) {
    if (target.hubUrl.isBlank()) {
        failSession("AGY native voice requires an active AGY Hub chat.")
        return
    }
    if (target.conversationId.isBlank()) {
        failSession("Open or create an AGY chat before starting native voice.")
        return
    }
    val normalizedTarget = target.copy(
        voiceName = AgyVoiceClient.sanitizeVoiceName(VoicePreferences.settings.value.agyVoiceName.ifBlank { target.voiceName }),
        acceptLanguage = target.acceptLanguage.ifBlank {
            AgyVoiceClient.buildAcceptLanguage(settings.dictationLanguage)
        }
    )
    _state.update {
        it.copy(
            phase = VoiceSessionPhase.CONNECTING,
            statusDetail = "Checking AGY Hub voice service…"
        )
    }
    if (!normalizedTarget.isCurrent()) {
        failSession("The original AGY voice connection is no longer active.")
        return
    }
    val audioDeferred = scope.async(Dispatchers.IO) {
        startDuplexAudio(
            ticket = ticket,
            captureRate = AgyVoiceClient.DEFAULT_SAMPLE_RATE,
            hardwareAec = settings.hardwareAecEnabled,
            includeMutedFrames = true
        ) { pcm, _ ->
            if (normalizedTarget.isCurrent()) {
                // AGY keeps its authorized native audio stream alive during mute/preview,
                // but those samples must contain silence, never microphone or preview audio.
                agyVoiceClient.sendAudioPcm(if (agyPreview.playing.value == null) pcm else ByteArray(pcm.size))
            }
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
    agyCallTarget = normalizedTarget
    openAgyCallSocket(normalizedTarget, settings, ticket)
}

internal fun VoiceModeSessionController.switchAgyCallVoice(settings: VoiceSettings) {
    agyPreview.stop()
    val previous = agyCallTarget ?: return // the pending prepare reads the latest voice choice
    if (pendingAgyVoiceStatus != null) return
    val voice = AgyVoiceClient.sanitizeVoiceName(settings.agyVoiceName)
    if (previous.voiceName == voice) return
    if (!previous.isCurrent()) {
        failSession("The original AGY voice connection is no longer active.")
        return
    }
    reconnectJob?.cancel()
    reconnectJob = null
    if (synchronized(engineLock) { duplexEngine } == null) {
        agyCallTarget = previous.copy(voiceName = voice)
        generation++
        agyPrepareJob?.cancel()
        agyPrepareJob = null
        startAgyNativeSession(settings)
        return
    }
    val ticket = synchronized(engineLock) {
        liveReady = false
        generation++
        duplexEngine?.flushPlayback()
        generation
    }
    lastAgyAssistantSeq = -1
    _state.update { it.copy(phase = VoiceSessionPhase.CONNECTING, isReconnecting = true) }
    agyVoiceClient.disconnect()
    val target = previous.copy(voiceName = voice)
    agyCallTarget = target
    openAgyCallSocket(target, settings, ticket)
}

private fun VoiceModeSessionController.openAgyCallSocket(target: AgyVoiceTarget, settings: VoiceSettings, ticket: Long) {
    // AGY's native voice transport takes PCM after HTTP 101; its LISTENING
    // status separately controls the connection UI (not the microphone transport).
    liveReady = false
    pendingAgyVoiceStatus = null
    agyVoiceClient.connect(
        target = target,
        sampleRate = AgyVoiceClient.DEFAULT_SAMPLE_RATE,
        onOpen = {
            if (sessionActive && generation == ticket) {
                if (!target.isCurrent()) failSession("The original AGY voice connection is no longer active.")
                else liveReady = true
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

private fun VoiceModeSessionController.handleAgyVoiceEvent(event: AgyVoiceEvent, settings: VoiceSettings, ticket: Long) {
    if (!sessionActive) return
    when (event) {
        is AgyVoiceEvent.Status -> {
            val previousTarget = agyCallTarget
            val nativeId = event.cascadeId.ifBlank { pendingAgyVoiceStatus?.cascadeId.orEmpty() }
            if (previousTarget != null && nativeId.isNotBlank() && nativeId != previousTarget.conversationId &&
                event.state != AgyVoiceState.FAILED && event.state != AgyVoiceState.STOPPING) {
                liveReady = false
                val wasPending = pendingAgyVoiceStatus?.cascadeId == nativeId
                pendingAgyVoiceStatus = event.copy(cascadeId = nativeId)
                if (!wasPending) scope.launch {
                    val accepted = runCatching {
                        onAgyConversationBound(previousTarget.conversationId, nativeId) {
                            sessionActive && generation == ticket && previousTarget.isCurrent() && pendingAgyVoiceStatus?.cascadeId == nativeId
                        }
                    }.getOrElse { false }
                    if (!sessionActive || generation != ticket || pendingAgyVoiceStatus?.cascadeId != nativeId) return@launch
                    if (!accepted) {
                        failSession("AGY did not confirm the original voice conversation.")
                        return@launch
                    }
                    val latest = pendingAgyVoiceStatus ?: return@launch
                    pendingAgyVoiceStatus = null
                    agyCallTarget = previousTarget.copy(conversationId = nativeId)
                    lastBoundAgyCascadeId = nativeId
                    handleAgyVoiceEvent(latest, settings, ticket)
                    switchAgyCallVoice(VoicePreferences.settings.value)
                }
                return
            }
            if (previousTarget != null && event.cascadeId.isNotBlank() && event.cascadeId != lastBoundAgyCascadeId) {
                lastBoundAgyCascadeId = event.cascadeId
                scope.launch {
                    onAgyConversationBound(previousTarget.conversationId, event.cascadeId) {
                        sessionActive && generation == ticket
                    }
                }
            }
            when (event.state) {
                AgyVoiceState.STARTING -> {
                    liveReady = true
                    _state.update {
                        it.copy(
                            phase = VoiceSessionPhase.CONNECTING,
                            statusDetail = if (zh()) "正在连接…" else "Connecting..."
                        )
                    }
                }
                AgyVoiceState.RETRYING -> {
                    liveReady = !event.failureKind.isPermanent
                    if (event.failureKind.isPermanent) {
                        failSession(event.userFacingError())
                    } else {
                        val retryLabel = if (event.attempt > 0 && event.maxAttempts > 0) {
                            if (zh()) "正在重连 (${event.attempt}/${event.maxAttempts})…"
                            else "Reconnecting (${event.attempt}/${event.maxAttempts})…"
                        } else {
                            if (zh()) "正在重连…" else "Reconnecting…"
                        }
                        _state.update {
                            it.copy(
                                phase = VoiceSessionPhase.CONNECTING,
                                isReconnecting = true,
                                statusDetail = retryLabel
                            )
                        }
                    }
                }
                AgyVoiceState.LISTENING -> {
                    liveReady = true
                    reconnectAttempts = 0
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
                AgyVoiceState.STOPPING -> {
                    liveReady = false
                    scope.launch { stop() }
                }
                AgyVoiceState.FAILED -> {
                    liveReady = false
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
            if (agyPreview.playing.value != null) agyPreview.stop()
            synchronized(engineLock) { duplexEngine }?.writePlayback(event.pcm24k)
            val speakingLabel = if (zh()) "正在说话" else "Speaking"
            _state.update { cur ->
                if (cur.phase == VoiceSessionPhase.SPEAKING && cur.statusDetail == speakingLabel) cur
                else cur.copy(phase = VoiceSessionPhase.SPEAKING, statusDetail = speakingLabel)
            }
        }

        AgyVoiceEvent.ClearAudio -> {
            if (settings.bargeInEnabled) synchronized(engineLock) { duplexEngine }?.flushPlayback()
            _outputAmplitude.value = 0f
            _state.update {
                it.copy(
                    phase = VoiceSessionPhase.LISTENING,
                    outputAmplitude = 0f,
                    statusDetail = if (zh()) "正在聆听" else "Listening"
                )
            }
        }

        is AgyVoiceEvent.InputTranscript -> {
            _state.update { cur ->
                cur.copy(
                    userTranscript = event.text,
                    assistantTranscript = if (!event.interim) "" else cur.assistantTranscript
                )
            }
        }

        is AgyVoiceEvent.OutputTranscript -> {
            if (event.seq > 0 && event.seq == lastAgyAssistantSeq) return
            lastAgyAssistantSeq = event.seq
            _state.update { it.copy(assistantTranscript = it.assistantTranscript + event.text) }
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
