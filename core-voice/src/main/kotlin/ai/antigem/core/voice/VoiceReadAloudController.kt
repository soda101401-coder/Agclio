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

/**
 * Reads assistant messages aloud using either system offline TextToSpeech
 * or OpenAI-compatible streaming 24kHz PCM /audio/speech.
 */
class VoiceReadAloudController(
    private val context: Context,
    private val scope: CoroutineScope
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
                when (settings.ttsProvider) {
                    TtsProviderKind.SYSTEM_OFFLINE -> speakViaSystemTts(sentences, settings.ttsSpeed)
                    TtsProviderKind.OPENAI_COMPATIBLE -> speakViaOpenAiTts(sentences, settings)
                }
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
        when (settings.ttsProvider) {
            TtsProviderKind.SYSTEM_OFFLINE -> speakViaSystemTts(listOf(sentence), settings.ttsSpeed)
            TtsProviderKind.OPENAI_COMPATIBLE -> speakViaOpenAiTts(listOf(sentence), settings, onAmplitude)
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
            var engineRef: TextToSpeech? = null
            engineRef = TextToSpeech(appContext) { status ->
                val ok = status == TextToSpeech.SUCCESS
                if (ok) {
                    engineRef?.language = Locale.getDefault()
                }
                deferred.complete(ok)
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
            checkNotNull(engineRef)
        }
        ttsEngine = created
        check(deferred.await()) { "System TextToSpeech failed to initialize." }
        return created
    }

    private suspend fun speakViaSystemTts(sentences: List<String>, speed: Float) {
        val engine = ensureSystemTts()
        val targetLang = Locale.getDefault().language
        val allVoices = runCatching { engine.voices.orEmpty() }.getOrDefault(emptySet())
        val preferredVoice = allVoices
            .filterNot { it.isNetworkConnectionRequired }
            .firstOrNull { it.locale.language == targetLang }
            ?: allVoices.firstOrNull { it.locale.language == targetLang }
        if (preferredVoice != null) {
            runCatching { engine.setVoice(preferredVoice) }
        } else {
            runCatching { engine.language = Locale.getDefault() }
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
        settings: VoiceSettings,
        onAmplitude: (Float) -> Unit = {}
    ) {
        val apiKey = VoicePreferences.getApiKey(appContext, VoiceCredentialSlot.VOICE_MODE_TTS)
        val track = DuplexAudioEngine.buildLowLatencyTrack(24_000)
        activeTrack = track
        try {
            track.play()
            for (sentence in sentences) {
                val res = audioClient.synthesizeToStream(
                    baseUrl = settings.ttsBaseUrl,
                    apiKey = apiKey,
                    model = settings.ttsModel,
                    voice = settings.ttsVoice,
                    text = sentence,
                    speed = settings.ttsSpeed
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
