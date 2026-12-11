package ai.antigem.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
            isDark = false
        )
        assertTrue(full.contains("ResizeObserver"))
        assertTrue(full.contains("antiGemini.onHeight"))
        assertTrue(full.contains("antiGemini.onError"))

        val frag = buildInteractiveDocument("<div>hello</div>", isDark = true)
        assertTrue(frag.contains("<!DOCTYPE html>"))
        assertTrue(frag.contains("#60A5FA"))
        assertTrue(frag.contains("ResizeObserver"))
    }
}
