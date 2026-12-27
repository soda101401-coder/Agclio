package ai.antigem.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Outline
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewOutlineProvider
import android.webkit.JavascriptInterface

internal class InteractiveUiJsBridge(
    private val context: Context,
    private val onToast: (String) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val callbacks = PreviewCallbackLease()
    private val documentLease get() = callbacks.document

    fun bindDocument(lease: String) = callbacks.bindDocument(lease)
    fun invalidateHost() = callbacks.invalidateHost()

    private fun postForLease(lease: String, action: () -> Unit) {
        val captured = callbacks.capture(lease) ?: return
        mainHandler.post {
            if (callbacks.isCurrent(captured)) action()
        }
    }

    var onHeight: ((Int) -> Unit)? = null
    var onError: ((String) -> Unit)? = null

    @JavascriptInterface
    fun showToast(message: String) {
        postForLease(documentLease) { onToast(message) }
    }

    @JavascriptInterface
    fun copyToClipboard(text: String) {
        postForLease(documentLease) {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = ClipData.newPlainText("Interactive UI", text)
            clipboard.setPrimaryClip(clip)
            onToast("已复制到剪贴板")
        }
    }

    @JavascriptInterface
    fun onHeight(cssHeight: Int) = onDocumentHeight(documentLease, cssHeight)

    @JavascriptInterface
    fun onDocumentHeight(lease: String, cssHeight: Int) {
        if (cssHeight > 0) postForLease(lease) { onHeight?.invoke(cssHeight) }
    }

    @JavascriptInterface
    fun onError(message: String) = onDocumentError(documentLease, message)

    @JavascriptInterface
    fun onDocumentError(lease: String, message: String) {
        val clean = message.trim()
        if (clean.isNotEmpty()) postForLease(lease) { onError?.invoke(clean) }
    }
}

internal class InteractiveWebPageView(
    context: Context
) : PreviewWebView(context) {
    val bridge = InteractiveUiJsBridge(context) { AppToastHelper.showToast(it) }
    private var fullscreen = false
    private var measuringInline = true
    private var cornerRadiusPx = 0f

    private val previewOutline = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
            outline.setRoundRect(0, 0, view.width, view.height, cornerRadiusPx)
        }
    }

    init {
        outlineProvider = previewOutline
        isVerticalScrollBarEnabled = false
        isHorizontalScrollBarEnabled = false
        addJavascriptInterface(bridge, "antiGemini")
    }

    fun setPresentation(fill: Boolean, radius: Float) {
        if (cornerRadiusPx != radius) {
            cornerRadiusPx = radius
            clipToOutline = radius > 0f
            invalidateOutline()
        }
        val measurementChanged = measuringInline != !fill
        measuringInline = !fill
        if (fullscreen == fill) {
            if (measurementChanged && documentVisible) applyPresentation()
            return
        }
        fullscreen = fill
        isVerticalScrollBarEnabled = fill
        settings.builtInZoomControls = fill
        if (documentVisible) applyPresentation()
    }

    fun clearHostCallbacks(pauseMeasurement: Boolean = true) {
        bridge.invalidateHost()
        if (measuringInline) {
            measuringInline = false
            if (pauseMeasurement && documentVisible && !rendererGone) {
                evaluateJavascript("window.__agclioSetInlineMeasurement?.(false);", null)
            }
        }
        bridge.onHeight = null
        bridge.onError = null
        onNavigationStarted = null
        onNavigationFinished = null
        onLoadFailure = null
        onRendererExit = null
        onPageVisible = null
    }

    override fun onPreviewReleased() { clearHostCallbacks(pauseMeasurement = false) }

    override fun onDocumentVisible() {
        applyPresentation()
    }

    private fun applyPresentation() {
        evaluateJavascript(
            """(function(fullscreen, measuringInline) {
                const current = document.getElementById('agclio-inline-fit');
                const viewport = document.getElementById('agclio-default-viewport');
                if (viewport) {
                    viewport.content = 'width=device-width, initial-scale=1.0, maximum-scale=' + (fullscreen ? '3.0' : '1.0');
                }
                if (fullscreen && current) {
                    window.__agclioInlineFitStyle = current;
                    current.remove();
                } else if (!fullscreen && !current && window.__agclioInlineFitStyle) {
                    document.head.appendChild(window.__agclioInlineFitStyle);
                }
                if (window.__agclioSetInlineMeasurement) window.__agclioSetInlineMeasurement(measuringInline);
            })($fullscreen,$measuringInline)""".trimIndent(),
            null
        )
    }
}
