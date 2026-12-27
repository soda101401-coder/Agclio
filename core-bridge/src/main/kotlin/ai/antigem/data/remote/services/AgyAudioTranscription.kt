package ai.antigem.data.remote.services

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Base64

/** The native gRPC-Web stream owns readiness, text and completion; PCM is never queued across sessions. */
internal class AgyAudioTranscription(
    private val stream: (JSONObject) -> Flow<JSONObject>,
    private val unary: suspend (String, JSONObject) -> Unit,
) {
    suspend fun run(
        cascadeId: String?,
        audio: Flow<ByteArray>,
        onReady: suspend () -> Unit,
        onPartial: suspend (String) -> Unit,
    ): String = coroutineScope {
        val ready = CompletableDeferred<String>()
        val terminalFrame = CompletableDeferred<Unit>()
        val nativeTerminalSeen = java.util.concurrent.atomic.AtomicBoolean(false)
        val complete = CompletableDeferred<String>()
        var finalText = ""
        var endAttempted = false
        var lastAccepted = -1
        val request = JSONObject().put("mimeType", "audio/pcm;rate=16000")
        if (!cascadeId.isNullOrBlank()) request.put("cascadeId", cascadeId)
        val reader = launch(Dispatchers.IO) {
            var nativeComplete = false
            stream(request).collect { frame ->
                frame.optJSONObject("ready")?.let {
                    val sid = it.protoString("sessionId")
                    check(sid.isNotBlank() && ready.complete(sid)) { "AGY returned an invalid audio session." }
                }
                frame.optJSONObject("transcription")?.let {
                    check(ready.isCompleted && !nativeComplete) { "Audio transcript outside its session." }
                    val value = it.protoString("text")
                    if (it.protoBool("isFinal")) finalText = value
                    if (value.isNotBlank()) onPartial(value)
                }
                if (frame.has("complete") && !frame.isNull("complete")) {
                    check(ready.isCompleted) { "AGY completed audio before assigning a session." }
                    nativeComplete = true
                    nativeTerminalSeen.set(true)
                    terminalFrame.complete(Unit)
                }
            }
            check(nativeComplete) { "AGY transcription stream closed without completion." }
            complete.complete(finalText.trim())
        }
        reader.invokeOnCompletion { failure ->
            if (failure != null) {
                ready.completeExceptionally(failure)
                terminalFrame.completeExceptionally(failure)
                complete.completeExceptionally(failure)
            }
        }
        var sid: String? = null
        var writer: Deferred<Unit>? = null
        try {
            val sessionId = withTimeout(15_000) { ready.await() }
            sid = sessionId
            onReady()
            val sender = async(Dispatchers.IO) {
                val packet = ByteArrayOutputStream(3_200)
                suspend fun flush() {
                    if (packet.size() == 0) return
                    val next = lastAccepted + 1
                    check(next >= 0) { "AGY audio sequence exhausted." }
                    val data = Base64.getEncoder().encodeToString(packet.toByteArray())
                    unary("SendAudioChunk", JSONObject().put("sessionId", sessionId)
                        .put("data", data).put("sequenceNumber", next))
                    lastAccepted = next
                    packet.reset()
                }
                audio.collect { bytes ->
                    check(bytes.size % 2 == 0) { "Invalid PCM16 audio frame." }
                    var offset = 0
                    while (offset < bytes.size) {
                        val n = minOf(3_200 - packet.size(), bytes.size - offset)
                        packet.write(bytes, offset, n)
                        offset += n
                        if (packet.size() == 3_200) flush()
                    }
                }
                flush()
                endAttempted = true
                unary("EndAudioSession", endRequest(sessionId, lastAccepted))
            }
            writer = sender
            // A native completion may arrive while the mic is still active. Do not
            // wait for or submit more audio after that receipt.
            select<Unit> {
                sender.onAwait { }
                terminalFrame.onAwait { sender.cancelAndJoin() }
            }
            val text = withTimeout(15_000) { complete.await() }
            check(text.isNotBlank()) { "No final speech transcription was returned by AGY." }
            text
        } finally {
            reader.cancel()
            withContext(NonCancellable + Dispatchers.IO) {
                writer?.cancelAndJoin()
                val session = sid ?: if (ready.isCompleted) runCatching { ready.await() }.getOrNull() else null
                if (session != null && !endAttempted && !nativeTerminalSeen.get()) {
                    // Once End has been attempted, never replay a possibly accepted operation.
                    // Pin verification still applies during cancellation; no new owner is used.
                    runCatching { unary("EndAudioSession", endRequest(session, lastAccepted)) }
                }
            }
        }
    }

    private fun endRequest(sessionId: String, lastAccepted: Int) = JSONObject()
        .put("sessionId", sessionId)
        .put("lastSequenceNumber", lastAccepted.coerceAtLeast(0))
}
