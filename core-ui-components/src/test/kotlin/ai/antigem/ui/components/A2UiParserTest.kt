package ai.antigem.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class A2UiParserTest {

    @Test
    fun parsesCompactCardWithMetricsProgressStatusAndBarChart() {
        val raw = """
            {
              "title": "Agent 任务概览",
              "subtitle": "示例数据",
              "blocks": [
                {
                  "type": "metrics",
                  "items": [
                    { "label": "总任务", "value": "24" },
                    { "label": "已完成", "value": "18", "tone": "success" },
                    { "label": "执行中", "value": "6", "tone": "info" }
                  ]
                },
                {
                  "type": "progress",
                  "items": [
                    { "label": "Codex", "value": 8, "max": 10 },
                    { "label": "OpenCode", "value": 4, "max": 6, "tone": "info" }
                  ]
                },
                {
                  "type": "status",
                  "items": [
                    { "status": "ok", "title": "zsh 5.9", "badge": "已装" },
                    { "status": "error", "title": "fish", "detail": "未装" }
                  ]
                },
                {
                  "type": "bar_chart",
                  "categories": ["Codex", "Antigravity", "OpenCode"],
                  "series": ["已完成", "执行中"],
                  "values": [[8, 6, 4], [2, 2, 2]]
                }
              ]
            }
        """.trimIndent()

        val doc = parseA2UiDocument(raw)
        assertNotNull(doc)
        assertEquals("Agent 任务概览", doc!!.title)
        assertEquals("示例数据", doc.subtitle)
        assertEquals(4, doc.blocks.size)

        val metrics = doc.blocks[0] as A2UiNode.Metrics
        assertEquals(3, metrics.items.size)
        assertEquals(A2UiTone.SUCCESS, metrics.items[1].tone)

        val progress = doc.blocks[1] as A2UiNode.ProgressList
        assertEquals(2, progress.items.size)
        assertEquals(8.0, progress.items[0].value, 0.001)
        assertEquals(10.0, progress.items[0].max, 0.001)

        val status = doc.blocks[2] as A2UiNode.StatusList
        assertEquals(A2UiTone.SUCCESS, status.items[0].status)
        assertEquals(A2UiTone.ERROR, status.items[1].status)

        val chart = doc.blocks[3] as A2UiNode.BarChart
        assertEquals(listOf("Codex", "Antigravity", "OpenCode"), chart.categories)
        assertEquals(2, chart.series.size)
        assertEquals(listOf(8.0, 6.0, 4.0), chart.series[0].values)
    }

    @Test
    fun parsesOfficialA2UiV1EnvelopesWithDataModelBinding() {
        val raw = """
            [
            {"createSurface":{"surfaceId":"s1","title":"环境检查"}},
            {"updateDataModel":{"surfaceId":"s1","path":"/tasks","value":{"total":"24","done":"18"}}},
            {"updateComponents":{"surfaceId":"s1","components":[
              {"id":"root","component":"Column","children":["row1","s1"]},
              {"id":"row1","component":"Row","children":["m1","m2"]},
              {"id":"m1","component":"Metric","label":"总任务","value":{"path":"/tasks/total"}},
              {"id":"m2","component":"Metric","label":"已完成","value":{"path":"/tasks/done"},"tone":"success"},
              {"id":"s1","component":"StatusItem","status":"ok","title":"zsh 5.9","detail":"已就绪"}
            ]}}
            ]
        """.trimIndent()

        val doc = parseA2UiDocument(raw)
        assertNotNull(doc)
        assertEquals("环境检查", doc!!.title)
        assertEquals(2, doc.blocks.size)

        val metrics = doc.blocks[0] as A2UiNode.Metrics
        assertEquals("24", metrics.items[0].value)
        assertEquals("18", metrics.items[1].value)
        assertEquals(A2UiTone.SUCCESS, metrics.items[1].tone)

        val status = doc.blocks[1] as A2UiNode.StatusList
        assertEquals("zsh 5.9", status.items[0].title)
    }

    @Test
    fun resolvesOfficialAtPathBindingsInExistingChart() {
        val raw = """
            {"version":"1.0","createSurface":{"surfaceId":"chart"}}
            {"version":"1.0","updateDataModel":{"surfaceId":"chart","path":"/stats","value":{"label":"Done","value":8}}}
            {"version":"1.0","updateComponents":{"surfaceId":"chart","components":[{"id":"root","component":"BarChart","categories":[{"@path":"/stats/label"}],"values":[{"@path":"/stats/value"}]}]}}
        """.trimIndent()

        val chart = parseA2UiDocument(raw)?.blocks?.singleOrNull() as? A2UiNode.BarChart
        assertNotNull(chart)
        assertEquals(listOf("Done"), chart!!.categories)
        assertEquals(listOf(8.0), chart.series.single().values)
    }

    @Test
    fun returnsNullOnMalformedJsonSoRendererFallsBackToCodeBlock() {
        assertNull(parseA2UiDocument("{ not valid json"))
        assertNull(parseA2UiDocument(""))
    }

    @Test
    fun markdownParserRecognizesA2UiFence() {
        val blocks = parseMarkdownBlocks("```a2ui\n{\"title\":\"Hi\",\"blocks\":[{\"type\":\"divider\"}]}\n```")
        assertEquals(1, blocks.size)
        val a2ui = blocks[0] as MarkdownBlock.A2Ui
        assertTrue(a2ui.complete)
    }
}
