package ai.antigem.core.voice

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream

internal suspend fun runCodexVoiceSession(
    transport: CodexRealtimeTransport,
    startAudio: ((ByteArray) -> Unit) -> Boolean,
    onEvent: (CodexRealtimeEvent) -> Unit,
) = coroutineScope {
    val audio = Channel<ByteArray>(capacity = 24, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val ready = CompletableDeferred<Unit>()
    val ended = CompletableDeferred<String>()
    try {
        if (!transport.usesPeerAudio && !startAudio { audio.trySend(it) }) return@coroutineScope
        transport.start { event ->
            when (event) {
                CodexRealtimeEvent.Started, is CodexRealtimeEvent.OutputAudioDelta -> ready.complete(Unit)
                is CodexRealtimeEvent.Error -> {
                    ended.complete(event.message)
                    ready.complete(Unit)
                }
                is CodexRealtimeEvent.Closed -> {
                    ended.complete(event.reason ?: "Codex realtime closed.")
                    ready.complete(Unit)
                }
                else -> Unit
            }
            onEvent(event)
        }.getOrThrow()
        check(withTimeoutOrNull(8_000L) { ready.await() } != null) { "Codex realtime voice handshake timed out." }

        val sender = if (transport.usesPeerAudio) null else launch(Dispatchers.IO) {
            val batch = ByteArrayOutputStream(4_800)
            for (frame in audio) {
                batch.write(frame)
                if (batch.size() >= 4_800) {
                    transport.appendAudio(batch.toByteArray())
                    batch.reset()
                }
            }
        }
        try {
            error(ended.await())
        } finally {
            sender?.cancel()
        }
    } finally {
        audio.cancel()
        withContext(NonCancellable) { transport.stop() }
    }
}
