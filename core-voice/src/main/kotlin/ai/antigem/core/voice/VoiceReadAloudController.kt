package ai.antigem.core.voice

import android.content.Context
import android.media.AudioTrack
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

data class TtsRequestConfig(
    val provider: TtsProviderKind,
    val baseUrl: String,
    val model: String,
    val voice: String,
    val speed: Float,
    val allowSystemFallback: Boolean = false
)

/**
 * Reads assistant messages aloud using automatic local-first routing (local Kokoro TTS when running,
 * else system TextToSpeech) or an explicit OpenAI-compatible streaming 24kHz PCM /audio/speech endpoint.
 * Failing local/online TTS falls back to system TextToSpeech automatically when allowed.
 */
class VoiceReadAloudController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val resolveAutoConfig: ((VoiceSettings) -> TtsRequestConfig)? = null
) {
    private val appContext = context.applicationContext
    private val audioClient = OpenAiAudioClient()

    private val _state = MutableStateFlow(ReadAloudState())
    val state: StateFlow<ReadAloudState> = _state.asStateFlow()

    private var speakJob: Job? = null
    private var activeTrack: AudioTrack? = null
    private var ttsEngine: TextToSpeech? = null
    private var ttsReady: CompletableDeferred<Boolean>? = null
    private val pendingUtterances = ConcurrentHashMap<String, CompletableDeferred<Unit>>()

    fun toggle(messageId: String, rawText: String) {
        val current = _state.value
        if (current.isSpeaking && current.speakingMessageId == messageId) {
            stop()
        } else {
            speak(messageId, rawText)
        }
    }

    fun speak(messageId: String, rawText: String) {
        stop()
        VoicePreferences.init(appContext)
        val settings = VoicePreferences.settings.value
        val filtered = SpeakableTextFilter.toSpeakableText(
            raw = rawText,
            skipCodeBlocks = settings.speakableCodeFilterEnabled
        )
        val sentences = SpeakableTextFilter.splitSentences(filtered)
        if (sentences.isEmpty()) {
            _state.value = ReadAloudState(error = "Nothing speakable in this message.")
            return
        }

        _state.value = ReadAloudState(speakingMessageId = messageId, isSpeaking = true, error = null)

        speakJob = scope.launch(Dispatchers.IO) {
            try {
                speakSentencesWithConfig(sentences, resolveEffectiveTtsConfig(settings))
                if (isActive) {
                    _state.value = ReadAloudState(speakingMessageId = null, isSpeaking = false)
                }
            } catch (t: Throwable) {
                if (isActive) {
                    _state.value = ReadAloudState(
                        speakingMessageId = null,
                        isSpeaking = false,
                        error = t.message ?: "Read-aloud failed."
                    )
                }
            }
        }
    }

    fun stop() {
        speakJob?.cancel()
        speakJob = null
        runCatching { ttsEngine?.stop() }
        completeAllUtterances()
        releaseActiveTrack()
        _state.value = ReadAloudState(speakingMessageId = null, isSpeaking = false, error = null)
    }

    fun release() {
        stop()
        runCatching { ttsEngine?.shutdown() }
        ttsEngine = null
        ttsReady = null
    }

    internal suspend fun speakSentence(
        sentence: String,
        settings: VoiceSettings,
        onAmplitude: (Float) -> Unit = {}
    ) {
        if (sentence.isBlank()) return
        speakSentencesWithConfig(listOf(sentence), resolveEffectiveTtsConfig(settings), onAmplitude)
    }

    private fun resolveEffectiveTtsConfig(settings: VoiceSettings): TtsRequestConfig {
        if (settings.ttsProvider == TtsProviderKind.AUTO) {
            val resolved = resolveAutoConfig?.invoke(settings)
            if (resolved != null && resolved.provider != TtsProviderKind.AUTO) return resolved
            return TtsRequestConfig(
                provider = TtsProviderKind.SYSTEM_OFFLINE,
                baseUrl = settings.ttsBaseUrl,
                model = settings.ttsModel,
                voice = settings.ttsVoice,
                speed = settings.ttsSpeed,
                allowSystemFallback = false
            )
        }
        return TtsRequestConfig(
            provider = settings.ttsProvider,
            baseUrl = settings.ttsBaseUrl,
            model = settings.ttsModel,
            voice = settings.ttsVoice,
            speed = settings.ttsSpeed,
            allowSystemFallback = settings.ttsProvider == TtsProviderKind.OPENAI_COMPATIBLE
        )
    }

    private suspend fun speakSentencesWithConfig(
        sentences: List<String>,
        config: TtsRequestConfig,
        onAmplitude: (Float) -> Unit = {}
    ) {
        when (config.provider) {
            TtsProviderKind.AUTO,
            TtsProviderKind.SYSTEM_OFFLINE -> speakViaSystemTts(sentences, config.speed)
            TtsProviderKind.OPENAI_COMPATIBLE -> {
                try {
                    speakViaOpenAiTts(sentences, config, onAmplitude)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (err: Throwable) {
                    if (config.allowSystemFallback) {
                        speakViaSystemTts(sentences, config.speed)
                    } else {
                        throw err
                    }
                }
            }
        }
    }

    private suspend fun ensureSystemTts(): TextToSpeech {
        val existing = ttsEngine
        val ready = ttsReady
        if (existing != null && ready != null && ready.await()) {
            return existing
        }
        val deferred = CompletableDeferred<Boolean>()
        ttsReady = deferred
        val created = withContext(Dispatchers.Main) {
            TextToSpeech(appContext) { status ->
                deferred.complete(status == TextToSpeech.SUCCESS)
            }.also { engine ->
                engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) = Unit
                    override fun onDone(utteranceId: String?) {
                        utteranceId?.let { pendingUtterances.remove(it)?.complete(Unit) }
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        utteranceId?.let { pendingUtterances.remove(it)?.complete(Unit) }
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        utteranceId?.let { pendingUtterances.remove(it)?.complete(Unit) }
                    }
                })
            }
        }
        ttsEngine = created
        check(deferred.await()) { "System TextToSpeech failed to initialize." }
        return created
    }

    private suspend fun speakViaSystemTts(sentences: List<String>, speed: Float) {
        val engine = ensureSystemTts()
        val defaultLocale = Locale.getDefault()
        val targetLang = defaultLocale.language
        val offlineVoice = runCatching {
            engine.voices.orEmpty().firstOrNull {
                it.locale.language == targetLang && !it.isNetworkConnectionRequired &&
                    TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in it.features.orEmpty()
            }
        }.getOrNull()
        if (offlineVoice != null) {
            engine.setVoice(offlineVoice)
        } else {
            val langResult = engine.setLanguage(defaultLocale)
            if (langResult == TextToSpeech.LANG_MISSING_DATA || langResult == TextToSpeech.LANG_NOT_SUPPORTED) {
                engine.setLanguage(Locale.US)
            }
        }
        engine.setSpeechRate(speed.coerceIn(0.25f, 4.0f))

        for (sentence in sentences) {
            if (!kotlinx.coroutines.currentCoroutineContext().isActive) break
            val utteranceId = UUID.randomUUID().toString()
            val done = CompletableDeferred<Unit>()
            pendingUtterances[utteranceId] = done
            val code = engine.speak(sentence, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
            if (code != TextToSpeech.SUCCESS) {
                pendingUtterances.remove(utteranceId)
                throw IllegalStateException("System TTS failed to queue utterance.")
            }
            suspendCancellableCoroutine<Unit> { cont ->
                done.invokeOnCompletion {
                    if (cont.isActive) cont.resume(Unit)
                }
                cont.invokeOnCancellation {
                    pendingUtterances.remove(utteranceId)
                    runCatching { engine.stop() }
                }
            }
        }
    }

    private suspend fun speakViaOpenAiTts(
        sentences: List<String>,
        config: TtsRequestConfig,
        onAmplitude: (Float) -> Unit = {}
    ) {
        val apiKey = VoicePreferences.getApiKey(appContext, VoiceCredentialSlot.VOICE_MODE_TTS)
        val track = DuplexAudioEngine.buildLowLatencyTrack(24_000)
        activeTrack = track
        try {
            track.play()
            for (sentence in sentences) {
                val res = audioClient.synthesizeToStream(
                    baseUrl = config.baseUrl,
                    apiKey = apiKey,
                    model = config.model,
                    voice = config.voice,
                    text = sentence,
                    speed = config.speed
                ) { chunk ->
                    onAmplitude(WavEncoder.computeRmsAmplitude(chunk))
                    var offset = 0
                    while (offset < chunk.size) {
                        val written = track.write(
                            chunk,
                            offset,
                            chunk.size - offset,
                            AudioTrack.WRITE_BLOCKING
                        )
                        if (written <= 0) break
                        offset += written
                    }
                }
                res.getOrThrow()
            }
        } finally {
            onAmplitude(0f)
            releaseActiveTrack(track)
        }
    }

    @Synchronized
    private fun releaseActiveTrack(expected: AudioTrack? = null) {
        val track = activeTrack ?: return
        if (expected != null && track !== expected) return
        activeTrack = null
        runCatching {
            if (track.state == AudioTrack.STATE_INITIALIZED) {
                track.pause()
                track.flush()
                track.stop()
            }
        }
        runCatching { track.release() }
    }

    private fun completeAllUtterances() {
        pendingUtterances.values.forEach { it.complete(Unit) }
        pendingUtterances.clear()
    }
}
