package ai.antigem.ui.run

import ai.antigem.data.webpreview.DesignTarget
import ai.antigem.data.webpreview.WebPreviewBridge
import ai.antigem.data.webpreview.WebPreviewScripts
import ai.antigem.data.webpreview.WebPreviewViewport
import ai.antigem.ui.components.PreviewWebView
import android.content.Context
import android.webkit.WebView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType

internal fun registerRunPreviewBridgeListener(
    wv: WebView,
    targetUrl: String,
    currentRules: Set<String>,
    activeWebView: () -> PreviewWebView?,
    scope: CoroutineScope,
    onRulesRegistered: (Set<String>) -> Unit,
) {
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return
    val rules = WebPreviewBridge.allowedOriginRulesFor(targetUrl)
    if (rules.isEmpty() || rules == currentRules) return
    runCatching { WebViewCompat.removeWebMessageListener(wv, WebPreviewScripts.BRIDGE_OBJECT_NAME) }
    runCatching {
        WebViewCompat.addWebMessageListener(
            wv,
            WebPreviewScripts.BRIDGE_OBJECT_NAME,
            rules,
        ) { view, message, sourceOrigin, isMainFrame, _ ->
            if (view !== activeWebView() || !isMainFrame) return@addWebMessageListener
            val originStr = sourceOrigin.toString().trimEnd('/')
            if (originStr !in rules) return@addWebMessageListener
            val raw = message.data ?: return@addWebMessageListener
            val epoch=WebPreviewBridge.currentDocumentEpoch()
            scope.launch(Dispatchers.Default) {
                WebPreviewBridge.handleBridgeMessage(raw,epoch)
            }
        }
        onRulesRegistered(rules)
    }
}

internal fun applyRunPreviewViewport(wv: PreviewWebView, viewport: WebPreviewViewport, reload: Boolean) {
    val desktop = viewport == WebPreviewViewport.DESKTOP
    wv.settings.userAgentString = if (desktop) DESKTOP_USER_AGENT else null
    val mode = viewport.name.lowercase()
    wv.evaluateJavascript("window.__agclioPreview?.setViewportMode('$mode');", null)
    if (reload && !wv.url.isNullOrBlank()) wv.reloadPreview()
}

internal suspend fun sendOwnedWebPreviewPageToChat(
    text: String,
    path: String?,
    owner: DesignTarget?,
    readyPage: () -> String?,
    activeWebView: () -> PreviewWebView?,
    selectedCheck: (DesignTarget) -> Boolean,
    lifecycleOwner: LifecycleOwner,
    requireRunSource: Boolean,
    context: Context,
    onSendToChat: suspend (String, String?, () -> Boolean) -> Boolean,
): Boolean {
    val source = WebPreviewBridge.state.value.source
    val page = readyPage()
    val view = activeWebView()
    val epoch = WebPreviewBridge.currentDocumentEpoch()
    fun stillRendered(): Boolean = canHandoffRenderedWebPreview(
        owner = owner,
        stillSelected = selectedCheck,
        documentCurrent = page != null && view != null && view === activeWebView() &&
            view.documentVisible && view.url == page && readyPage() == page &&
            WebPreviewBridge.currentDocumentEpoch() == epoch &&
            WebPreviewBridge.state.value.source === source &&
            lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED),
        runOwner = source?.binding?.target,
        runCurrent = source != null && page != null && source.permits(page),
        requireRunSource = requireRunSource,
    )
    if (!stillRendered()) {
        val message = if (owner == null || !selectedCheck(owner)) {
            "Select or reopen the current CLI conversation first"
        } else {
            "Preview changed or no longer belongs to this conversation"
        }
        AppToastHelper.showToast(message, ChatToastType.WARNING)
        return false
    }
    return onSendToChat(text, path, ::stillRendered)
}
