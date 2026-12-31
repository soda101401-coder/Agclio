package com.agclio.ui.webpreview

import android.view.View
import android.widget.FrameLayout
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import com.agclio.core.resources.R
import com.agclio.ui.components.InteractiveUiView
import com.agclio.ui.components.PreviewWebView
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class LivePreviewFullscreenRevisionTest {
    @get:Rule val compose = createComposeRule()

    @Test fun fileRewriteNeverDismissesFullscreenAndShowsNewDocumentWhenReady() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = Files.createTempDirectory(context.cacheDir.toPath(), "live-preview-test-").toFile()
        val file = File(directory, "report.html")
        fun document(title: String) = "<html><head><title>$title</title></head><body>$title</body></html>"
        val openLabel = context.getString(R.string.interactive_ui_view_open_fullscreen)
        val closeLabel = context.getString(R.string.interactive_ui_view_exit_fullscreen)
        val downloadLabel = context.getString(R.string.interactive_ui_view_download)
        val loadingLabel = context.getString(R.string.interactive_ui_view_loading_page)
        val missingLabel = context.getString(R.string.interactive_ui_view_waiting_local_file, file.name)
        fun waitForText(text: String, inDialog: Boolean = false) {
            compose.waitUntil(timeoutMillis = 12_000) {
                if (inDialog) {
                    compose.onAllNodes(hasText(text) and hasAnyAncestor(isDialog())).fetchSemanticsNodes().isNotEmpty()
                } else {
                    compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
                }
            }
        }
        fun closeNodeId() = compose.onNodeWithContentDescription(closeLabel).fetchSemanticsNode().id
        lateinit var root: View
        lateinit var page: PreviewWebView
        lateinit var inlineHost: FrameLayout
        lateinit var fullHost: FrameLayout
        fun assertEmptyFullscreenHost() = compose.runOnIdle {
            assertTrue(fullHost.isAttachedToWindow)
            assertEquals(0, fullHost.childCount)
            assertTrue(inlineHost.isAttachedToWindow)
        }
        fun assertRestoredFullscreenHost() {
            compose.waitUntil(timeoutMillis = 12_000) { compose.runOnIdle { page.parent === fullHost && page.documentVisible } }
            compose.runOnIdle { assertSame(page, fullHost.getChildAt(0)) }
        }
        try {
            file.writeText(document("Initial report"))
            compose.setContent {
                root = LocalView.current
                InteractiveUiView(htmlCode = "", title = file.name, filePath = file.absolutePath)
            }
            waitForText(openLabel)
            compose.waitUntil(timeoutMillis = 12_000) { compose.runOnIdle { firstPreview(root)?.documentVisible == true } }
            compose.runOnIdle {
                page = checkNotNull(firstPreview(root))
                inlineHost = page.parent as FrameLayout
            }
            compose.onNodeWithText(openLabel).performClick()
            compose.onNodeWithContentDescription(closeLabel).assertExists()
            val originalCloseNode = closeNodeId()
            compose.waitUntil(timeoutMillis = 12_000) { compose.runOnIdle { page.parent !== inlineHost && page.isAttachedToWindow } }
            compose.runOnIdle { fullHost = page.parent as FrameLayout }

            RandomAccessFile(file, "rw").use { it.setLength(0) }
            waitForText(loadingLabel, inDialog = true)
            assertEquals(originalCloseNode, closeNodeId())
            compose.onNodeWithContentDescription(downloadLabel).assertIsNotEnabled()
            assertEmptyFullscreenHost()

            file.writeText(document("Updated report"))
            waitForText("Updated report", inDialog = true)
            assertRestoredFullscreenHost()
            // Wait for the current document's title/action in fullscreen, not the inline card.
            assertEquals(originalCloseNode, closeNodeId())

            Files.move(file.toPath(), File(directory, "old.html").toPath(), StandardCopyOption.ATOMIC_MOVE)
            waitForText(missingLabel, inDialog = true)
            assertEquals(originalCloseNode, closeNodeId())
            compose.onNodeWithContentDescription(downloadLabel).assertIsNotEnabled()
            assertEmptyFullscreenHost()

            val temp = File(directory, "new.tmp").apply { writeText(document("Final report")) }
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE)
            waitForText("Final report", inDialog = true)
            assertRestoredFullscreenHost()
            assertEquals(originalCloseNode, closeNodeId())

            // Closing during the next incomplete write must be final; a late file revision
            // can update the inline card but cannot reopen a dismissed window.
            RandomAccessFile(file, "rw").use { it.setLength(0) }
            waitForText(loadingLabel, inDialog = true)
            compose.onNodeWithContentDescription(closeLabel).performClick()
            compose.waitUntil(timeoutMillis = 2_000) {
                compose.onAllNodesWithContentDescription(closeLabel).fetchSemanticsNodes().isEmpty()
            }
            file.writeText(document("After close"))
            waitForText("After close")
            assertEquals(0, compose.onAllNodesWithContentDescription(closeLabel).fetchSemanticsNodes().size)
        } finally { directory.deleteRecursively() }
    }
}
