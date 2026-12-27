package ai.antigem.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HtmlPreviewStudioTest {

    @Test
    fun parseHtmlLayerListJson_parsesLayersAndSelectedId() {
        val payload = """
            {
              "selectedId": "layer-2",
              "layers": [
                {"id": "layer-1", "label": "主标题", "visible": true, "opacity": 0.9, "zIndex": 3, "canEditText": true},
                {"id": "layer-2", "label": "视觉卡片", "visible": false, "opacity": 1.5, "zIndex": 1, "canEditText": false}
              ]
            }
        """.trimIndent()

        val parsed = parseHtmlLayerListJson(payload)
        assertEquals("layer-2", parsed.selectedId)
        assertEquals(2, parsed.layers.size)

        val first = parsed.layers[0]
        assertEquals("layer-1", first.id)
        assertEquals("主标题", first.label)
        assertTrue(first.visible)
        assertEquals(0.9f, first.opacity, 0.001f)
        assertEquals(3, first.zIndex)
        assertTrue(first.canEditText)

        val second = parsed.layers[1]
        assertEquals("layer-2", second.id)
        assertFalse(second.visible)
        assertEquals(1.0f, second.opacity, 0.001f)
        assertFalse(second.canEditText)
    }

    @Test
    fun parseHtmlLayerListJson_handlesMalformedAndBlankGracefully() {
        assertTrue(parseHtmlLayerListJson("").layers.isEmpty())
        assertNull(parseHtmlLayerListJson("not-json").selectedId)
    }

    @Test
    fun unescapeJsEvalString_unescapesQuotedHtmlString() {
        val raw = "\"<!DOCTYPE html>\\n<html><body><h1 data-layer=\\\"title\\\">Hello</h1></body></html>\""
        val expected = "<!DOCTYPE html>\n<html><body><h1 data-layer=\"title\">Hello</h1></body></html>"
        assertEquals(expected, unescapeJsEvalString(raw))
        assertNull(unescapeJsEvalString("null"))
        assertNull(unescapeJsEvalString(null))
    }
}
