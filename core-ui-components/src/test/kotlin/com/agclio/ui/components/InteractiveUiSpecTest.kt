package com.agclio.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InteractiveUiSpecTest {

    @Test
    fun parsesFileDirectiveWithOptionalTitle() {
        val spec = parseInteractiveUiSpec(
            """
            file: /workspace/demo/index.html
            title: 费用计算器预览
            """.trimIndent()
        )
        assertEquals("/workspace/demo/index.html", spec.filePath)
        assertEquals("费用计算器预览", spec.title)
        assertEquals("", spec.htmlCode)
    }

    @Test
    fun parsesJsonFileDirectiveAndDefaultsTitleToFileName() {
        val spec = parseInteractiveUiSpec("""{"file":"/tmp/dashboard.html"}""")
        assertEquals("/tmp/dashboard.html", spec.filePath)
        assertEquals("dashboard.html", spec.title)
    }

    @Test
    fun extractsTitleFromInlineHtmlDocument() {
        val html = "<!DOCTYPE html><html><head><title>模型对比器</title></head><body>Hi</body></html>"
        val spec = parseInteractiveUiSpec(html)
        assertNull(spec.filePath)
        assertEquals("模型对比器", spec.title)
        assertEquals(html, spec.htmlCode)
    }

    @Test
    fun injectsResizeAndErrorBridgeIntoFullAndFragmentDocuments() {
        val full = buildInteractiveDocument(
            "<!DOCTYPE html><html><head><title>T</title></head><body><p>ok</p></body></html>",
            isDark = false,
            documentLease = "document-one"
        )
        assertTrue(full.contains("ResizeObserver"))
        assertTrue(full.contains("requestAnimationFrame"))
        assertTrue(full.contains("var agclioDocumentLease = 'document-one'"))
        assertTrue(full.contains("onDocumentHeight(agclioDocumentLease, h)"))
        assertTrue(full.contains("antiGemini.onDocumentHeight"))
        assertTrue(full.contains("antiGemini.onDocumentError"))

        val frag = buildInteractiveDocument("<div>hello</div>", isDark = true)
        assertTrue(frag.contains("<!DOCTYPE html>"))
        assertTrue(frag.contains("#60A5FA"))
        assertTrue(frag.contains("ResizeObserver"))
    }

    @Test fun relativeFileTracksTheConversationProject() {
        assertEquals("/a/index.html", previewPath("index.html", "file:///a/"))
        assertEquals("/b/index.html", previewPath("./index.html", "/b"))
        assertEquals("/a/index.html", previewPath("file:///a/index.html", "/b"))
    }

    @Test fun chatPreviewNeverUsesTheActiveIdeProjectAsItsWorkspace() {
        assertNull(previewPath("index.html", null, "/another-project", chatPreview = true))
        assertNull(previewPath("index.html", "relative/path", "/another-project", chatPreview = true))
        assertEquals("/original/index.html", previewPath("index.html", "file:///original", "/another-project", chatPreview = true))
        assertEquals("/another-project/index.html", previewPath("index.html", null, "/another-project"))
        assertEquals("/original/index.html", previewPath("file:///original/index.html", null, "/another-project", chatPreview = true))
    }

    @Test fun malformedDirectiveFallsBackWithoutThrowing() {
        assertNull(parseInteractiveUiSpec("""{"file":[],"title":{}}""").filePath)
        assertEquals("index.html", parseInteractiveUiSpec("""{"file":"/a/index.html","title":{}}""").title)
    }

    @Test
    fun injectsThemeTokensAndDataThemeIntoFullAndFragmentDocuments() {
        val fullDark = buildInteractiveDocument(
            "<!DOCTYPE html><html><head><title>T</title></head><body><p>ok</p></body></html>",
            isDark = true
        )
        assertTrue(fullDark.contains("id=\"agclio-theme-vars\""))
        assertTrue(fullDark.contains("--agclio-bg: #18181B"))
        assertTrue(fullDark.contains("--agclio-accent: #60A5FA"))
        assertTrue(fullDark.contains("color-scheme: dark"))
        assertTrue(fullDark.contains("window.AGCLIO_THEME = 'dark'"))

        val fragLight = buildInteractiveDocument("<div>hi</div>", isDark = false)
        assertTrue(fragLight.contains("data-theme=\"light\""))
        assertTrue(fragLight.contains("--agclio-bg: #FFFFFF"))
        assertTrue(fragLight.contains("--agclio-accent: #2563EB"))
    }

    @Test
    fun marksTheGeneratedViewportAndPreservesAnAuthoredViewport() {
        val noViewport = "<!DOCTYPE html><html><head><title>T</title></head><body><div>hi</div></body></html>"
        val inlineDoc = buildInteractiveDocument(noViewport, isDark = false)
        assertTrue(inlineDoc.contains("name=\"viewport\""))
        assertTrue(inlineDoc.contains("id=\"agclio-default-viewport\""))
        assertTrue(inlineDoc.contains("id=\"agclio-inline-fit\""))
        assertTrue(inlineDoc.contains("min-height: 0 !important"))
        assertTrue(inlineDoc.contains("background: transparent !important"))
        assertTrue(inlineDoc.contains("padding: 0 !important"))

        val withViewport = "<!DOCTYPE html><html><head><meta name=\"viewport\" content=\"width=device-width, initial-scale=1\"></head><body></body></html>"
        val preserved = buildInteractiveDocument(withViewport, isDark = false)
        assertEquals(1, Regex("name=\"viewport\"").findAll(preserved).count())
        assertFalse(preserved.contains("id=\"agclio-default-viewport\""))
    }

    @Test
    fun buildsCleanHtmlDownloadFileNames() {
        assertEquals("index.html", buildHtmlDownloadFileName("Demo", "/tmp/demo/index.html"))
        assertEquals("模型对比器.html", buildHtmlDownloadFileName("模型对比器", null))
        assertEquals("my_app.html", buildHtmlDownloadFileName("my / app: *", null))
    }
}
