package com.agclio.core.voice

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private const val MAX_RECONNECT_ATTEMPTS = 3
private val RECONNECT_DELAYS_MS = longArrayOf(1_200L, 2_500L, 5_000L)

internal fun VoiceModeSessionController.isPermanentReconnectError(message: String): Boolean {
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

internal fun VoiceModeSessionController.scheduleReconnectIfAllowed(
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
    agyPreview.stop()
    pendingAgyVoiceStatus = null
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

internal fun VoiceModeSessionController.startDuplexAudio(
    ticket: Long, captureRate: Int, hardwareAec: Boolean, includeMutedFrames: Boolean = false,
    onUnmutedFrame: (ByteArray, Float) -> Unit
): DuplexAudioEngine? {
    if (!sessionActive || generation != ticket) return null
    val engine = DuplexAudioEngine(appContext, captureRate, 24_000, hardwareAec, automaticGainControlEnabled = false)
    return runCatching {
        engine.start(
            scope = scope, enablePlayback = true,
            onCaptureFrame = { pcm, rms ->
                _inputAmplitude.value = rms
                val isCurrent = synchronized(engineLock) { duplexEngine === engine }
                if (sessionActive && liveReady && isCurrent && (includeMutedFrames || !engine.isMuted())) {
                    onUnmutedFrame(pcm, rms)
                }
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

internal fun VoiceModeSessionController.failSession(message: String) {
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
