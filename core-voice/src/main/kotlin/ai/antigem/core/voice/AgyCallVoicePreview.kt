package ai.antigem.core.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/** Plays a short native Hub sample using the authorized call target, not system or cloud TTS. */
internal class AgyCallVoicePreview(
    private val app: Context,
    private val scope: CoroutineScope,
    private val client: AgyVoiceClient,
) {
    private val generation = AtomicLong()
    private var job: Job? = null
    private val _playing = MutableStateFlow<String?>(null)
    val playing = _playing.asStateFlow()

    fun stop() {
        generation.incrementAndGet()
        job?.cancel()
        job = null
        _playing.value = null
    }

    fun play(target: AgyVoiceTarget, voice: String, onError: (String) -> Unit) {
        val wasPlaying = _playing.value == voice
        stop()
        if (wasPlaying || !target.isCurrent()) return
        val ticket = generation.get()
        _playing.value = voice
        job = scope.launch(Dispatchers.Main.immediate) {
            var file: File? = null
            var player: MediaPlayer? = null
            try {
                val destination = File.createTempFile("agy-preview-", ".mp3", app.cacheDir)
                file = destination
                withContext(Dispatchers.IO) { destination.writeBytes(client.fetchVoicePreview(target, voice)) }
                check(target.isCurrent() && generation.get() == ticket)
                val media = MediaPlayer()
                player = media
                media.setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                media.setDataSource(destination.absolutePath)
                suspendCancellableCoroutine<Unit> { continuation ->
                    media.setOnPreparedListener {
                        if (continuation.isActive && target.isCurrent()) {
                            runCatching { media.start() }.onFailure { continuation.resumeWithException(it) }
                        } else if (continuation.isActive) continuation.resume(Unit)
                    }
                    media.setOnCompletionListener {
                        if (continuation.isActive) continuation.resume(Unit)
                    }
                    media.setOnErrorListener { _, what, extra ->
                        if (continuation.isActive) continuation.resumeWithException(
                            IllegalStateException("AGY voice sample playback failed ($what/$extra)."))
                        true
                    }
                    media.prepareAsync()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (generation.get() == ticket && target.isCurrent()) {
                    onError(failure.message ?: "AGY voice sample unavailable.")
                }
            } finally {
                player?.release()
                file?.delete()
                if (generation.get() == ticket) _playing.value = null
            }
        }
    }
}
