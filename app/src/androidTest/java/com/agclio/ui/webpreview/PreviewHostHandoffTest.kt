package com.agclio.ui.webpreview

import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebView
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import com.agclio.core.resources.R
import com.agclio.ui.components.CodeBlock
import com.agclio.ui.components.InteractiveUiView
import com.agclio.ui.components.PreviewWebView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Exercise the actual inline/fullscreen entry points, not a surrogate AndroidView. */
class PreviewHostHandoffTest {
    @get:Rule val compose = createComposeRule()

    private val html = "<html><head><title>Handoff fixture</title></head><body>HTML fixture</body></html>"

    @Test fun interactivePreviewKeepsInlineOwnerWhenMovingToFullscreenAndBack() {
        lateinit var root: View
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        compose.setContent {
            root = LocalView.current
            LazyColumn {
                item(key = "preview") { InteractiveUiView(htmlCode = html) }
            }
        }
        val open = context.getString(R.string.interactive_ui_view_open_fullscreen)
        compose.waitUntil(timeoutMillis = 12_000) {
            compose.onAllNodesWithText(open).fetchSemanticsNodes().isNotEmpty()
        }
        assertStableHandoff(root, open = {
            compose.onNodeWithText(open).performClick()
        }, close = {
            compose.onNodeWithContentDescription(context.getString(R.string.interactive_ui_view_exit_fullscreen)).performClick()
        })
    }

    @Test fun codePreviewKeepsInlineOwnerWhenMovingToFullscreenAndBack() {
        lateinit var root: View
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        compose.setContent {
            root = LocalView.current
            LazyColumn {
                item(key = "code") { CodeBlock(code = html, language = "html") }
            }
        }
        compose.onNodeWithText(context.getString(R.string.cloud_preview_preview)).performClick()
        assertStableHandoff(root, open = {
            compose.onNodeWithContentDescription(context.getString(R.string.code_block_fullscreen)).performClick()
        }, close = {
            compose.onNodeWithContentDescription(context.getString(R.string.accounts_ui_close)).performClick()
        })
    }

    @Test fun rendererExitReplacesChildWithoutReplacingComposeHolder() {
        lateinit var root: View
        lateinit var failed: PreviewWebView
        lateinit var host: FrameLayout
        compose.setContent {
            root = LocalView.current
            LazyColumn {
                item(key = "preview") { InteractiveUiView(htmlCode = html) }
            }
        }
        compose.waitUntil(timeoutMillis = 12_000) {
            compose.runOnIdle { firstPreview(root)?.documentVisible == true }
        }
        compose.runOnIdle {
            failed = checkNotNull(firstPreview(root))
            host = failed.parent as FrameLayout
            val detail = object : RenderProcessGoneDetail() {
                override fun didCrash() = true
                override fun rendererPriorityAtExit() = WebView.RENDERER_PRIORITY_BOUND
            }
            // Simulate Android's renderer-loss callback against the real attached
            // child; do not terminate any renderer process shared with other views.
            assertTrue(failed.webViewClient.onRenderProcessGone(failed, detail))
        }
        compose.waitUntil(timeoutMillis = 12_000) {
            compose.runOnIdle { firstPreview(root)?.let { it !== failed && it.documentVisible } == true }
        }
        compose.runOnIdle {
            val recovered = checkNotNull(firstPreview(root))
            assertNotSame(failed, recovered)
            assertSame(host, recovered.parent)
            assertTrue(host.isAttachedToWindow)
        }
    }

    private fun assertStableHandoff(root: View, open: () -> Unit, close: () -> Unit) {
        lateinit var page: PreviewWebView
        lateinit var inlineHost: FrameLayout
        compose.waitUntil(timeoutMillis = 12_000) {
            compose.runOnIdle { firstPreview(root)?.documentVisible == true }
        }
        compose.runOnIdle {
            page = checkNotNull(firstPreview(root))
            inlineHost = page.parent as FrameLayout
        }
        repeat(4) {
            open()
            compose.waitUntil(timeoutMillis = 12_000) { compose.runOnIdle { page.parent !== inlineHost && page.isAttachedToWindow } }
            compose.runOnIdle {
                assertTrue("inline holder must stay attached to its Compose owner", inlineHost.isAttachedToWindow)
                assertEquals(0, inlineHost.childCount)
                assertTrue(page.parent !== inlineHost)
                assertTrue(page.isAttachedToWindow)
            }
            close()
            compose.waitUntil(timeoutMillis = 12_000) { compose.runOnIdle { page.parent === inlineHost && page.isAttachedToWindow } }
            compose.runOnIdle {
                assertSame(inlineHost, page.parent)
                assertSame(page, firstPreview(root))
                assertTrue(page.documentVisible)
            }
        }
    }
}

internal fun firstPreview(view: View): PreviewWebView? {
    if (view is PreviewWebView) return view
    if (view is ViewGroup) {
        for (index in 0 until view.childCount) {
            firstPreview(view.getChildAt(index))?.let { return it }
        }
    }
    return null
}
