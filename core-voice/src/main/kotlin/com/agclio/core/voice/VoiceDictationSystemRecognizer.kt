package com.agclio.core.voice

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import kotlinx.coroutines.flow.update

private fun VoiceDictationController.destroyRecognizerOnMain(recognizer: SpeechRecognizer) {
    val action = {
        // Android destroy already cancels the service session.
        runCatching { recognizer.destroy() }
        Unit
    }
    if (Looper.myLooper() == Looper.getMainLooper()) action()
    else mainHandler.post(action)
}


private fun VoiceDictationController.stopRecognizerOrError(recognizer: SpeechRecognizer) {
    runCatching { recognizer.stopListening() }.onFailure {
        finishSystemError(
            it.message?.takeIf { m -> m.isNotBlank() }
                ?: if (zh()) "无法停止语音识别。" else "Unable to stop speech recognition."
        )
    }
}

private fun VoiceDictationController.buildRecognitionListener(
    isCurrent: () -> Boolean,
    stopGate: OfflineSpeechStopGate,
    onReady: () -> Unit,
    onErrorCode: (Int) -> Unit,
): RecognitionListener = object : RecognitionListener {
    override fun onReadyForSpeech(params: Bundle?) = onReady()
    override fun onBeginningOfSpeech() = onReady()
    override fun onBufferReceived(buffer: ByteArray?) {
        if (isCurrent() && buffer != null && buffer.isNotEmpty()) {
            stopGate.observedAudio()
            onReady()
        }
    }
    override fun onEvent(eventType: Int, params: Bundle?) = Unit

    override fun onRmsChanged(rmsdB: Float) {
        if (!isCurrent()) return
        // Some Android recognition engines send live audio levels before onReadyForSpeech.
        // That is real capture evidence, not a reason to tear down and restart at 8 seconds.
        stopGate.observedAudio()
        onReady()
        if (!isCurrent()) return
        val normalized = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
        _amplitudeFlow.value = normalized
    }

    override fun onEndOfSpeech() {
        if (!isCurrent()) return
        stopGate.ended()
        _amplitudeFlow.value = 0f
    }

    override fun onPartialResults(partialResults: Bundle?) {
        if (!isCurrent()) return
        onReady()
        if (!isCurrent()) return
        val text = partialResults
            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            ?.firstOrNull()
            ?.trim()
            .orEmpty()
        if (text.isNotEmpty()) {
            _state.update { it.copy(partialText = text) }
            onPartialCallback?.invoke(text)
        }
    }

    override fun onResults(results: Bundle?) {
        if (!isCurrent()) return
        val text = results
            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            ?.firstOrNull()
            ?.trim()
            .orEmpty()
        val finalCallback = onFinalCallback
        cleanupRecognizer()
        _state.value = DictationState(isRecording = false, partialText = text)
        if (text.isNotEmpty()) {
            finalCallback?.invoke(text)
        } else if (!stopGate.stopWasRequested()) {
            reportError(if (zh()) "未检测到语音。" else "No speech detected.")
        }
    }

    override fun onError(error: Int) {
        if (!isCurrent()) return
        onErrorCode(error)
    }
}

private fun VoiceDictationController.ownsSystemAttempt(config: DictationRequestConfig, gate: OfflineSpeechStopGate) =
    activeConfig === config && systemStopGate === gate

internal fun VoiceDictationController.finishStoppedSystemRecognition(config: DictationRequestConfig, gate: OfflineSpeechStopGate) {
    if (!ownsSystemAttempt(config, gate)) return
    cleanupRecognizer()
    _amplitudeFlow.value = 0f
    // This is an intentional stop, not a no-speech error that can restart Voice Mode.
    _state.value = DictationState(isRecording = false, partialText = _state.value.partialText)
}

private fun VoiceDictationController.startStandardSystemRecognizer(config: DictationRequestConfig, stopGate: OfflineSpeechStopGate) {
    mainHandler.post {
        if (!ownsSystemAttempt(config, stopGate)) return@post
        if (stopGate.stopWasRequested()) {
            finishStoppedSystemRecognition(config, stopGate)
            return@post
        }
        if (appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            finishSystemError(if (zh()) "需要麦克风权限。" else "Microphone permission is required.")
            return@post
        }
        if (!SpeechRecognizer.isRecognitionAvailable(appContext)) {
            finishNeedsModelSetup()
            return@post
        }
        val recognizer = runCatching { SpeechRecognizer.createSpeechRecognizer(appContext) }.getOrElse {
            finishNeedsModelSetup()
            return@post
        }
        speechRecognizer = recognizer
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            val trimmedLang = config.language.trim()
            if (trimmedLang.isNotEmpty()) {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, trimmedLang)
            }
        }
        fun isCurrent() = ownsSystemAttempt(config, stopGate) && speechRecognizer === recognizer
        fun stopReadyRecognizer() = stopRecognizerOrError(recognizer)
        stopSystemListening = {
            if (isCurrent() && stopGate.requestStop()) stopReadyRecognizer()
        }
        fun onReady() {
            if (isCurrent() && stopGate.ready()) stopReadyRecognizer()
        }

        recognizer.setRecognitionListener(
            buildRecognitionListener(
                isCurrent = ::isCurrent,
                stopGate = stopGate,
                onReady = ::onReady,
                onErrorCode = { error ->
                    val fallbackText = _state.value.partialText.trim()
                    val finalCallback = onFinalCallback
                    cleanupRecognizer()
                    if (error == SpeechRecognizer.ERROR_NO_MATCH && fallbackText.isNotEmpty()) {
                        _state.value = DictationState(isRecording = false, partialText = fallbackText)
                        finalCallback?.invoke(fallbackText)
                    } else if (stopGate.stopWasRequested()) {
                        _amplitudeFlow.value = 0f
                        _state.value = DictationState(isRecording = false, partialText = fallbackText)
                    } else if (error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ||
                        error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED
                    ) {
                        _state.value = DictationState(isRecording = false, error = null, needsVoiceModelSetup = true)
                    } else {
                        reportError(mapRecognizerError(error))
                    }
                }
            )
        )

        runCatching { stopGate.startListening { recognizer.startListening(intent) } }.onSuccess { started ->
            if (!started) finishStoppedSystemRecognition(config, stopGate)
        }.onFailure {
            if (stopGate.stopWasRequested()) finishStoppedSystemRecognition(config, stopGate)
            else finishSystemError(
                it.message?.takeIf { m -> m.isNotBlank() }
                    ?: if (zh()) "无法启动系统语音识别。" else "Unable to start system speech recognition."
            )
        }
    }
}

internal fun VoiceDictationController.startSystemRecognizer(config: DictationRequestConfig, stopGate: OfflineSpeechStopGate) {
    mainHandler.post {
        if (!ownsSystemAttempt(config, stopGate)) return@post
        if (stopGate.stopWasRequested()) {
            finishStoppedSystemRecognition(config, stopGate)
            return@post
        }
        val language = offlineSpeechLanguage(config.language)
        if (language == null) {
            finishSystemError(
                if (zh()) "离线语音语言标签无效，请使用如 zh-CN 或 en-US 的格式。"
                else "Invalid offline speech language. Use a language tag such as zh-CN or en-US."
            )
            return@post
        }
        if (appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            finishSystemError(if (zh()) "需要麦克风权限。" else "Microphone permission is required.")
            return@post
        }
        fun fallbackToStandardOrError(reason: String) {
            if (!ownsSystemAttempt(config, stopGate)) return
            if (stopGate.stopWasRequested()) {
                finishStoppedSystemRecognition(config, stopGate)
                return
            }
            if (!stopGate.canReplaceBeforeCapture()) {
                finishSystemError(reason)
                return
            }
            releaseSystemRecognizer()
            // Ordinary Android recognition may stream microphone audio to a server.
            // Only AUTO permits the existing fallback, and never after recording began.
            if (config.permitsStandardSystemFallback && stopGate.prepareReplacement()) {
                startStandardSystemRecognizer(config, stopGate)
            } else if (stopGate.stopWasRequested()) {
                finishStoppedSystemRecognition(config, stopGate)
            } else {
                finishNeedsModelSetup(reason)
            }
        }
        val recognizer = runCatching { createOfflineSpeechRecognizer(appContext) }.getOrElse {
            if (it is SecurityException) {
                finishSystemError(if (zh()) "需要麦克风权限。" else "Microphone permission is required.")
                return@post
            }
            val reason = if (zh()) "无法创建 Android 离线语音识别服务。"
                else "Unable to create the Android offline speech recognizer."
            fallbackToStandardOrError(
                it.message?.takeIf { message -> message.isNotBlank() }?.let { message -> "$reason $message" } ?: reason
            )
            return@post
        }
        speechRecognizer = recognizer
        val intent = offlineSpeechIntent(language)
        fun isCurrent() = ownsSystemAttempt(config, stopGate) && speechRecognizer === recognizer
        fun stopReadyRecognizer() = stopRecognizerOrError(recognizer)
        stopSystemListening = {
            if (isCurrent() && stopGate.requestStop()) stopReadyRecognizer()
        }
        fun onReady() {
            if (!isCurrent()) return
            clearSpeechReadinessTimeout()
            if (stopGate.ready()) stopReadyRecognizer()
        }

        recognizer.setRecognitionListener(
            buildRecognitionListener(
                isCurrent = ::isCurrent,
                stopGate = stopGate,
                onReady = ::onReady,
                onErrorCode = { error ->
                    val fallbackText = _state.value.partialText.trim()
                    val finalCallback = onFinalCallback
                    when {
                        error == SpeechRecognizer.ERROR_NO_MATCH && fallbackText.isNotEmpty() -> {
                            cleanupRecognizer()
                            _state.value = DictationState(isRecording = false, partialText = fallbackText)
                            finalCallback?.invoke(fallbackText)
                        }
                        stopGate.stopWasRequested() -> finishStoppedSystemRecognition(config, stopGate)
                        stopGate.canReplaceBeforeCapture() &&
                            (error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ||
                                error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
                                error == SpeechRecognizer.ERROR_CLIENT ||
                                error == SpeechRecognizer.ERROR_SERVER_DISCONNECTED) ->
                            fallbackToStandardOrError(mapRecognizerError(error))
                        else -> finishSystemError(mapRecognizerError(error))
                    }
                },
            )
        )

        // The microphone intent is the real capability request. Support/download inventory stays
        // in Settings, never blocks a microphone click, and is not cached as authorization.
        // This timeout watches actual start readiness, not a preflight service query.
        val watchdog = Runnable {
            if (isCurrent() && stopGate.awaitingReadiness()) {
                if (stopGate.stopWasRequested()) finishStoppedSystemRecognition(config, stopGate)
                else finishSystemError(
                    if (zh()) "Android 离线语音识别启动超时。"
                    else "Android offline speech recognition did not start."
                )
            }
        }
        if (appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            finishSystemError(if (zh()) "需要麦克风权限。" else "Microphone permission is required.")
            return@post
        }
        speechReadinessTimeout = watchdog
        mainHandler.postDelayed(watchdog, OFFLINE_SPEECH_SUPPORT_TIMEOUT_MS)
        runCatching { stopGate.startListening { recognizer.startListening(intent) } }.onSuccess { started ->
            if (!started) finishStoppedSystemRecognition(config, stopGate)
        }.onFailure {
            if (it is SecurityException) {
                finishSystemError(if (zh()) "需要麦克风权限。" else "Microphone permission is required.")
            } else {
                fallbackToStandardOrError(
                    it.message?.takeIf { message -> message.isNotBlank() }
                        ?: if (zh()) "无法启动离线语音识别。" else "Unable to start offline speech recognition."
                )
            }
        }
    }
}

private fun VoiceDictationController.clearSpeechReadinessTimeout() {
    speechReadinessTimeout?.let(mainHandler::removeCallbacks)
    speechReadinessTimeout = null
}

internal fun VoiceDictationController.releaseSystemRecognizer() {
    clearSpeechReadinessTimeout()
    stopSystemListening = null
    val owner = speechRecognizer
    speechRecognizer = null
    owner?.let(::destroyRecognizerOnMain)
}

internal fun VoiceDictationController.cleanupRecognizer() {
    activeConfig = null
    systemStopGate = null
    releaseSystemRecognizer()
}


private fun VoiceDictationController.mapRecognizerError(code: Int): String = when (code) {
    SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ->
        if (zh()) "当前设备不支持该离线语音语言，请在语音设置中启用本地 SenseVoice 或云端 STT。"
        else "This device does not support that offline speech language. Enable local SenseVoice or cloud STT in Voice settings."
    SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
        if (zh()) "未下载该离线语音语言包，请在系统「语音」设置中下载或启用本地 SenseVoice。"
        else "Download this language in Voice & Speech before using offline recognition, or enable local SenseVoice."
    SpeechRecognizer.ERROR_AUDIO ->
        if (zh()) "音频录制出错。" else "Audio recording error."
    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
        if (zh()) "需要麦克风权限。" else "Microphone permission is required."
    SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
        if (zh()) "语音识别网络错误，请检查网络或切换至本地 SenseVoice。"
        else "Network error during speech recognition."
    SpeechRecognizer.ERROR_NO_MATCH ->
        if (zh()) "未检测到语音。" else "No speech detected."
    SpeechRecognizer.ERROR_RECOGNIZER_BUSY ->
        if (zh()) "语音识别服务正忙，请稍后重试。" else "Speech recognizer is busy."
    SpeechRecognizer.ERROR_CLIENT, SpeechRecognizer.ERROR_SERVER_DISCONNECTED ->
        if (zh()) "Android 离线语音服务无响应，请下载离线语言包或在语音设置中启用本地 SenseVoice。"
        else "Android's offline speech service is not responding. Check Voice & Speech or enable local SenseVoice."
    SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
        if (zh()) "听写超时，未检测到语音。" else "Listening timed out."
    else ->
        if (zh()) "语音识别错误 ($code)。" else "Speech recognition error ($code)."
}
