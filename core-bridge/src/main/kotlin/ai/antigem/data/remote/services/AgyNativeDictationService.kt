package ai.antigem.data.remote.services

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow

/** Bound to the caller's original AgyHubPinnedOperation; no automatic reconnect or replay. */
suspend fun streamAgyHubAudio(
    hubUrl: String,
    cascadeId: String?,
    audio: Flow<ByteArray>,
    onReady: suspend () -> Unit,
    onPartial: suspend (String) -> Unit,
): Result<String> = try {
    val pin = checkNotNull(kotlin.coroutines.coroutineContext[AgyHubPinnedOperation])
    pin.verify()
    val rpc = AgyAudioTranscription(
        stream = { request -> boundAgyHubJsonStream(
            hubUrl, "StreamAudioTranscription", request, cascadeId = cascadeId
        ) },
        unary = { method, request -> withAgyHubJsonTimeout(hubUrl, 8, strictAccount = true) {
            it.unary(method, request)
        }.getOrThrow(); Unit },
    )
    val text = rpc.run(cascadeId, audio, { pin.verify(); onReady() }, { value -> pin.verify(); onPartial(value) })
    pin.verify()
    Result.success(text)
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Exception) {
    Result.failure(failure)
}

