package ai.antigem.data.session

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement

internal fun CoroutineScope.launchNativeSessionAction(
    client: AgclioSessionClient,
    key: SessionKey,
    action: String,
    params: JsonElement,
    headers: () -> Map<String, String>,
    mayDispatch: () -> Boolean,
    mayDeliver: () -> Boolean,
    onResult: ((JsonElement) -> Unit)? = null,
    onFailure: (String?) -> Unit,
) {
    launch {
        if (!mayDispatch()) return@launch
        val extraHeaders = headers()
        if (!mayDispatch()) return@launch
        client.nativeAction(key, action, params, extraHeaders)
            .onSuccess { if (onResult != null && mayDeliver()) onResult(it) }
            .onFailure { error ->
                if (error is CancellationException) throw error
                if (mayDeliver()) onFailure(error.message)
            }
    }
}
