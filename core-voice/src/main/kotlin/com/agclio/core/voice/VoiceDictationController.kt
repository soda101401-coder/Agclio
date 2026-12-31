package com.agclio.core.voice

import android.content.Context
import com.agclio.data.local.AndroidVoiceInference
import android.os.Handler
import android.os.Looper
import android.speech.SpeechRecognizer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

typealias AgyDictationStream = suspend (Flow<ByteArray>, suspend () -> Unit, suspend (String) -> Unit) -> Result<String>

data class DictationRequestConfig(
    val provider: SttProviderKind,
    val baseUrl: String,
    val model: String,
    val apiKeySlot: VoiceCredentialSlot,
    val language: String,
    val promptHint: String,
    val hardwareAecEnabled: Boolean,
    val autoStopOnSilence: Boolean = false,
    val allowAutoFallback: Boolean = false,
    val silenceAutoStopMs: Long = DEFAULT_SILENCE_AUTO_STOP_MS,
    // User intent survives AUTO resolving to SYSTEM_OFFLINE or a later provider.
    val requestedProvider: SttProviderKind = provider,
) {
    internal val permitsStandardSystemFallback: Boolean
        get() = provider == SttProviderKind.SYSTEM_OFFLINE && requestedProvider == SttProviderKind.AUTO

    companion object {
        const val DEFAULT_SILENCE_AUTO_STOP_MS = 1_200L
        const val VOICE_CALL_SILENCE_AUTO_STOP_MS = 550L
    }
}

/**
 * Controls push-to-talk / toggle voice dictation for chat input and cascaded Voice Mode.
 * Supports on-device Android SpeechRecognizer, Antigravity Hub native transcription,
 * Claude Code native streaming dictation, and OpenAI-compatible /audio/transcriptions.
 */
class VoiceDictationController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val resolveClaudeAccessToken: suspend () -> Result<ClaudeVoiceAccess> = {
        Result.failure(IllegalStateException("Claude Code OAuth is not configured."))
    },
    private val streamViaAgyHub: (() -> AgyDictationStream)? = null,
    private val resolveAutoConfig: ((autoStopOnSilence: Boolean) -> DictationRequestConfig)? = null,
    private val resolveFallbackConfig: ((autoStopOnSilence: Boolean) -> DictationRequestConfig)? = null
) {
    internal val appContext = context.applicationContext
    internal val mainHandler = Handler(Looper.getMainLooper())
    private val audioClient = OpenAiAudioClient()
    private val claudeVoiceClient = ClaudeVoiceClient()

    internal val _state = MutableStateFlow(DictationState())
    val state: StateFlow<DictationState> = _state.asStateFlow()

    internal val _amplitudeFlow = MutableStateFlow(0f)
    val amplitudeFlow: StateFlow<Float> = _amplitudeFlow.asStateFlow()

    internal var speechRecognizer: SpeechRecognizer? = null
    @Volatile internal var systemStopGate: OfflineSpeechStopGate? = null
    internal var stopSystemListening: (() -> Unit)? = null
    internal var speechReadinessTimeout: Runnable? = null
    private var audioEngine: DuplexAudioEngine? = null
    private var pcmBuffer: ByteArrayOutputStream? = null
    private var agyFrames: Channel<ByteArray>? = null
    @Volatile private var activeVad: AndroidVoiceInference.LocalVadSession? = null
    private var vadInitJob: Job? = null
    private var sttWarmupJob: Job? = null
    @Volatile internal var activeConfig: DictationRequestConfig? = null
    private var transcribeJob: Job? = null
    @Volatile private var claudePendingText = ""
    @Volatile private var claudeCommittedText = ""
    @Volatile private var claudeStopping = false

    internal var onPartialCallback: ((String) -> Unit)? = null
    internal var onFinalCallback: ((String) -> Unit)? = null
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
            (resolveAutoConfig?.invoke(false) ?: DictationRequestConfig(
                provider = SttProviderKind.SYSTEM_OFFLINE,
                baseUrl = s.dictationBaseUrl,
                model = s.dictationModel,
                apiKeySlot = VoiceCredentialSlot.DICTATION_STT,
                language = s.dictationLanguage,
                promptHint = s.dictationPromptHint,
                hardwareAecEnabled = s.hardwareAecEnabled,
                autoStopOnSilence = false,
                allowAutoFallback = true
            )).copy(requestedProvider = SttProviderKind.AUTO)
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
        // For ordinary voice input, move cold local-model initialization into the recording
        // interval. Cascaded calls already prewarm their models once when the call starts.
        val owner = activeConfig?.takeIf { it.provider == SttProviderKind.APP_LOCAL }
        if (owner != null && audioEngine != null && _state.value.isRecording) {
            sttWarmupJob = scope.launch(Dispatchers.IO) {
                runCatching {
                    AndroidVoiceInference.prewarmInteractiveStt(appContext, owner.language) {
                        activeConfig === owner
                    }
                }.onFailure { if (it is CancellationException) throw it }
            }
        }
    }

    internal fun startWithConfig(
        config: DictationRequestConfig,
        onPartial: (String) -> Unit,
        onFinal: (String) -> Unit,
        onError: (String) -> Unit = {}
    ) {
        cancel()
        val resolved = if (config.provider == SttProviderKind.AUTO) {
            (resolveAutoConfig?.invoke(config.autoStopOnSilence)
                ?.takeIf { it.provider != SttProviderKind.AUTO }
                ?: config.copy(provider = SttProviderKind.SYSTEM_OFFLINE, allowAutoFallback = false))
                .copy(requestedProvider = config.requestedProvider)
        } else config
        val stopGate = if (resolved.provider == SttProviderKind.SYSTEM_OFFLINE) OfflineSpeechStopGate() else null
        systemStopGate = stopGate
        activeConfig = resolved
        onPartialCallback = onPartial
        onFinalCallback = onFinal
        onErrorCallback = onError
        sawSpeechActivity = false
        silenceFrames = 0

        _amplitudeFlow.value = 0f
        _state.value = DictationState(isRecording = true, partialText = "", amplitude = 0f, error = null)

        when (resolved.provider) {
            SttProviderKind.AUTO, SttProviderKind.SYSTEM_OFFLINE -> startSystemRecognizer(resolved, checkNotNull(stopGate))
            SttProviderKind.AGY_NATIVE -> startAgyCapture(resolved)
            SttProviderKind.CLAUDE_NATIVE -> startClaudeCapture(resolved)
            SttProviderKind.APP_LOCAL, SttProviderKind.OPENAI_COMPATIBLE -> startBufferedCapture(resolved)
        }
    }

    fun stop() {
        // Capture the existing attempt before reading its mutable provider projection.
        val systemOwner = systemStopGate
        val config = activeConfig ?: run {
            _amplitudeFlow.value = 0f
            _state.update { it.copy(isRecording = false, amplitude = 0f) }
            return
        }
        when (config.provider) {
            SttProviderKind.AUTO,
            SttProviderKind.SYSTEM_OFFLINE -> {
                val gate = systemOwner ?: return
                if (activeConfig !== config || systemStopGate !== gate) return
                gate.recordStop()
                mainHandler.post {
                    if (activeConfig !== config || systemStopGate !== gate) return@post
                    if (gate.stoppedBeforeListening()) finishStoppedSystemRecognition(config, gate)
                    else stopSystemListening?.invoke()
                }
            }

            SttProviderKind.CLAUDE_NATIVE -> finalizeClaudeCapture(config)
            SttProviderKind.AGY_NATIVE -> finishAgyCapture()
            SttProviderKind.APP_LOCAL, SttProviderKind.OPENAI_COMPATIBLE -> finalizeBufferedCapture(config)
        }
    }

    fun cancel() {
        transcribeJob?.cancel()
        transcribeJob = null
        agyFrames?.cancel()
        agyFrames = null
        activeConfig = null
        systemStopGate = null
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
        _amplitudeFlow.value = 0f
        _state.value = DictationState(isRecording = false)
    }

    fun release() {
        cancel()
    }

    fun clearNeedsModelSetup() {
        _state.update { it.copy(needsVoiceModelSetup = false) }
    }

    private fun tryAutoFallback(failed: DictationRequestConfig): Boolean {
        if (!failed.allowAutoFallback) return false
        val fallback = resolveFallbackConfig?.invoke(failed.autoStopOnSilence)
            ?.takeIf { it.provider != failed.provider && it.provider != SttProviderKind.AUTO }
            ?: return false
        val p = onPartialCallback ?: return false
        val f = onFinalCallback ?: return false
        val e = onErrorCallback ?: {}
        startWithConfig(fallback.copy(allowAutoFallback = false, requestedProvider = failed.requestedProvider), p, f, e)
        return true
    }

    internal fun zh(): Boolean = java.util.Locale.getDefault().language == "zh"


    private fun startClaudeCapture(config: DictationRequestConfig) {
        claudePendingText = ""
        claudeCommittedText = ""
        claudeStopping = false
        transcribeJob?.cancel()
        transcribeJob = scope.launch(Dispatchers.IO) {
            val tokenResult = resolveClaudeAccessToken()
            if (!isActive || activeConfig !== config) return@launch
            suspend fun rejectVoiceSetup() = withContext(Dispatchers.Main.immediate) {
                if (activeConfig === config) {
                    activeConfig = null
                    claudeVoiceClient.disconnect()
                    reportError(
                        if (zh()) "Claude 登录或运行环境不可用，请确认后重试。"
                        else "Claude sign-in or runtime is unavailable. Check it and try again."
                    )
                }
            }
            val access = tokenResult.getOrElse {
                rejectVoiceSetup()
                return@launch
            }
            if (!access.isCurrent()) {
                rejectVoiceSetup()
                return@launch
            }
            val lang = config.language.trim().ifEmpty { java.util.Locale.getDefault().language.ifEmpty { "en" } }
            claudeVoiceClient.connect(
                accessToken = access.token,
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
                                        _state.update { it.copy(partialText = seg) }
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
                                    if (!access.isCurrent() || !tryAutoFallback(config)) {
                                        activeConfig = null
                                        _state.value = DictationState(isRecording = false, error = null, needsVoiceModelSetup = true)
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
                                reportError(if (zh()) "Claude 语音连接已关闭。" else "Claude voice connection closed.")
                            }
                        }
                    }
                }
            )
            if (!isActive || activeConfig !== config) return@launch
            if (!access.isCurrent()) {
                rejectVoiceSetup()
                return@launch
            }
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
                        _amplitudeFlow.value = rms
                    },
                    onError = { err ->
                        mainHandler.post {
                            if (activeConfig === config) {
                                activeConfig = null
                                stopAudioEngine()
                                claudeVoiceClient.disconnect()
                                reportError(
                                    err.message?.takeIf { it.isNotBlank() }
                                        ?: if (zh()) "音频录制失败。" else "Audio recording failed."
                                )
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
                        reportError(
                            err.message?.takeIf { it.isNotBlank() }
                                ?: if (zh()) "无法启动麦克风采集。" else "Microphone capture could not start."
                        )
                    }
                }
            }
        }
    }

    private fun finalizeClaudeCapture(config: DictationRequestConfig) {
        if (claudeStopping) return
        claudeStopping = true
        stopAudioEngine()
        _amplitudeFlow.value = 0f
        _state.update { it.copy(isRecording = false, amplitude = 0f, isTranscribing = true) }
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
            val msg = if (zh()) "未识别到语音。" else "No speech recognized."
            _state.value = DictationState(isRecording = false, error = msg)
            errCb?.invoke(msg)
        }
    }

    private fun startAgyCapture(config: DictationRequestConfig) {
        val stream = streamViaAgyHub?.invoke()
        if (stream == null) {
            activeConfig = null
            reportError(AgyVoiceClient.formatFailureMessage(AgyVoiceFailureReason.MODEL_UNAVAILABLE))
            return
        }
        val frames = Channel<ByteArray>(100) // bounded to roughly two seconds of 20ms PCM
        agyFrames = frames
        transcribeJob = scope.launch(Dispatchers.IO) {
            val result = try {
                stream(frames.receiveAsFlow(), {
                    withContext(Dispatchers.Main.immediate) {
                        if (activeConfig !== config || agyFrames !== frames || !_state.value.isRecording) {
                            throw CancellationException("Dictation stopped before native readiness")
                        }
                        startAgyMicrophone(config, frames)
                    }
                }, { partial ->
                    withContext(Dispatchers.Main.immediate) {
                        if (activeConfig === config && agyFrames === frames) {
                            _state.update { it.copy(partialText = partial) }
                            onPartialCallback?.invoke(partial)
                        }
                    }
                })
            } catch (timeout: TimeoutCancellationException) {
                Result.failure(timeout)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Result.failure(failure)
            }
            withContext(Dispatchers.Main.immediate) {
                if (activeConfig !== config || agyFrames !== frames) return@withContext
                stopAudioEngine()
                frames.cancel()
                agyFrames = null
                activeConfig = null
                _amplitudeFlow.value = 0f
                result.onSuccess { text ->
                    _state.value = DictationState(isRecording = false, partialText = text)
                    onFinalCallback?.invoke(text)
                }.onFailure { failure ->
                    reportError(AgyVoiceClient.formatFailureMessage(
                        AgyVoiceClient.classifyFailure(throwable = failure), throwable = failure
                    ))
                }
            }
        }
    }

    private fun startAgyMicrophone(config: DictationRequestConfig, frames: Channel<ByteArray>) {
        val engine = DuplexAudioEngine(appContext, CAPTURE_SAMPLE_RATE, 24_000,
            config.hardwareAecEnabled, automaticGainControlEnabled = false)
        audioEngine = engine
        engine.start(scope, enablePlayback = false, onCaptureFrame = { pcm, rms ->
            if (activeConfig !== config || agyFrames !== frames || !_state.value.isRecording) return@start
            if (!frames.trySend(pcm.copyOf()).isSuccess) {
                frames.close(java.io.IOException("AGY transcription audio upload could not keep up."))
                mainHandler.post { if (agyFrames === frames) finishAgyCapture() }
                return@start
            }
            _amplitudeFlow.value = rms
            if (config.autoStopOnSilence) {
                val stopFrames = silenceFramesFor(config.silenceAutoStopMs)
                if (rms >= SPEECH_RMS_THRESHOLD) {
                    sawSpeechActivity = true
                    silenceFrames = 0
                } else if (sawSpeechActivity && ++silenceFrames >= stopFrames) {
                    sawSpeechActivity = false
                    mainHandler.post { if (agyFrames === frames) finishAgyCapture() }
                }
            }
        }, onError = {
            frames.close(java.io.IOException("AGY microphone capture failed."))
            mainHandler.post { if (agyFrames === frames) finishAgyCapture() }
        })
    }

    private fun finishAgyCapture() {
        val frames = agyFrames ?: return
        // User stopped before a native audio session admitted the microphone.
        if (audioEngine == null && _state.value.isRecording) {
            cancel()
            return
        }
        _state.update { it.copy(isRecording = false, amplitude = 0f, isTranscribing = true) }
        _amplitudeFlow.value = 0f
        stopAudioEngine()
        frames.close() // writer drains only this session's accepted capture frames
    }

    private fun startBufferedCapture(config: DictationRequestConfig) {
        val buffer = ByteArrayOutputStream(CAPTURE_SAMPLE_RATE * 2 * 4)
        pcmBuffer = buffer
        val engine = DuplexAudioEngine(
            context = appContext,
            captureSampleRate = CAPTURE_SAMPLE_RATE,
            playbackSampleRate = 24_000,
            hardwareAecEnabled = config.hardwareAecEnabled
        )
        audioEngine = engine
        val stopFrames = silenceFramesFor(config.silenceAutoStopMs)
        if (config.autoStopOnSilence) {
            vadInitJob?.cancel()
            vadInitJob = scope.launch(Dispatchers.IO) {
                val opened = AndroidVoiceInference.openVadSession(
                    appContext,
                    minSilenceSec = (config.silenceAutoStopMs / 1000f).coerceIn(0.35f, 1.5f)
                )
                if (opened != null) {
                    if (activeConfig === config && audioEngine === engine) {
                        activeVad?.close()
                        activeVad = opened
                    } else {
                        opened.close()
                    }
                }
            }
        }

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
                                    reportError(
                                        if (zh()) "录音时间过长，请尝试说短一些。"
                                        else "Recording too long. Try a shorter phrase."
                                    )
                                }
                            }
                            return@start
                        }
                        buffer.write(frame)
                    }
                    _amplitudeFlow.value = rms
                    if (config.autoStopOnSilence) {
                        val vad = activeVad
                        if (vad != null) {
                            if (vad.feedPcm16(frame)) {
                                sawSpeechActivity = false
                                silenceFrames = 0
                                mainHandler.post { if (activeConfig === config) finalizeBufferedCapture(config) }
                            }
                        } else if (rms >= SPEECH_RMS_THRESHOLD) {
                            sawSpeechActivity = true
                            silenceFrames = 0
                        } else if (sawSpeechActivity) {
                            silenceFrames++
                            if (silenceFrames >= stopFrames) {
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
                            reportError(
                                err.message?.takeIf { it.isNotBlank() }
                                    ?: if (zh()) "音频录制失败。" else "Audio recording failed."
                            )
                        }
                    }
                }
            )
        }.onFailure { err ->
            activeConfig = null
            pcmBuffer = null
            stopAudioEngine()
            reportError(
                err.message?.takeIf { it.isNotBlank() }
                    ?: if (zh()) "无法启动麦克风采集。" else "Microphone capture could not start."
            )
        }
    }

    private fun finalizeBufferedCapture(config: DictationRequestConfig) {
        val buffer = pcmBuffer ?: return
        pcmBuffer = null
        activeConfig = null
        stopAudioEngine()

        val pcmBytes = synchronized(buffer) { buffer.toByteArray() }
        if (pcmBytes.size < MIN_AUDIO_BYTES) {
            reportError(if (zh()) "录音时间太短。" else "Recording was too short.")
            return
        }

        _amplitudeFlow.value = 0f
        _state.update { it.copy(isRecording = false, amplitude = 0f, isTranscribing = true) }
        val finalCallback = onFinalCallback
        val errorCallback = onErrorCallback

        transcribeJob?.cancel()
        transcribeJob = scope.launch(Dispatchers.IO) {
            val result = if (config.provider == SttProviderKind.APP_LOCAL) {
                runCatching { AndroidVoiceInference.transcribe(appContext, pcmBytes, config.language) }
                    .onFailure { if (it is CancellationException) throw it }
            } else {
                val wav = WavEncoder.encodePcm16ToWav(pcmBytes, sampleRate = CAPTURE_SAMPLE_RATE, channels = 1)
                val apiKey = VoicePreferences.getApiKeyForEndpoint(appContext, config.apiKeySlot, config.baseUrl)
                if (apiKey == null) Result.failure(IllegalStateException(
                    if (zh()) "语音识别服务已更换，请重新录音。" else "The speech recognition service changed. Record again."
                )) else audioClient.transcribe(
                    baseUrl = config.baseUrl, apiKey = apiKey, model = config.model, wavBytes = wav,
                    language = config.language, prompt = config.promptHint, slot = config.apiKeySlot
                )
            }
            if (!isActive) return@launch
            withContext(Dispatchers.Main.immediate) {
                result.onSuccess { text ->
                    val cleaned = text.trim()
                    if (cleaned.isBlank()) {
                        val msg = if (zh()) "未识别到语音。" else "No speech recognized."
                        _state.value = DictationState(isRecording = false, error = msg)
                        errorCallback?.invoke(msg)
                    } else {
                        _state.value = DictationState(isRecording = false, partialText = cleaned)
                        finalCallback?.invoke(cleaned)
                    }
                }.onFailure { err ->
                    val msg = err.message?.takeIf { it.isNotBlank() }
                        ?: if (zh()) "转写请求失败，请检查网络或 STT 服务设置。" else "Transcription request failed."
                    _state.value = DictationState(isRecording = false, error = msg)
                    errorCallback?.invoke(msg)
                }
            }
        }
    }

    private fun stopAudioEngine() {
        sttWarmupJob?.cancel()
        sttWarmupJob = null
        vadInitJob?.cancel()
        vadInitJob = null
        activeVad?.close()
        activeVad = null
        audioEngine?.stop()
        audioEngine = null
    }

    private fun silenceFramesFor(ms: Long): Int = (ms / 20L).toInt().coerceIn(15, 150)

    internal fun finishNeedsModelSetup(reason: String? = null) {
        cleanupRecognizer()
        _state.value = DictationState(isRecording = false, error = reason, needsVoiceModelSetup = true)
    }

    internal fun finishSystemError(message: String) {
        cleanupRecognizer()
        reportError(message)
    }

    internal fun reportError(message: String) {
        val errCb = onErrorCallback
        _amplitudeFlow.value = 0f
        _state.value = DictationState(isRecording = false, amplitude = 0f, error = message)
        errCb?.invoke(message)
    }

    companion object {
        private const val CAPTURE_SAMPLE_RATE = 16_000
        private const val MAX_CAPTURE_BYTES = CAPTURE_SAMPLE_RATE * 2 * 120
        private const val MIN_AUDIO_BYTES = 3_200 // ~100ms at 16kHz PCM16
        private const val SPEECH_RMS_THRESHOLD = 0.03f
        private const val SILENCE_AUTO_STOP_FRAMES = 60 // ~1.2s of 20ms frames
    }
}
