package com.agclio.ui.webpreview

import android.webkit.RenderProcessGoneDetail
import android.webkit.WebView
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.test.junit4.createComposeRule
import com.agclio.ui.components.ChatWebViewCache
import com.agclio.ui.components.PreviewWebViewHost
import com.agclio.ui.components.RendererSafeWebViewClient
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class WebViewRendererRecoveryTest {
    @get:Rule val compose = createComposeRule()

    @Test fun rendererLossDestroysOnlyItsWebViewChildAndNotifiesOnce() {
        lateinit var first: WebView
        lateinit var second: WebView
        lateinit var firstHost: PreviewWebViewHost
        lateinit var secondHost: PreviewWebViewHost
        compose.setContent {
            Column {
                AndroidView(factory = { context ->
                    first = WebView(context)
                    PreviewWebViewHost(context, first).also { firstHost = it }
                })
                AndroidView(factory = { context ->
                    second = WebView(context)
                    PreviewWebViewHost(context, second).also { secondHost = it }
                })
            }
        }
        compose.runOnIdle {
            var notified = 0
            val client = RendererSafeWebViewClient { view ->
                assertSame(first, view)
                assertNull(firstHost.mountedWebView())
                assertNull(firstHost.releaseWebView())
                notified++
            }
            first.webViewClient = client
            val exit = object : RenderProcessGoneDetail() {
                override fun didCrash() = true
                override fun rendererPriorityAtExit() = WebView.RENDERER_PRIORITY_BOUND
            }
            try {
                assertTrue(client.onRenderProcessGone(first, exit))
                assertFalse(client.isActive)
                assertTrue(client.onRenderProcessGone(first, exit))
                assertEquals(1, notified)
                assertSame(second, secondHost.mountedWebView())
            } finally {
                firstHost.releaseWebView()?.let { ChatWebViewCache.destroyView(it, rendererAlive = false) }
                secondHost.releaseWebView()?.let { ChatWebViewCache.destroyView(it) }
            }
        }
    }
}
