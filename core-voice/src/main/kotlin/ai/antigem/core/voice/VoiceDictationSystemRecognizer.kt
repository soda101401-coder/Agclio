package ai.antigem.core.voice

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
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
    override fun onBufferReceived(buffer: ByteArray?) = Unit
    override fun onEvent(eventType: Int, params: Bundle?) = Unit

    override fun onRmsChanged(rmsdB: Float) {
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
        } else {
            reportError(if (zh()) "未检测到语音。" else "No speech detected.")
        }
    }

    override fun onError(error: Int) {
        if (!isCurrent()) return
        onErrorCode(error)
    }
}

private fun VoiceDictationController.startStandardSystemRecognizer(config: DictationRequestConfig) {
    mainHandler.post {
        if (activeConfig !== config) return@post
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
        val stopGate = OfflineSpeechStopGate()
        fun isCurrent() = activeConfig === config && speechRecognizer === recognizer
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

        runCatching { recognizer.startListening(intent) }.onFailure {
            finishSystemError(
                it.message?.takeIf { m -> m.isNotBlank() }
                    ?: if (zh()) "无法启动系统语音识别。" else "Unable to start system speech recognition."
            )
        }
    }
}

internal fun VoiceDictationController.startSystemRecognizer(config: DictationRequestConfig) {
    mainHandler.post {
        if (activeConfig !== config) return@post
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
        fun fallbackToStandardOrError(message: String) {
            if (activeConfig !== config) return
            releaseSystemRecognizer()
            if (SpeechRecognizer.isRecognitionAvailable(appContext)) {
                startStandardSystemRecognizer(config)
            } else {
                finishNeedsModelSetup()
            }
        }
        val recognizer = runCatching { createOfflineSpeechRecognizer(appContext) }.getOrElse {
            fallbackToStandardOrError(
                if (zh()) "此设备没有可用的 Android 离线语音服务，请在语音设置中下载离线语言包或启用本地 SenseVoice。"
                else "This device has no available Android offline speech service. Download an offline pack or enable local SenseVoice in Voice settings."
            )
            return@post
        }
        speechRecognizer = recognizer
        val intent = offlineSpeechIntent(language)
        val stopGate = OfflineSpeechStopGate()
        var preparing = true
        fun isCurrent() = activeConfig === config && speechRecognizer === recognizer
        fun stopReadyRecognizer() = stopRecognizerOrError(recognizer)
        stopSystemListening = {
            if (isCurrent() && stopGate.requestStop()) stopReadyRecognizer()
        }
        fun onReady() {
            if (isCurrent() && stopGate.ready()) stopReadyRecognizer()
        }
        fun beginListening() {
            if (!preparing || !isCurrent()) return
            preparing = false
            clearSpeechPreparationTimeout()
            if (appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                finishSystemError(if (zh()) "需要麦克风权限。" else "Microphone permission is required.")
                return
            }
            runCatching { recognizer.startListening(intent) }.onFailure {
                fallbackToStandardOrError(
                    it.message?.takeIf { m -> m.isNotBlank() }
                        ?: if (zh()) "无法启动 Android 离线语音识别。" else "Unable to start Android offline speech recognition."
                )
            }
        }

        recognizer.setRecognitionListener(
            buildRecognitionListener(
                isCurrent = ::isCurrent,
                stopGate = stopGate,
                onReady = ::onReady,
                onErrorCode = { error ->
                    if (preparing) {
                        if (error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ||
                            error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
                            error == SpeechRecognizer.ERROR_CLIENT ||
                            error == SpeechRecognizer.ERROR_SERVER_DISCONNECTED
                        ) {
                            preparing = false
                            fallbackToStandardOrError(mapRecognizerError(error))
                        } else {
                            finishSystemError(mapRecognizerError(error))
                        }
                    } else {
                        val fallbackText = _state.value.partialText.trim()
                        val finalCallback = onFinalCallback
                        cleanupRecognizer()
                        if (error == SpeechRecognizer.ERROR_NO_MATCH && fallbackText.isNotEmpty()) {
                            _state.value = DictationState(isRecording = false, partialText = fallbackText)
                            finalCallback?.invoke(fallbackText)
                        } else {
                            reportError(mapRecognizerError(error))
                        }
                    }
                }
            )
        )

        val timeout = Runnable {
            if (preparing && isCurrent()) {
                preparing = false
                fallbackToStandardOrError(
                    if (zh()) "Android 离线语音服务无响应，请下载离线语言包或在语音设置中启用本地 SenseVoice。"
                    else "Android's offline speech service did not respond. Download an offline pack or enable local SenseVoice in Voice settings."
                )
            }
        }
        speechPreparationTimeout = timeout
        mainHandler.postDelayed(timeout, OFFLINE_SPEECH_SUPPORT_TIMEOUT_MS)
        runCatching {
            recognizer.checkRecognitionSupport(intent, appContext.mainExecutor, object : RecognitionSupportCallback {
                override fun onSupportResult(result: RecognitionSupport) {
                    if (!preparing || !isCurrent()) return
                    when (offlineSpeechStatus(language, result)) {
                        SpeechPackPhase.AVAILABLE, SpeechPackPhase.SCHEDULED -> {
                            preparing = false
                            fallbackToStandardOrError(mapRecognizerError(SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE))
                        }
                        SpeechPackPhase.UNSUPPORTED -> {
                            preparing = false
                            fallbackToStandardOrError(mapRecognizerError(SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED))
                        }
                        else -> beginListening()
                    }
                }

                override fun onError(error: Int) {
                    if (!preparing || !isCurrent()) return
                    // Older offline engines may not expose an inventory, but the service is bound.
                    if (error == SpeechRecognizer.ERROR_CANNOT_CHECK_SUPPORT) {
                        beginListening()
                    } else if (error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ||
                        error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
                        error == SpeechRecognizer.ERROR_CLIENT ||
                        error == SpeechRecognizer.ERROR_SERVER_DISCONNECTED
                    ) {
                        preparing = false
                        fallbackToStandardOrError(mapRecognizerError(error))
                    } else {
                        finishSystemError(mapRecognizerError(error))
                    }
                }
            })
        }.onFailure {
            preparing = false
            fallbackToStandardOrError(
                it.message?.takeIf { m -> m.isNotBlank() }
                    ?: if (zh()) "无法检查 Android 离线语音支持。" else "Unable to check Android offline speech support."
            )
        }
    }
}

private fun VoiceDictationController.clearSpeechPreparationTimeout() {
    speechPreparationTimeout?.let(mainHandler::removeCallbacks)
    speechPreparationTimeout = null
}

internal fun VoiceDictationController.releaseSystemRecognizer() {
    clearSpeechPreparationTimeout()
    stopSystemListening = null
    val owner = speechRecognizer
    speechRecognizer = null
    owner?.let(::destroyRecognizerOnMain)
}

internal fun VoiceDictationController.cleanupRecognizer() {
    activeConfig = null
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
