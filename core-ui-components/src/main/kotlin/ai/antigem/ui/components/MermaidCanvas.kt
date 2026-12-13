package ai.antigem.ui.components

import ai.antigem.data.render.RenderBundle
import android.annotation.SuppressLint
import android.content.Context
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp

private class MermaidPage(context: Context) : WebView(context) {
    var onHeight: ((Int) -> Unit)? = null

    // Expose only the measurement callback, never the WebView or clipboard operations.
    val measurement = object {
        @JavascriptInterface
        fun report(cssPixels: Int) {
            if (cssPixels > 0) post { onHeight?.invoke(cssPixels) }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun MermaidCanvas(html: String) {
    val slot = keptWebViewSlot("mermaid")
    val cache = LocalChatWebViewCache.current
    var height by remember(slot) { mutableIntStateOf(slot?.let { cache?.height(it) } ?: 120) }
    // Keep pathological documents within Compose's packed layout constraints.
    val maxHeight = with(LocalDensity.current) { 32000.toDp().value.toInt() }
    KeptWebView(
        part = "mermaid",
        factory = { context ->
            MermaidPage(context).apply {
                setBackgroundColor(android.graphics.Color.TRANSPARENT)
                isVerticalScrollBarEnabled = false
                isHorizontalScrollBarEnabled = false
                settings.javaScriptEnabled = true
                settings.useWideViewPort = true
                settings.loadWithOverviewMode = false
                settings.setSupportZoom(false)
                webViewClient = RenderBundle.webViewClient(allowNetwork = true)
                addJavascriptInterface(measurement, "MermaidSize")
            }
        },
        update = { view ->
            val page = view as MermaidPage
            page.onHeight = { measured ->
                val next = measured.coerceAtMost(maxHeight)
                height = next
                if (slot != null) cache?.setHeight(slot, next)
            }
            if (page.tag != html) {
                page.tag = html
                page.loadDataWithBaseURL("https://cdn.jsdelivr.net", html, "text/html", "UTF-8", null)
            } else {
                page.evaluateJavascript("window.reportDiagramSize?.()", null)
            }
        },
        modifier = Modifier.fillMaxWidth().height(height.dp)
    )
}
