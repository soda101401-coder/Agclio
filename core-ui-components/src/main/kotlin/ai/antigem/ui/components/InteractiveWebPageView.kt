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
    var onHeight: ((Int) -> Unit)? = null
    var onError: ((String) -> Unit)? = null

    @JavascriptInterface
    fun showToast(message: String) {
        mainHandler.post { onToast(message) }
    }

    @JavascriptInterface
    fun copyToClipboard(text: String) {
        mainHandler.post {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = ClipData.newPlainText("Interactive UI", text)
            clipboard.setPrimaryClip(clip)
            onToast("已复制到剪贴板")
        }
    }

    @JavascriptInterface
    fun onHeight(cssHeight: Int) {
        if (cssHeight > 0) {
            mainHandler.post { onHeight?.invoke(cssHeight) }
        }
    }

    @JavascriptInterface
    fun onError(message: String) {
        val clean = message.trim()
        if (clean.isNotEmpty()) {
            mainHandler.post { onError?.invoke(clean) }
        }
    }
}

internal class InteractiveWebPageView(
    context: Context
) : PreviewWebView(context) {
    val bridge = InteractiveUiJsBridge(context) { AppToastHelper.showToast(it) }
    private var fullscreen = false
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
        if (fullscreen == fill) return
        fullscreen = fill
        isVerticalScrollBarEnabled = fill
        settings.builtInZoomControls = fill
        if (documentVisible) applyPresentation()
    }

    fun clearHostCallbacks() {
        bridge.onHeight = null
        bridge.onError = null
        onLoadFailure = null
        onRendererExit = null
        onPageVisible = null
    }

    override fun onDocumentVisible() {
        applyPresentation()
    }

    private fun applyPresentation() {
        evaluateJavascript(
            """(function(fullscreen) {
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
                if (!fullscreen && window.__agclioReportHeight) window.__agclioReportHeight();
            })($fullscreen)""".trimIndent(),
            null
        )
    }
}
