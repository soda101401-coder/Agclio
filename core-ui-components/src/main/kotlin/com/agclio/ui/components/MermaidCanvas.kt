package com.agclio.ui.components

import com.agclio.data.render.RenderBundle
import android.annotation.SuppressLint
import android.content.Context
import android.view.MotionEvent
import android.view.ViewConfiguration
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
import androidx.compose.ui.unit.dp
import kotlin.math.abs

internal const val MERMAID_INLINE_MAX_HEIGHT_DP = 400

private class MermaidPage(context: Context) : WebView(context) {
    var onMetrics: ((Int, Boolean) -> Unit)? = null
    var allowHorizontalPan: Boolean = false

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var panningHorizontally = false

    // Expose only the measurement callback, never the WebView or clipboard operations.
    val measurement = object {
        @JavascriptInterface
        fun report(cssPixels: Int) {
            if (cssPixels > 0) post { onMetrics?.invoke(cssPixels, false) }
        }

        @JavascriptInterface
        fun reportMetrics(cssPixels: Int, canScrollX: Boolean) {
            if (cssPixels > 0) post { onMetrics?.invoke(cssPixels, canScrollX) }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!allowHorizontalPan) return super.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                panningHorizontally = false
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = abs(event.x - downX)
                val dy = abs(event.y - downY)
                if (!panningHorizontally && dx > touchSlop && dx > dy * 1.15f) {
                    panningHorizontally = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                } else if (!panningHorizontally && dy > touchSlop && dy > dx) {
                    parent?.requestDisallowInterceptTouchEvent(false)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (panningHorizontally) {
                    parent?.requestDisallowInterceptTouchEvent(false)
                    panningHorizontally = false
                }
            }
        }
        return super.onTouchEvent(event)
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun MermaidCanvas(
    html: String,
    onOverflowChanged: (Boolean) -> Unit = {},
    onHorizontalScrollableChanged: (Boolean) -> Unit = {}
) {
    val slot = keptWebViewSlot("mermaid")
    val cache = LocalChatWebViewCache.current
    var height by remember(slot) {
        mutableIntStateOf((slot?.let { cache?.height(it) } ?: 140).coerceAtMost(MERMAID_INLINE_MAX_HEIGHT_DP))
    }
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
            page.onMetrics = { measured, canScrollX ->
                val overflowing = measured > MERMAID_INLINE_MAX_HEIGHT_DP
                val next = measured.coerceIn(110, MERMAID_INLINE_MAX_HEIGHT_DP)
                height = next
                page.allowHorizontalPan = canScrollX
                onOverflowChanged(overflowing)
                onHorizontalScrollableChanged(canScrollX)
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
