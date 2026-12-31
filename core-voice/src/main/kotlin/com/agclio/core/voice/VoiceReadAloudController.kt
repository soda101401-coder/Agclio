package com.agclio.core.voice

import android.content.Context
import com.agclio.data.local.AndroidVoiceInference
import kotlinx.coroutines.flow.collect
import android.media.AudioTrack
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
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
import kotlin.coroutines.resumeWithException

data class TtsRequestConfig(
    val provider: TtsProviderKind,
    val baseUrl: String,
    val model: String,
    val voice: String,
    val speed: Float,
    val allowSystemFallback: Boolean = false
)

internal sealed class CascadedPlaybackItem {
    abstract val turnGen: Long

    data class PcmStream(
        override val turnGen: Long,
        val sentence: String,
        val config: TtsRequestConfig,
        val chunks: Channel<ByteArray>,
        val synthesisError: CompletableDeferred<Throwable?>
    ) : CascadedPlaybackItem()

    data class SystemSpeak(
        override val turnGen: Long,
        val sentence: String,
        val speed: Float
    ) : CascadedPlaybackItem()

    data class EndOfTurn(override val turnGen: Long) : CascadedPlaybackItem()
}

/**
 * Session-scoped persistent 24kHz mono PCM16 AudioTrack for AGENT_CASCADED voice calls.
 * Eliminates per-sentence HAL open/close clicks and supports 0ms pause/flush/play barge-in
 * plus non-blocking coroutine-cancellable writes and ERROR_DEAD_OBJECT recovery.
 */
internal class CascadedTtsSession {
    private val trackLock = Any()
    private var track: AudioTrack? = null
    private val progress = PcmPlaybackProgress()
    private val segmentFader = PcmSegmentFader()
    @Volatile
    private var closed = false

    private fun ensureTrack(): AudioTrack? = synchronized(trackLock) {
        if (closed) return null
        val existing = track
        if (existing != null && existing.state == AudioTrack.STATE_INITIALIZED) {
            return existing
        }
        releaseTrackLocked()
        return createAndStartTrackLocked()
    }

    private fun recreateTrack(): AudioTrack? = synchronized(trackLock) {
        releaseTrackLocked()
        if (closed) return null
        return createAndStartTrackLocked()
    }

    private fun createAndStartTrackLocked(): AudioTrack? {
        val created = runCatching { DuplexAudioEngine.buildLowLatencyTrack(24_000) }.getOrNull() ?: return null
        if (created.state != AudioTrack.STATE_INITIALIZED) {
            runCatching { created.release() }
            return null
        }
        runCatching { created.play() }.onFailure {
            runCatching { created.release() }
            return null
        }
        track = created
        progress.reset(created.playbackHeadPosition)
        return created
    }

    private fun releaseTrackLocked() {
        val existing = track ?: return
        track = null
        progress.reset(0)
        segmentFader.reset()
        runCatching {
            if (existing.state == AudioTrack.STATE_INITIALIZED) {
                existing.pause()
                existing.flush()
                existing.stop()
            }
        }
        runCatching { existing.release() }
    }

    suspend fun writePcm(
        pcm: ByteArray,
        turnGen: Long,
        currentTurnGen: () -> Long,
        onAmplitude: (Float) -> Unit
    ) {
        if (pcm.isEmpty() || closed || currentTurnGen() != turnGen) return
        val faded = segmentFader.write(pcm)
        writeRawPcm(faded, turnGen, currentTurnGen, onAmplitude)
    }

    suspend fun finishSegment(
        turnGen: Long,
        currentTurnGen: () -> Long,
        onAmplitude: (Float) -> Unit
    ) {
        if (closed || currentTurnGen() != turnGen) {
            segmentFader.reset()
            return
        }
        val tail = segmentFader.finish()
        writeRawPcm(tail, turnGen, currentTurnGen, onAmplitude)
    }

    private suspend fun writeRawPcm(
        pcm: ByteArray,
        turnGen: Long,
        currentTurnGen: () -> Long,
        onAmplitude: (Float) -> Unit
    ) {
        if (pcm.isEmpty() || closed || currentTurnGen() != turnGen) return
        onAmplitude(WavEncoder.computeRmsAmplitude(pcm))
        var active = ensureTrack() ?: error("Unable to initialize audio playback.")
        var offset = 0
        var deadObjectRetried = false
        var lastWrite = System.nanoTime()
        while (offset < pcm.size && !closed && currentCoroutineContext().isActive && currentTurnGen() == turnGen) {
            val written = synchronized(trackLock) {
                if (closed || currentTurnGen() != turnGen || track !== active) return
                active.write(pcm, offset, pcm.size - offset, AudioTrack.WRITE_NON_BLOCKING).also {
                    if (it > 0) progress.submitted(it)
                }
            }
            when {
                written > 0 -> {
                    offset += written
                    lastWrite = System.nanoTime()
                }
                written == 0 -> {
                    check(System.nanoTime() - lastWrite < 5_000_000_000L) { "Audio playback stalled." }
                    delay(5L)
                }
                written == AudioTrack.ERROR_DEAD_OBJECT && !deadObjectRetried &&
                    synchronized(trackLock) { progress.pendingFrames(active.playbackHeadPosition) == 0L } -> {
                    deadObjectRetried = true
                    active = recreateTrack() ?: error("Audio playback device was lost.")
                }
                else -> error("Audio playback failed ($written).")
            }
        }
    }

    suspend fun awaitDrained(turnGen: Long, currentTurnGen: () -> Long) {
        val start = System.nanoTime()
        var budgetNs: Long? = null
        while (!closed && currentCoroutineContext().isActive && currentTurnGen() == turnGen) {
            val pending = synchronized(trackLock) {
                if (closed || currentTurnGen() != turnGen) return
                val current = track ?: return
                progress.pendingFrames(current.playbackHeadPosition)
            }
            if (pending == 0L) return
            if (budgetNs == null) budgetNs = pending * 1_000_000_000L / 24_000 + 2_000_000_000L
            check(System.nanoTime() - start <= budgetNs) { "Audio playback did not finish." }
            delay(10L)
        }
    }

    fun flushImmediate(): Unit = synchronized(trackLock) {
        segmentFader.reset()
        val current = track ?: return
        if (current.state == AudioTrack.STATE_INITIALIZED) {
            runCatching {
                current.pause()
                current.flush()
                progress.reset(current.playbackHeadPosition)
                current.play()
            }
        }
    }

    fun close() = synchronized(trackLock) {
        closed = true
        releaseTrackLocked()
    }
}

/**
 * Reads assistant messages aloud using automatic local-first routing (local Kokoro TTS when running,
 * else system TextToSpeech) or an explicit OpenAI-compatible streaming 24kHz PCM /audio/speech endpoint.
 * Failing local/online TTS falls back to system TextToSpeech automatically when allowed.
 */
class VoiceReadAloudController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val resolveAutoConfig: ((VoiceSettings) -> TtsRequestConfig)? = null,
    private val systemUtteranceErrorMessage: (Int?) -> String = { code ->
        if (code == null) "Read-aloud failed." else "Read-aloud failed. (TTS error $code)"
    }
) {
    private val appContext = context.applicationContext
    private val audioClient = OpenAiAudioClient()

    private val _state = MutableStateFlow(ReadAloudState())
    val state: StateFlow<ReadAloudState> = _state.asStateFlow()

    private var speakJob: Job? = null
    private var activeTrack: CascadedTtsSession? = null
    private var activeAudioLease: VoiceReadAloudAudioLease? = null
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

    fun toggleLocalVoicePreview(voice: String, sampleText: String, speed: Float = 1.0f) {
        val previewId = "local-voice-preview"
        val current = _state.value
        if (current.isSpeaking && current.speakingMessageId == previewId) {
            stop()
            return
        }
        stop()
        val text = sampleText.trim()
        if (text.isEmpty()) return
        val lease = VoiceReadAloudAudioLease(appContext) { stop() }
        setActiveAudioLease(lease)
        if (!lease.acquire()) {
            releaseActiveAudioLease(lease)
            _state.value = ReadAloudState(speakingMessageId = null, isSpeaking = false, error = "Audio busy.")
            return
        }
        _state.value = ReadAloudState(speakingMessageId = previewId, isSpeaking = true, error = null)
        val config = TtsRequestConfig(
            provider = TtsProviderKind.APP_LOCAL,
            baseUrl = "",
            model = "",
            voice = voice,
            speed = speed,
            allowSystemFallback = false,
        )
        speakJob = scope.launch(Dispatchers.IO) {
            try {
                speakSentencesWithConfig(listOf(text), config)
                if (isActive) _state.value = ReadAloudState(speakingMessageId = null, isSpeaking = false)
            } catch (t: Throwable) {
                if (isActive) {
                    _state.value = ReadAloudState(
                        speakingMessageId = null,
                        isSpeaking = false,
                        error = t.message ?: "Voice preview failed."
                    )
                }
            } finally {
                releaseActiveAudioLease(lease)
            }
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

        val lease = VoiceReadAloudAudioLease(appContext) { stop() }
        setActiveAudioLease(lease)
        if (!lease.acquire()) {
            releaseActiveAudioLease(lease)
            _state.value = ReadAloudState(speakingMessageId = null, isSpeaking = false, error = "Audio busy.")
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
            } finally {
                releaseActiveAudioLease(lease)
            }
        }
    }

    fun stop() {
        speakJob?.cancel()
        speakJob = null
        stopSystemTts()
        releaseActiveTrack()
        releaseActiveAudioLease()
        // This controller owns its playback job, track and focus, not the app-wide model
        // instances. Their existing idle timers release them after the last actual use.
        _state.value = ReadAloudState(speakingMessageId = null, isSpeaking = false, error = null)
    }

    fun release() {
        stop()
        runCatching { ttsEngine?.shutdown() }
        ttsEngine = null
        ttsReady = null
    }

    internal fun openCascadedTtsSession(): CascadedTtsSession = CascadedTtsSession()

    internal fun stopSystemTts() {
        runCatching { ttsEngine?.stop() }
        completeAllUtterances()
    }

    internal suspend fun synthesizePcm(
        sentence: String,
        config: TtsRequestConfig,
        onChunk: suspend (ByteArray) -> Unit
    ) {
        if (config.provider == TtsProviderKind.APP_LOCAL) {
            AndroidVoiceInference.synthesize(appContext, sentence, config.voice, config.speed).collect(onChunk)
            return
        }
        val apiKey = VoicePreferences.getApiKeyForEndpoint(appContext, VoiceCredentialSlot.VOICE_MODE_TTS, config.baseUrl)
            ?: error("The read-aloud service changed. Start reading again.")
        audioClient.synthesizeToStream(
            baseUrl = config.baseUrl,
            apiKey = apiKey,
            model = config.model,
            voice = config.voice,
            text = sentence,
            speed = config.speed,
            onPcmChunk = onChunk
        ).getOrThrow()
    }

    internal suspend fun speakSystemSentence(sentence: String, speed: Float) {
        if (sentence.isBlank()) return
        speakViaSystemTts(listOf(sentence), speed)
    }

    internal fun resolveEffectiveTtsConfig(settings: VoiceSettings): TtsRequestConfig {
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
            voice = if (settings.ttsProvider == TtsProviderKind.APP_LOCAL) settings.localTtsVoice else settings.ttsVoice,
            speed = settings.ttsSpeed,
            allowSystemFallback = false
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
            TtsProviderKind.APP_LOCAL -> speakViaPcmTts(sentences, config, onAmplitude)
            TtsProviderKind.OPENAI_COMPATIBLE -> {
                try {
                    speakViaPcmTts(sentences, config, onAmplitude)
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
                        utteranceId?.let {
                            pendingUtterances.remove(it)?.completeExceptionally(
                                IllegalStateException(systemUtteranceErrorMessage(null))
                            )
                        }
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        utteranceId?.let {
                            pendingUtterances.remove(it)?.completeExceptionally(
                                IllegalStateException(systemUtteranceErrorMessage(errorCode))
                            )
                        }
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
        VoiceDeviceObservation.systemTtsOfflineAvailable(offlineVoice != null)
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
                done.invokeOnCompletion { failure ->
                    if (cont.isActive) {
                        if (failure == null) cont.resume(Unit) else cont.resumeWithException(failure)
                    }
                }
                cont.invokeOnCancellation {
                    pendingUtterances.remove(utteranceId)
                    runCatching { engine.stop() }
                }
            }
        }
    }

    private suspend fun speakViaPcmTts(
        sentences: List<String>,
        config: TtsRequestConfig,
        onAmplitude: (Float) -> Unit = {}
    ) {
        val track = CascadedTtsSession()
        activeTrack = track
        try {
            for (sentence in sentences) {
                synthesizePcm(sentence, config) { chunk ->
                    track.writePcm(chunk, 0L, { 0L }, onAmplitude)
                }
                track.finishSegment(0L, { 0L }, onAmplitude)
            }
            track.awaitDrained(0L) { 0L }
        } finally {
            onAmplitude(0f)
            releaseActiveTrack(track)
        }
    }

    @Synchronized
    private fun releaseActiveTrack(expected: CascadedTtsSession? = null) {
        val track = activeTrack ?: return
        if (expected != null && track !== expected) return
        activeTrack = null
        track.close()
    }

    @Synchronized
    private fun setActiveAudioLease(lease: VoiceReadAloudAudioLease) {
        activeAudioLease?.close()
        activeAudioLease = lease
    }

    @Synchronized
    private fun releaseActiveAudioLease(expected: VoiceReadAloudAudioLease? = null) {
        val lease = activeAudioLease ?: return
        if (expected != null && lease !== expected) return
        activeAudioLease = null
        lease.close()
    }

    private fun completeAllUtterances() {
        pendingUtterances.values.forEach { it.complete(Unit) }
        pendingUtterances.clear()
    }
}
