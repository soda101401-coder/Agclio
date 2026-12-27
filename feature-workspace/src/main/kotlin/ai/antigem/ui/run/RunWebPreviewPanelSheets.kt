package ai.antigem.ui.run

import ai.antigem.core.resources.R
import ai.antigem.data.webpreview.WebPreviewBridge
import ai.antigem.data.webpreview.WebPreviewSource
import ai.antigem.data.webpreview.WebPreviewState
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.components.PreviewWebView
import android.content.Context
import android.webkit.CookieManager
import androidx.compose.runtime.Composable
import java.net.URI
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.json.JSONObject

@Composable
internal fun WebPreviewPanelSheets(
    showAnnotateSheet: Boolean,
    showDiagnosticSheet: Boolean,
    showEnvSheet: Boolean,
    currentState: () -> WebPreviewState,
    activeWebView: () -> PreviewWebView?,
    context: Context,
    scope: CoroutineScope,
    onDismissAnnotation: () -> Unit,
    onDismissDiagnostics: () -> Unit,
    onDismissEnvironment: () -> Unit,
    sendPins: suspend () -> Unit,
    sendRenderedPageToChat: suspend (String, String?) -> Boolean,
    loadTarget: (String, WebPreviewSource?) -> Unit,
) {
    val state = currentState()
    if (showAnnotateSheet && state.pinnedElements.isNotEmpty()) {
        PinAnnotationSheet(
            pin = state.pinnedElements.last(),
            pinCount = state.pinnedElements.size,
            onDismiss = { onDismissAnnotation() },
            onSave = { note, intent ->
                WebPreviewBridge.updateLastPinAnnotation(note, intent)
                onDismissAnnotation()
            },
            onSendNow = { note, intent ->
                WebPreviewBridge.updateLastPinAnnotation(note, intent)
                onDismissAnnotation()
                scope.launch { sendPins() }
            },
        )
    }

    if (showDiagnosticSheet) {
        DiagnosticPeekSheet(
            url = state.url,
            onDismiss = { onDismissDiagnostics() },
            onHighlightSelector = { sel ->
                onDismissDiagnostics()
                activeWebView()?.evaluateJavascript(
                    "window.__agclioPreview?.highlightSelector(${JSONObject.quote(sel)});",
                    null
                )
            },
            onFixInChat = { prompt ->
                onDismissDiagnostics()
                scope.launch { sendRenderedPageToChat(prompt,null) }
            },
        )
    }

    if (showEnvSheet) {
        EnvironmentToolsSheet(
            colorScheme = state.colorScheme,
            motionPaused = state.motionPaused,
            networkSim = state.networkSim,
            recentRoutes = state.recentRoutes,
            onColorScheme = { mode ->
                WebPreviewBridge.updateState { it.copy(colorScheme = mode) }
                activeWebView()?.evaluateJavascript("window.__agclioPreview?.setColorScheme('$mode');", null)
            },
            onMotionPaused = { paused ->
                WebPreviewBridge.updateState { it.copy(motionPaused = paused) }
                activeWebView()?.evaluateJavascript("window.__agclioPreview?.setMotionPaused($paused);", null)
            },
            onNetworkSim = { sim ->
                WebPreviewBridge.updateState { it.copy(networkSim = sim) }
                activeWebView()?.evaluateJavascript("window.__agclioPreview?.setNetworkSim('$sim');", null)
            },
            onCleanSlate = {
                onDismissEnvironment()
                runCatching { CookieManager.getInstance().removeAllCookies(null) }
                activeWebView()?.let { wv ->
                    wv.clearCache(true)
                    wv.evaluateJavascript("window.__agclioPreview?.clearClientState();", null)
                    wv.reloadPreview()
                }
                AppToastHelper.showToast(context.getString(R.string.run_preview_clean_slate_done), ChatToastType.SUCCESS)
            },
            onJumpRoute = { route ->
                onDismissEnvironment()
                val origin = runCatching {
                    val u = URI(currentState().url)
                    val p = if (u.port > 0) ":${u.port}" else ""
                    "${u.scheme}://${u.host}$p"
                }.getOrNull()
                if (!origin.isNullOrBlank()) loadTarget("$origin$route", currentState().source)
            },
            onDismiss = { onDismissEnvironment() },
        )
    }
}
