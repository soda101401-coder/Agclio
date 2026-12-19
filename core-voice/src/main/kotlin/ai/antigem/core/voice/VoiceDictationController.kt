package ai.antigem.core.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.SpeechRecognizer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

data class DictationRequestConfig(
    val provider: SttProviderKind,
    val baseUrl: String,
    val model: String,
    val apiKeySlot: VoiceCredentialSlot,
    val language: String,
    val promptHint: String,
    val hardwareAecEnabled: Boolean,
    val autoStopOnSilence: Boolean = false,
    val allowAutoFallback: Boolean = false
)

/**
 * Controls push-to-talk / toggle voice dictation for chat input and cascaded Voice Mode.
 * Supports on-device Android SpeechRecognizer, Antigravity Hub native transcription,
 * Claude Code native streaming dictation, and OpenAI-compatible /audio/transcriptions.
 */
class VoiceDictationController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val resolveClaudeAccessToken: suspend () -> Result<String> = {
        Result.failure(IllegalStateException("Claude Code OAuth is not configured."))
    },
    private val transcribeViaAgyHub: (suspend (wavBytes: ByteArray, language: String) -> Result<String>)? = null,
    private val resolveAutoConfig: ((autoStopOnSilence: Boolean) -> DictationRequestConfig)? = null,
    private val resolveFallbackConfig: ((autoStopOnSilence: Boolean) -> DictationRequestConfig)? = null
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioClient = OpenAiAudioClient()
    private val claudeVoiceClient = ClaudeVoiceClient()

    private val _state = MutableStateFlow(DictationState())
    val state: StateFlow<DictationState> = _state.asStateFlow()

    private var speechRecognizer: SpeechRecognizer? = null
    private var stopSystemListening: (() -> Unit)? = null
    private var speechPreparationTimeout: Runnable? = null
    private var audioEngine: DuplexAudioEngine? = null
    private var pcmBuffer: ByteArrayOutputStream? = null
    @Volatile private var activeConfig: DictationRequestConfig? = null
    private var transcribeJob: Job? = null
    @Volatile private var claudePendingText = ""
    @Volatile private var claudeCommittedText = ""
    @Volatile private var claudeStopping = false

    private var onPartialCallback: ((String) -> Unit)? = null
    private var onFinalCallback: ((String) -> Unit)? = null
    private var onErrorCallback: ((String) -> Unit)? = null

    private var sawSpeechActivity = false
    private var silenceFrames = 0

    fun start(
        onPartial: (String) -> Unit,
        onFinal: (String) -> Unit,
        onError: (String) -> Unit = {}
    ) {
        VoicePreferences.init(appContext)
        val s = VoicePreferences.settings.value
        val config = if (s.dictationProvider == SttProviderKind.AUTO) {
            resolveAutoConfig?.invoke(false) ?: DictationRequestConfig(
                provider = SttProviderKind.SYSTEM_OFFLINE,
                baseUrl = s.dictationBaseUrl,
                model = s.dictationModel,
                apiKeySlot = VoiceCredentialSlot.DICTATION_STT,
                language = s.dictationLanguage,
                promptHint = s.dictationPromptHint,
                hardwareAecEnabled = s.hardwareAecEnabled,
                autoStopOnSilence = false,
                allowAutoFallback = true
            )
        } else {
            DictationRequestConfig(
                provider = s.dictationProvider,
                baseUrl = s.dictationBaseUrl,
                model = s.dictationModel,
                apiKeySlot = VoiceCredentialSlot.DICTATION_STT,
                language = s.dictationLanguage,
                promptHint = s.dictationPromptHint,
                hardwareAecEnabled = s.hardwareAecEnabled,
                autoStopOnSilence = false
            )
        }
        startWithConfig(config, onPartial, onFinal, onError)
    }

    internal fun startWithConfig(
        config: DictationRequestConfig,
        onPartial: (String) -> Unit,
        onFinal: (String) -> Unit,
        onError: (String) -> Unit = {}
    ) {
        cancel()
        activeConfig = config
        onPartialCallback = onPartial
        onFinalCallback = onFinal
        onErrorCallback = onError
        sawSpeechActivity = false
        silenceFrames = 0

        _state.value = DictationState(isRecording = true, partialText = "", amplitude = 0f, error = null)

        when (config.provider) {
            SttProviderKind.AUTO -> {
                val resolved = resolveAutoConfig?.invoke(config.autoStopOnSilence)
                    ?.takeIf { it.provider != SttProviderKind.AUTO }
                    ?: config.copy(provider = SttProviderKind.SYSTEM_OFFLINE, allowAutoFallback = false)
                activeConfig = resolved
                when (resolved.provider) {
                    SttProviderKind.SYSTEM_OFFLINE -> startSystemRecognizer(resolved)
                    SttProviderKind.AGY_NATIVE -> startBufferedCapture(resolved)
                    SttProviderKind.CLAUDE_NATIVE -> startClaudeCapture(resolved)
                    SttProviderKind.OPENAI_COMPATIBLE -> startBufferedCapture(resolved)
                    SttProviderKind.AUTO -> startSystemRecognizer(resolved.copy(provider = SttProviderKind.SYSTEM_OFFLINE))
                }
            }
            SttProviderKind.SYSTEM_OFFLINE -> startSystemRecognizer(config)
            SttProviderKind.AGY_NATIVE -> startBufferedCapture(config)
            SttProviderKind.CLAUDE_NATIVE -> startClaudeCapture(config)
            SttProviderKind.OPENAI_COMPATIBLE -> startBufferedCapture(config)
        }
    }

    fun stop() {
        val config = activeConfig ?: run {
            _state.value = _state.value.copy(isRecording = false, amplitude = 0f)
            return
        }
        when (config.provider) {
            SttProviderKind.AUTO,
            SttProviderKind.SYSTEM_OFFLINE -> {
                mainHandler.post {
                    if (activeConfig !== config) return@post
                    stopSystemListening?.invoke()
                }
            }

            SttProviderKind.CLAUDE_NATIVE -> finalizeClaudeCapture(config)
            SttProviderKind.AGY_NATIVE,
            SttProviderKind.OPENAI_COMPATIBLE -> finalizeBufferedCapture(config)
        }
    }

    fun cancel() {
        transcribeJob?.cancel()
        transcribeJob = null
        activeConfig = null
        onPartialCallback = null
        onFinalCallback = null
        onErrorCallback = null

        stopAudioEngine()
        pcmBuffer = null
        claudeVoiceClient.disconnect()
        claudePendingText = ""
        claudeCommittedText = ""
        claudeStopping = false

        releaseSystemRecognizer()
        _state.value = DictationState(isRecording = false)
    }

    fun release() {
        cancel()
    }

    private fun destroyRecognizerOnMain(recognizer: SpeechRecognizer) {
        val action = {
            // Android destroy already cancels the service session.
            runCatching { recognizer.destroy() }
            Unit
        }
        if (Looper.myLooper() == Looper.getMainLooper()) action()
        else mainHandler.post(action)
    }

    private fun tryAutoFallback(failed: DictationRequestConfig): Boolean {
        if (!failed.allowAutoFallback) return false
        val fallback = resolveFallbackConfig?.invoke(failed.autoStopOnSilence)
            ?.takeIf { it.provider != failed.provider && it.provider != SttProviderKind.AUTO }
            ?: return false
        val p = onPartialCallback ?: return false
        val f = onFinalCallback ?: return false
        val e = onErrorCallback ?: {}
        startWithConfig(fallback.copy(allowAutoFallback = false), p, f, e)
        return true
    }

    private fun startSystemRecognizer(config: DictationRequestConfig) {
        mainHandler.post {
            if (activeConfig !== config) return@post
            val language = offlineSpeechLanguage(config.language)
            if (language == null) {
                finishSystemError("Invalid offline speech language. Use a language tag such as zh-CN or en-US.")
                return@post
            }
            if (appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                finishSystemError("Microphone permission is required.")
                return@post
            }
            val recognizer = runCatching { createOfflineSpeechRecognizer(appContext) }.getOrElse {
                finishSystemError("This device has no available Android offline speech service.")
                return@post
            }
            speechRecognizer = recognizer
            val intent = offlineSpeechIntent(language)
            val stopGate = OfflineSpeechStopGate()
            var preparing = true
            fun isCurrent() = activeConfig === config && speechRecognizer === recognizer
            fun stopReadyRecognizer() {
                runCatching { recognizer.stopListening() }.onFailure {
                    finishSystemError(it.message ?: "Unable to stop speech recognition.")
                }
            }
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
                    finishSystemError("Microphone permission is required.")
                    return
                }
                runCatching { recognizer.startListening(intent) }.onFailure {
                    finishSystemError(it.message ?: "Unable to start Android offline speech recognition.")
                }
            }

            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) = onReady()
                override fun onBeginningOfSpeech() = onReady()
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEvent(eventType: Int, params: Bundle?) = Unit

                override fun onRmsChanged(rmsdB: Float) {
                    if (activeConfig !== config || speechRecognizer !== recognizer) return
                    val normalized = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                    _state.value = _state.value.copy(amplitude = normalized)
                }

                override fun onEndOfSpeech() {
                    if (!isCurrent()) return
                    stopGate.ended()
                    _state.value = _state.value.copy(amplitude = 0f)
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
                        _state.value = _state.value.copy(partialText = text)
                        onPartialCallback?.invoke(text)
                    }
                }

                override fun onResults(results: Bundle?) {
                    if (activeConfig !== config || speechRecognizer !== recognizer) return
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
                        reportError("No speech detected.")
                    }
                }

                override fun onError(error: Int) {
                    if (!isCurrent()) return
                    if (preparing) {
                        finishSystemError(mapRecognizerError(error))
                        return
                    }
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
            })

            val timeout = Runnable {
                if (preparing && isCurrent()) finishSystemError("Android's offline speech service did not respond.")
            }
            speechPreparationTimeout = timeout
            mainHandler.postDelayed(timeout, OFFLINE_SPEECH_SUPPORT_TIMEOUT_MS)
            runCatching {
                recognizer.checkRecognitionSupport(intent, appContext.mainExecutor, object : RecognitionSupportCallback {
                    override fun onSupportResult(result: RecognitionSupport) {
                        if (!preparing || !isCurrent()) return
                        when (offlineSpeechStatus(language, result)) {
                            SpeechPackPhase.AVAILABLE, SpeechPackPhase.SCHEDULED ->
                                finishSystemError(mapRecognizerError(SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE))
                            SpeechPackPhase.UNSUPPORTED ->
                                finishSystemError(mapRecognizerError(SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED))
                            else -> beginListening()
                        }
                    }

                    override fun onError(error: Int) {
                        if (!preparing || !isCurrent()) return
                        // Older offline engines may not expose an inventory, but the service is bound.
                        if (error == SpeechRecognizer.ERROR_CANNOT_CHECK_SUPPORT) beginListening()
                        else finishSystemError(mapRecognizerError(error))
                    }
                })
            }.onFailure {
                finishSystemError(it.message ?: "Unable to check Android offline speech support.")
            }
        }
    }

    private fun startClaudeCapture(config: DictationRequestConfig) {
        claudePendingText = ""
        claudeCommittedText = ""
        claudeStopping = false
        transcribeJob?.cancel()
        transcribeJob = scope.launch(Dispatchers.IO) {
            val tokenResult = resolveClaudeAccessToken()
            if (!isActive || activeConfig !== config) return@launch
            val token = tokenResult.getOrElse { err ->
                withContext(Dispatchers.Main.immediate) {
                    if (activeConfig === config && !tryAutoFallback(config)) {
                        reportError(err.message ?: "Claude sign-in required.")
                    }
                }
                return@launch
            }
            val lang = config.language.trim().ifEmpty { java.util.Locale.getDefault().language.ifEmpty { "en" } }
            claudeVoiceClient.connect(
                accessToken = token,
                language = lang,
                scope = scope,
                onEvent = { ev ->
                    if (activeConfig !== config) return@connect
                    when (ev) {
                        is ClaudeVoiceEvent.Partial -> {
                            val committed = claudeCommittedText
                            val seg = (if (committed.isNotEmpty() && ev.text.startsWith(committed)) {
                                ev.text.removePrefix(committed)
                            } else ev.text).trim()
                            if (seg.isNotBlank()) {
                                claudePendingText = seg
                                mainHandler.post {
                                    if (activeConfig === config) {
                                        _state.value = _state.value.copy(partialText = seg)
                                        onPartialCallback?.invoke(seg)
                                    }
                                }
                            }
                        }
                        is ClaudeVoiceEvent.Endpoint -> {
                            if (claudeStopping) return@connect
                            val done = claudePendingText
                            claudePendingText = ""
                            if (done.isNotBlank()) {
                                claudeCommittedText = (ev.text ?: "$claudeCommittedText $done").trim()
                                mainHandler.post {
                                    if (activeConfig === config) {
                                        if (config.autoStopOnSilence) {
                                            activeConfig = null
                                            stopAudioEngine()
                                            claudeVoiceClient.disconnect()
                                            _state.value = DictationState(isRecording = false, partialText = done)
                                        }
                                        onFinalCallback?.invoke(done)
                                    }
                                }
                            }
                        }
                        is ClaudeVoiceEvent.Error -> {
                            mainHandler.post {
                                if (activeConfig === config) {
                                    stopAudioEngine()
                                    claudeVoiceClient.disconnect()
                                    if (!tryAutoFallback(config)) {
                                        activeConfig = null
                                        reportError(ev.message)
                                    }
                                }
                            }
                        }
                    }
                },
                onClosed = {
                    mainHandler.post {
                        if (activeConfig !== config) return@post
                        if (claudeStopping) {
                            finishClaudeDelivery(config)
                        } else {
                            stopAudioEngine()
                            val trailing = claudePendingText.trim()
                            if (trailing.isNotEmpty()) {
                                finishClaudeDelivery(config)
                            } else {
                                activeConfig = null
                                reportError("Claude voice connection closed.")
                            }
                        }
                    }
                }
            )
            val engine = DuplexAudioEngine(
                context = appContext,
                captureSampleRate = CAPTURE_SAMPLE_RATE,
                playbackSampleRate = 24_000,
                hardwareAecEnabled = config.hardwareAecEnabled
            )
            audioEngine = engine
            runCatching {
                engine.start(
                    scope = scope,
                    enablePlayback = false,
                    onCaptureFrame = { frame, rms ->
                        if (activeConfig !== config || claudeStopping) return@start
                        claudeVoiceClient.sendAudioPcm(frame)
                        _state.value = _state.value.copy(amplitude = rms)
                    },
                    onError = { err ->
                        mainHandler.post {
                            if (activeConfig === config) {
                                activeConfig = null
                                stopAudioEngine()
                                claudeVoiceClient.disconnect()
                                reportError(err.message ?: "Audio recording failed.")
                            }
                        }
                    }
                )
            }.onFailure { err ->
                withContext(Dispatchers.Main.immediate) {
                    stopAudioEngine()
                    claudeVoiceClient.disconnect()
                    if (activeConfig === config) {
                        activeConfig = null
                        reportError(err.message ?: "Microphone capture could not start.")
                    }
                }
            }
        }
    }

    private fun finalizeClaudeCapture(config: DictationRequestConfig) {
        if (claudeStopping) return
        claudeStopping = true
        stopAudioEngine()
        _state.value = _state.value.copy(isRecording = false, amplitude = 0f)
        claudeVoiceClient.finish()
        transcribeJob?.cancel()
        transcribeJob = scope.launch {
            kotlinx.coroutines.delay(2_500L)
            withContext(Dispatchers.Main.immediate) { finishClaudeDelivery(config) }
        }
    }

    private fun finishClaudeDelivery(config: DictationRequestConfig) {
        if (activeConfig !== config) return
        activeConfig = null
        claudeStopping = false
        transcribeJob?.cancel()
        transcribeJob = null
        claudeVoiceClient.disconnect()
        val finalText = claudePendingText.ifBlank { claudeCommittedText }.trim()
        claudePendingText = ""
        claudeCommittedText = ""
        val finalCb = onFinalCallback
        val errCb = onErrorCallback
        if (finalText.isNotEmpty()) {
            _state.value = DictationState(isRecording = false, partialText = finalText)
            finalCb?.invoke(finalText)
        } else {
            val msg = "No speech recognized."
            _state.value = DictationState(isRecording = false, error = msg)
            errCb?.invoke(msg)
        }
    }

    private fun startBufferedCapture(config: DictationRequestConfig) {
        if (config.provider == SttProviderKind.AGY_NATIVE && transcribeViaAgyHub == null) {
            activeConfig = null
            reportError(AgyVoiceClient.formatFailureMessage(AgyVoiceFailureReason.MODEL_UNAVAILABLE))
            return
        }
        val buffer = ByteArrayOutputStream(CAPTURE_SAMPLE_RATE * 2 * 4)
        pcmBuffer = buffer
        val engine = DuplexAudioEngine(
            context = appContext,
            captureSampleRate = CAPTURE_SAMPLE_RATE,
            playbackSampleRate = 24_000,
            hardwareAecEnabled = config.hardwareAecEnabled
        )
        audioEngine = engine

        runCatching {
            engine.start(
                scope = scope,
                enablePlayback = false,
                onCaptureFrame = { frame, rms ->
                    if (activeConfig !== config) return@start
                    synchronized(buffer) {
                        if (buffer.size() >= MAX_CAPTURE_BYTES) {
                            mainHandler.post {
                                if (activeConfig === config) {
                                    stopAudioEngine()
                                    activeConfig = null
                                    pcmBuffer = null
                                    reportError("Recording too long. Try a shorter phrase.")
                                }
                            }
                            return@start
                        }
                        buffer.write(frame)
                    }
                    _state.value = _state.value.copy(amplitude = rms)
                    if (config.autoStopOnSilence) {
                        if (rms >= SPEECH_RMS_THRESHOLD) {
                            sawSpeechActivity = true
                            silenceFrames = 0
                        } else if (sawSpeechActivity) {
                            silenceFrames++
                            if (silenceFrames >= SILENCE_AUTO_STOP_FRAMES) {
                                sawSpeechActivity = false
                                silenceFrames = 0
                                mainHandler.post { if (activeConfig === config) finalizeBufferedCapture(config) }
                            }
                        }
                    }
                },
                onError = { err ->
                    mainHandler.post {
                        if (activeConfig === config) {
                            stopAudioEngine()
                            activeConfig = null
                            pcmBuffer = null
                            reportError(err.message ?: "Audio recording failed.")
                        }
                    }
                }
            )
        }.onFailure { err ->
            activeConfig = null
            pcmBuffer = null
            stopAudioEngine()
            reportError(err.message ?: "Microphone capture could not start.")
        }
    }

    private fun finalizeBufferedCapture(config: DictationRequestConfig) {
        val buffer = pcmBuffer ?: return
        pcmBuffer = null
        activeConfig = null
        stopAudioEngine()

        val pcmBytes = synchronized(buffer) { buffer.toByteArray() }
        if (pcmBytes.size < MIN_AUDIO_BYTES) {
            reportError("Recording was too short.")
            return
        }

        _state.value = _state.value.copy(isRecording = false, amplitude = 0f)
        val finalCallback = onFinalCallback
        val errorCallback = onErrorCallback

        transcribeJob?.cancel()
        transcribeJob = scope.launch(Dispatchers.IO) {
            val wav = WavEncoder.encodePcm16ToWav(pcmBytes, sampleRate = CAPTURE_SAMPLE_RATE, channels = 1)
            val result = when (config.provider) {
                SttProviderKind.AGY_NATIVE -> {
                    val hubTranscriber = transcribeViaAgyHub
                    val primary = if (hubTranscriber == null) {
                        Result.failure(
                            IllegalStateException(
                                AgyVoiceClient.formatFailureMessage(AgyVoiceFailureReason.MODEL_UNAVAILABLE)
                            )
                        )
                    } else {
                        hubTranscriber(wav, config.language)
                    }
                    if (primary.isFailure && config.allowAutoFallback) {
                        val fallback = resolveFallbackConfig?.invoke(config.autoStopOnSilence)
                        if (fallback != null && fallback.provider == SttProviderKind.OPENAI_COMPATIBLE) {
                            val apiKey = VoicePreferences.getApiKey(appContext, fallback.apiKeySlot)
                            audioClient.transcribe(
                                baseUrl = fallback.baseUrl,
                                apiKey = apiKey,
                                model = fallback.model,
                                wavBytes = wav,
                                language = fallback.language,
                                prompt = fallback.promptHint
                            )
                        } else {
                            primary
                        }
                    } else {
                        primary
                    }
                }
                else -> {
                    val apiKey = VoicePreferences.getApiKey(appContext, config.apiKeySlot)
                    audioClient.transcribe(
                        baseUrl = config.baseUrl,
                        apiKey = apiKey,
                        model = config.model,
                        wavBytes = wav,
                        language = config.language,
                        prompt = config.promptHint
                    )
                }
            }
            if (!isActive) return@launch
            withContext(Dispatchers.Main.immediate) {
                result.onSuccess { text ->
                    val cleaned = text.trim()
                    if (cleaned.isBlank()) {
                        val msg = "No speech recognized."
                        _state.value = DictationState(isRecording = false, error = msg)
                        errorCallback?.invoke(msg)
                    } else {
                        _state.value = DictationState(isRecording = false, partialText = cleaned)
                        finalCallback?.invoke(cleaned)
                    }
                }.onFailure { err ->
                    val msg = if (config.provider == SttProviderKind.AGY_NATIVE) {
                        AgyVoiceClient.formatFailureMessage(
                            reason = AgyVoiceFailureReason.UNSPECIFIED,
                            rawMessage = err.message.orEmpty(),
                            throwable = err
                        )
                    } else {
                        err.message?.takeIf { it.isNotBlank() } ?: "Transcription request failed."
                    }
                    _state.value = DictationState(isRecording = false, error = msg)
                    errorCallback?.invoke(msg)
                }
            }
        }
    }

    private fun stopAudioEngine() {
        audioEngine?.stop()
        audioEngine = null
    }

    private fun clearSpeechPreparationTimeout() {
        speechPreparationTimeout?.let(mainHandler::removeCallbacks)
        speechPreparationTimeout = null
    }

    private fun releaseSystemRecognizer() {
        clearSpeechPreparationTimeout()
        stopSystemListening = null
        val owner = speechRecognizer
        speechRecognizer = null
        owner?.let(::destroyRecognizerOnMain)
    }

    private fun cleanupRecognizer() {
        activeConfig = null
        releaseSystemRecognizer()
    }

    private fun finishSystemError(message: String) {
        cleanupRecognizer()
        reportError(message)
    }

    private fun reportError(message: String) {
        val errCb = onErrorCallback
        _state.value = DictationState(isRecording = false, amplitude = 0f, error = message)
        errCb?.invoke(message)
    }

    private fun mapRecognizerError(code: Int): String = when (code) {
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> "This device does not support that offline speech language."
        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "Download this language in Voice & Speech before using offline recognition."
        SpeechRecognizer.ERROR_AUDIO -> "Audio recording error."
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission is required."
        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Network error during speech recognition."
        SpeechRecognizer.ERROR_NO_MATCH -> "No speech detected."
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Speech recognizer is busy."
        SpeechRecognizer.ERROR_CLIENT, SpeechRecognizer.ERROR_SERVER_DISCONNECTED ->
            "Android's offline speech service is not responding. Check Voice & Speech and try again."
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Listening timed out."
        else -> "Speech recognition error ($code)."
    }

    companion object {
        private const val CAPTURE_SAMPLE_RATE = 16_000
        private const val MAX_CAPTURE_BYTES = CAPTURE_SAMPLE_RATE * 2 * 120
        private const val MIN_AUDIO_BYTES = 3_200 // ~100ms at 16kHz PCM16
        private const val SPEECH_RMS_THRESHOLD = 0.03f
        private const val SILENCE_AUTO_STOP_FRAMES = 60 // ~1.2s of 20ms frames
    }
}
