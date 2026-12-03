package ai.antigem.data.remote

import android.util.Log
import android.webkit.WebView

/**
 * Minimal UI-event and host-capability bridge registered once by `AntiGemApplication` so
 * `data.remote`, `data.voice`, and `data.render` never import `ui.*` directly.
 */
object DataUiBridge {
    private const val TAG = "DataUiBridge"

    @Volatile
    var showToast: (message: String, isError: Boolean, isSuccess: Boolean) -> Unit = { message, isError, _ ->
        if (isError) Log.w(TAG, message) else Log.i(TAG, message)
    }

    @Volatile
    var onWebViewRendererGone: ((WebView) -> Unit)? = null

    /** Host-provided remote file downloader (wired to FileExplorerApi.download in AntiGemApplication). */
    @Volatile
    var downloadRemoteFile: (suspend (remotePath: String, destination: java.io.File, onProgress: (Long, Long) -> Unit) -> Pair<Boolean, String?>)? = null

    @Volatile var localBridgeDefaultPortProvider: () -> Int = { 8769 }
    @Volatile var localBridgeBoundPortProvider: () -> Int = { 8769 }
    fun localBridgeDefaultPort(): Int = localBridgeDefaultPortProvider()
    fun localBridgeBoundPort(): Int = localBridgeBoundPortProvider()

    @Volatile var stopForegroundService: ((android.content.Context) -> Unit)? = null
}
