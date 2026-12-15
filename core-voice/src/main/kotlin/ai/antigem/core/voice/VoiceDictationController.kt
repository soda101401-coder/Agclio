package ai.antigem.core.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.isActive
import java.io.ByteArrayOutputStream
import java.util.Locale

internal data class DictationRequestConfig(
    val provider: SttProviderKind,
    val baseUrl: String,
    val model: String,
    val apiKeySlot: VoiceCredentialSlot,
    val language: String,
    val promptHint: String,
    val hardwareAecEnabled: Boolean,
    val autoStopOnSilence: Boolean = false
)

/**
 * Controls push-to-talk / toggle voice dictation for chat input and cascaded Voice Mode.
 * Supports on-device Android SpeechRecognizer (on-device only) and OpenAI-compatible
 * /audio/transcriptions endpoints.
 */
class VoiceDictationController(
    private val context: Context,
    private val scope: CoroutineScope
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioClient = OpenAiAudioClient()

    private val _state = MutableStateFlow(DictationState())
    val state: StateFlow<DictationState> = _state.asStateFlow()

    private var speechRecognizer: SpeechRecognizer? = null
    private var audioEngine: DuplexAudioEngine? = null
    private var pcmBuffer: ByteArrayOutputStream? = null
    @Volatile private var activeConfig: DictationRequestConfig? = null
    private var transcribeJob: Job? = null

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
        val config = DictationRequestConfig(
            provider = s.dictationProvider,
            baseUrl = s.dictationBaseUrl,
            model = s.dictationModel,
            apiKeySlot = VoiceCredentialSlot.DICTATION_STT,
            language = s.dictationLanguage,
            promptHint = s.dictationPromptHint,
            hardwareAecEnabled = s.hardwareAecEnabled,
            autoStopOnSilence = false
        )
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
            SttProviderKind.SYSTEM_OFFLINE -> startSystemRecognizer(config)
            SttProviderKind.OPENAI_COMPATIBLE -> startOpenAiCapture(config)
        }
    }

    fun stop() {
        val config = activeConfig ?: run {
            _state.value = _state.value.copy(isRecording = false, amplitude = 0f)
            return
        }
        when (config.provider) {
            SttProviderKind.SYSTEM_OFFLINE -> {
                mainHandler.post {
                    if (activeConfig !== config) return@post
                    runCatching { speechRecognizer?.stopListening() }
                }
            }

            SttProviderKind.OPENAI_COMPATIBLE -> finalizeOpenAiCapture(config)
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

        val previous = speechRecognizer
        speechRecognizer = null
        if (previous != null) {
            runCatching { previous.cancel() }
            runCatching { previous.destroy() }
        }
        _state.value = DictationState(isRecording = false)
    }

    fun release() {
        cancel()
    }

    private fun startSystemRecognizer(config: DictationRequestConfig) {
        mainHandler.post {
            if (activeConfig !== config) return@post
            if (!SpeechRecognizer.isOnDeviceRecognitionAvailable(appContext)) {
                reportError("System speech recognition is unavailable on this device.")
                return@post
            }
            val recognizer = runCatching { SpeechRecognizer.createOnDeviceSpeechRecognizer(appContext) }
                .getOrElse { reportError("Offline recognition unavailable."); return@post }
            speechRecognizer = recognizer

            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) = Unit
                override fun onBeginningOfSpeech() = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEvent(eventType: Int, params: Bundle?) = Unit

                override fun onRmsChanged(rmsdB: Float) {
                    if (activeConfig !== config || speechRecognizer !== recognizer) return
                    val normalized = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                    _state.value = _state.value.copy(amplitude = normalized)
                }

                override fun onEndOfSpeech() {
                    if (activeConfig !== config || speechRecognizer !== recognizer) return
                    _state.value = _state.value.copy(amplitude = 0f)
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    if (activeConfig !== config || speechRecognizer !== recognizer) return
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
                    if (activeConfig !== config || speechRecognizer !== recognizer) return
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

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                val lang = config.language.trim().ifEmpty { Locale.getDefault().toLanguageTag() }
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            }
            runCatching { recognizer.startListening(intent) }
                .onFailure { err ->
                    cleanupRecognizer()
                    reportError(err.message ?: "Unable to start speech recognition.")
                }
        }
    }

    private fun startOpenAiCapture(config: DictationRequestConfig) {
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
                                mainHandler.post { if (activeConfig === config) finalizeOpenAiCapture(config) }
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
            stopAudioEngine()
            reportError(err.message ?: "Microphone capture could not start.")
        }
    }

    private fun finalizeOpenAiCapture(config: DictationRequestConfig) {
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
        val apiKey = VoicePreferences.getApiKey(appContext, config.apiKeySlot)

        transcribeJob?.cancel()
        transcribeJob = scope.launch(Dispatchers.IO) {
            val wav = WavEncoder.encodePcm16ToWav(pcmBytes, sampleRate = CAPTURE_SAMPLE_RATE, channels = 1)
            val result = audioClient.transcribe(
                baseUrl = config.baseUrl,
                apiKey = apiKey,
                model = config.model,
                wavBytes = wav,
                language = config.language,
                prompt = config.promptHint
            )
            if (!isActive) return@launch
            withContext(Dispatchers.Main.immediate) {
                result.onSuccess { text ->
                    if (text.isBlank()) {
                        val msg = "No speech recognized."
                        _state.value = DictationState(isRecording = false, error = msg)
                        errorCallback?.invoke(msg)
                    } else {
                        _state.value = DictationState(isRecording = false, partialText = text)
                        finalCallback?.invoke(text)
                    }
                }.onFailure { err ->
                    val msg = "Transcription request failed."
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

    private fun cleanupRecognizer() {
        activeConfig = null
        runCatching { speechRecognizer?.destroy() }
        speechRecognizer = null
    }

    private fun reportError(message: String) {
        val errCb = onErrorCallback
        _state.value = DictationState(isRecording = false, amplitude = 0f, error = message)
        errCb?.invoke(message)
    }

    private fun mapRecognizerError(code: Int): String = when (code) {
        SpeechRecognizer.ERROR_AUDIO -> "Audio recording error."
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission is required."
        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Network error during speech recognition."
        SpeechRecognizer.ERROR_NO_MATCH -> "No speech detected."
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Speech recognizer is busy."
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
