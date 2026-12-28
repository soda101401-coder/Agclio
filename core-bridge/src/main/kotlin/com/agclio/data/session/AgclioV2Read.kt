package com.agclio.data.session

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import java.io.IOException

/** A native directory read can wait for a server-side feature flag; cancellation
 * closes the actual HTTP call, including a body that has not finished arriving. */
internal suspend fun Call.awaitBridgeRead(): Pair<Int, String> = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            continuation.resumeWith(Result.failure(e))
        }
        override fun onResponse(call: Call, response: Response) {
            continuation.resumeWith(runCatching {
                response.use { it.code to it.body?.string().orEmpty() }
            })
        }
    })
}
