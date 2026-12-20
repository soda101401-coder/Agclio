package ai.antigem.data.webpreview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebPreviewBridgeTest {

    @Test
    fun extractDevUrls_stripsAnsiAndNormalizesLoopbackHosts() {
        val transcript = """
            \u001B[32m  VITE v6.1.0\u001B[0m  ready in 320 ms
              ➜  Local:   http://localhost:5173/
              ➜  Network: http://0.0.0.0:5173/
              ➜  API:     http://127.0.0.1:3000/api
              ➜  IPv6:    http://[::1]:8080/app
              ➜  Ignore:  http://localhost:80/
        """.trimIndent()

        val urls = WebPreviewBridge.extractDevUrls(transcript)
        assertEquals(
            listOf(
                "http://localhost:5173/",
                "http://127.0.0.1:3000/api",
                "http://localhost:8080/app",
            ),
            urls
        )
    }

    @Test
    fun normalizeUrl_handlesPortShorthandAndZeroHost() {
        assertEquals("http://localhost:5173", WebPreviewBridge.normalizeUrl("5173"))
        assertEquals("http://localhost:3000/login", WebPreviewBridge.normalizeUrl(":3000/login"))
        assertEquals("http://localhost:8080", WebPreviewBridge.normalizeUrl("http://0.0.0.0:8080"))
        assertEquals("http://localhost:4173", WebPreviewBridge.normalizeUrl("localhost:4173"))
        assertEquals("https://example.com", WebPreviewBridge.normalizeUrl("https://example.com"))
        assertEquals("", WebPreviewBridge.normalizeUrl("   "))
    }

    @Test
    fun allowedOriginRulesFor_usesExactSchemeHostPortWithoutWildcardPorts() {
        assertEquals(
            setOf("http://localhost:5173", "http://127.0.0.1:5173"),
            WebPreviewBridge.allowedOriginRulesFor("http://localhost:5173/dashboard?tab=1")
        )
        assertEquals(
            setOf("http://localhost:3000", "http://127.0.0.1:3000"),
            WebPreviewBridge.allowedOriginRulesFor("http://127.0.0.1:3000")
        )
        assertEquals(
            setOf("https://preview.example.com"),
            WebPreviewBridge.allowedOriginRulesFor("https://preview.example.com/path")
        )
        assertTrue(WebPreviewBridge.allowedOriginRulesFor("file:///etc/hosts").isEmpty())
        assertFalse(
            WebPreviewBridge.allowedOriginRulesFor("http://localhost:5173").any { it.contains(":*") }
        )
    }

    @Test
    fun pickedElementInfo_formatsPromptWithReactSourceWhenPresent() {
        val info = PickedElementInfo(
            url = "http://localhost:5173/",
            tag = "button",
            selector = "#submit-btn",
            text = "Save changes",
            rectSummary = "120×40 @ (24, 300)",
            stylesSummary = "display: flex; fontSize: 14px",
            reactComponent = "SaveButton",
            reactSource = "src/components/SaveButton.tsx:42",
        )
        val prompt = info.toChatPrompt()
        assertTrue(prompt.contains("`#submit-btn`"))
        assertTrue(prompt.contains("`SaveButton` (src/components/SaveButton.tsx:42)"))
        assertTrue(prompt.contains("Save changes"))
    }
}
