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
    fun parsesTableBlockWithArrayAndObjectRows() {
        val raw = """
            {
              "blocks": [
                {
                  "type": "table",
                  "columns": ["项目", "状态", "耗时"],
                  "caption": "CI 结果",
                  "rows": [
                    ["构建", "通过", "2m10s"],
                    ["测试", "失败", "1m02s"]
                  ]
                },
                {
                  "type": "table",
                  "columns": ["键", "值"],
                  "rows": [
                    { "键": "版本", "值": "1.0.0" }
                  ]
                }
              ]
            }
        """.trimIndent()
        val doc = parseA2UiDocumentDetailed(raw).document
        assertNotNull(doc)

        val table = doc!!.blocks[0] as A2UiNode.Table
        assertEquals(listOf("项目", "状态", "耗时"), table.columns)
        assertEquals(2, table.rows.size)
        assertEquals(listOf("构建", "通过", "2m10s"), table.rows[0])
        assertEquals("CI 结果", table.caption)

        val objectTable = doc.blocks[1] as A2UiNode.Table
        assertEquals(listOf("版本", "1.0.0"), objectTable.rows[0])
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

    @Test
    fun parsesBarChartObjectSeriesAndValuesByCategoryAndAutoTransposesCategoryMajor() {
        val objectSeriesRaw = """
            {
              "title": "周报",
              "blocks": [
                {
                  "type": "bar_chart",
                  "categories": ["周一", "周二", "周三"],
                  "series": [
                    { "name": "已完成", "values": [8, 6, 4], "tone": "success" },
                    { "name": "进行中", "values": [2, 2, 1], "tone": "info" }
                  ]
                },
                {
                  "type": "bar_chart",
                  "categories": ["周一", "周二", "周三", "周四", "周五"],
                  "series": ["已完成", "进行中"],
                  "values": [[8, 2], [6, 2], [4, 1], [5, 3], [7, 0]]
                },
                {
                  "type": "bar_chart",
                  "categories": ["周一", "周二"],
                  "series": ["已完成", "进行中"],
                  "valuesByCategory": [[8, 2], [6, 3]]
                }
              ]
            }
        """.trimIndent()

        val doc = parseA2UiDocument(objectSeriesRaw)
        assertNotNull(doc)
        assertEquals(3, doc!!.blocks.size)

        val chartA = doc.blocks[0] as A2UiNode.BarChart
        assertEquals(2, chartA.series.size)
        assertEquals(listOf(8.0, 6.0, 4.0), chartA.series[0].values)
        assertEquals(A2UiTone.SUCCESS, chartA.series[0].tone)

        val chartTransposed = doc.blocks[1] as A2UiNode.BarChart
        assertEquals(2, chartTransposed.series.size)
        assertEquals("已完成", chartTransposed.series[0].name)
        assertEquals(listOf(8.0, 6.0, 4.0, 5.0, 7.0), chartTransposed.series[0].values)
        assertEquals("进行中", chartTransposed.series[1].name)
        assertEquals(listOf(2.0, 2.0, 1.0, 3.0, 0.0), chartTransposed.series[1].values)

        val chartByCategory = doc.blocks[2] as A2UiNode.BarChart
        assertEquals(listOf(8.0, 6.0), chartByCategory.series[0].values)
        assertEquals(listOf(2.0, 3.0), chartByCategory.series[1].values)
    }

    @Test
    fun parsesA2UiV1AtPathAndAgentToRendererEnvelope() {
        val raw = """
            [
            {"agent_to_renderer":{"createSurface":{"surfaceId":"s1","title":"V1 兼容"}}},
            {"agent_to_renderer":{"updateDataModel":{"surfaceId":"s1","path":"/kpi","value":{"done":"12"}}}},
            {"agent_to_renderer":{"updateComponents":{"surfaceId":"s1","components":[
              {"id":"root","component":"Column","children":["m1"]},
              {"id":"m1","component":"Metric","label":"已完成","value":{"@path":"/kpi/done"},"tone":"success"}
            ]}}}
            ]
        """.trimIndent()

        val doc = parseA2UiDocument(raw)
        assertNotNull(doc)
        assertEquals("V1 兼容", doc!!.title)
        val metrics = doc.blocks[0] as A2UiNode.Metrics
        assertEquals("12", metrics.items[0].value)
    }

    @Test
    fun detailedParserReturnsDiagnosticReasonOnFailure() {
        val syntaxErr = parseA2UiDocumentDetailed("{ bad json")
        assertNull(syntaxErr.document)
        assertNotNull(syntaxErr.error)
        assertTrue(syntaxErr.error!!.contains("JSON 语法错误"))

        val emptyBlocks = parseA2UiDocumentDetailed("""{"blocks":[]}""")
        assertNull(emptyBlocks.document)
        assertNotNull(emptyBlocks.error)
    }

    @Test
    fun parsesOfficialA2UiV1BasicCatalogForNativeCompose() {
        val raw = """
            [
            {"agent_to_renderer":{"createSurface":{"surfaceId":"deploy_cfg","title":"发布参数确认"}}},
            {"agent_to_renderer":{"updateDataModel":{"surfaceId":"deploy_cfg","path":"/cfg","value":{"branch":"main","env":"staging","canary":20,"notify":true}}}},
            {"agent_to_renderer":{"updateComponents":{"surfaceId":"deploy_cfg","components":[
              {"id":"root","component":"Column","children":["h1","f_branch","p_env","s_canary","c_notify","row_btn"]},
              {"id":"h1","component":"Text","text":"目标分支：${'$'}{/cfg/branch}","variant":"body"},
              {"id":"f_branch","component":"TextField","label":"分支名称","value":{"@path":"/cfg/branch"}},
              {"id":"p_env","component":"ChoicePicker","label":"目标环境","maxAllowedSelections":1,"selections":{"@path":"/cfg/env"},"options":[{"label":"Staging","value":"staging"},{"label":"Production","value":"production"}]},
              {"id":"s_canary","component":"Slider","label":"灰度比例","min":0,"max":100,"value":{"@path":"/cfg/canary"}},
              {"id":"c_notify","component":"CheckBox","label":"完成后发送通知","value":{"@path":"/cfg/notify"}},
              {"id":"row_btn","component":"Row","children":["btn_ok","btn_cancel"]},
              {"id":"btn_ok","component":"Button","label":"确认发布","primary":true,"action":{"name":"confirm_deploy"}},
              {"id":"btn_cancel","component":"Button","label":"取消","action":{"name":"cancel_deploy"}}
            ]}}}
            ]
        """.trimIndent()

        val doc = parseA2UiDocument(raw)
        assertNotNull(doc)
        assertEquals("deploy_cfg", doc!!.surfaceId)
        assertEquals("发布参数确认", doc.title)
        assertEquals(6, doc.blocks.size)

        val text = doc.blocks[0] as A2UiNode.TextBlock
        assertEquals("目标分支：main", text.text)

        val field = doc.blocks[1] as A2UiNode.TextFieldBlock
        assertEquals("main", field.initialValue)
        assertEquals("/cfg/branch", field.bindPath)

        val picker = doc.blocks[2] as A2UiNode.ChoicePickerBlock
        assertEquals(listOf("staging"), picker.initialSelections)
        assertEquals(false, picker.multiSelect)

        val slider = doc.blocks[3] as A2UiNode.SliderBlock
        assertEquals(20.0, slider.initialValue, 0.001)

        val check = doc.blocks[4] as A2UiNode.CheckBoxBlock
        assertEquals(true, check.initialChecked)

        val row = doc.blocks[5] as A2UiNode.RowGroup
        assertEquals(2, row.children.size)
        val okBtn = row.children[0] as A2UiNode.ButtonBlock
        assertEquals("confirm_deploy", okBtn.actionName)
        assertEquals(true, okBtn.primary)
    }

    @Test
    fun missingChartValuesDoNotMoveLaterCategories() {
        val raw = """{"blocks":[{"type":"bar_chart","categories":["A","B","C"],"values":[2,null,9]}]}"""
        val chart = requireNotNull(parseA2UiDocument(raw)).blocks.single() as A2UiNode.BarChart
        assertEquals(listOf("A", "B", "C"), chart.categories)
        val values = chart.series.single().values
        assertEquals(3, values.size)
        assertTrue(values[1].isNaN())
        assertEquals(9.0, values[2], 0.001)
    }


    @Test
    fun parsesSwitchIconAndMultiTypeChartsAndPreservesLiveTemplate() {
        val raw = """
            [
            {"agent_to_renderer":{"createSurface":{"surfaceId":"dash","title":"可视化仪表盘"}}},
            {"agent_to_renderer":{"updateDataModel":{"surfaceId":"dash","path":"/cfg","value":{"auto":true,"rate":40}}}},
            {"agent_to_renderer":{"updateComponents":{"surfaceId":"dash","components":[
              {"id":"root","component":"Column","children":["t1","sw1","ic1","c_line","c_donut"]},
              {"id":"t1","component":"Text","text":"当前比率：${'$'}{/cfg/rate}%","variant":"body"},
              {"id":"sw1","component":"Switch","label":"自动同步","description":"实时更新图表","value":{"@path":"/cfg/auto"}},
              {"id":"ic1","component":"Icon","name":"account_circle","label":"当前账号","tone":"info"},
              {"id":"c_line","component":"Chart","chartType":"area","title":"趋势","categories":["周一","周二","周三"],"values":[12,28,22]},
              {"id":"c_donut","component":"DonutChart","title":"占比","items":[{"label":"原生","value":70},{"label":"WebUI","value":30}]}
            ]}}}
            ]
        """.trimIndent()

        val doc = requireNotNull(parseA2UiDocument(raw))
        assertEquals(5, doc.blocks.size)

        val text = doc.blocks[0] as A2UiNode.TextBlock
        assertEquals("当前比率：40%", text.text)
        assertEquals("当前比率：\${/cfg/rate}%", text.template)

        val sw = doc.blocks[1] as A2UiNode.SwitchBlock
        assertEquals("自动同步", sw.label)
        assertEquals("实时更新图表", sw.description)
        assertEquals(true, sw.initialChecked)
        assertEquals("/cfg/auto", sw.bindPath)

        val icon = doc.blocks[2] as A2UiNode.IconBlock
        assertEquals("account_circle", icon.name)
        assertEquals(A2UiTone.INFO, icon.tone)

        val area = doc.blocks[3] as A2UiNode.BarChart
        assertEquals(A2UiChartType.AREA, area.chartType)
        assertEquals(listOf(12.0, 28.0, 22.0), area.series.single().values)

        val donut = doc.blocks[4] as A2UiNode.BarChart
        assertEquals(A2UiChartType.DONUT, donut.chartType)
        assertEquals(listOf("原生", "WebUI"), donut.categories)
        assertEquals(listOf(70.0, 30.0), donut.series.single().values)
    }


    @Test fun percentageAndProgressLabelFollowTheCardContract() {
        assertEquals(0.01f, gaugeFraction(1.0), 0.00001f)
        assertEquals(0.005f, gaugeFraction(0.5), 0.00001f)
        assertEquals(1f, gaugeFraction(100.0), 0f)
        val doc = parseA2UiDocument("""{"blocks":[
          {"type":"progress","items":[{"label":"同步","value":2,"max":3,"displayText":"剩余一项"}]},
          {"type":"gauge","value":"NaN"}
        ]}""")!!
        val progress = doc.blocks.single() as A2UiNode.ProgressList
        assertEquals("剩余一项", progress.items.single().displayText)
    }

    @Test fun gaugeSupportsCustomMinMaxAndDisplayText() {
        assertEquals(0.64f, gaugeFraction(3.2, min = 0.0, max = 5.0), 0.0001f)
        assertEquals(0.5f, gaugeFraction(150.0, min = 100.0, max = 200.0), 0.0001f)
        val doc = parseA2UiDocument("""{"blocks":[
          {"type":"gauge","value":3.2,"min":0,"max":5,"display":"3.2/5","label":"评分","tone":"success"}
        ]}""")!!
        val gauge = doc.blocks.single() as A2UiNode.Gauge
        assertEquals(3.2, gauge.value, 0.0001)
        assertEquals(0.0, gauge.min, 0.0001)
        assertEquals(5.0, gauge.max, 0.0001)
        assertEquals("3.2/5", gauge.display)
        assertEquals(A2UiTone.SUCCESS, gauge.tone)
    }

    @Test fun splitsMixedTableBlocksIntoStandaloneCards() {
        val doc = parseA2UiDocument("""{"title":"裁决","blocks":[
          {"type":"donut","title":"去向","items":[{"label":"成立","value":4},{"label":"证伪","value":1}]},
          {"type":"table","columns":["批评","裁决"],"rows":[["gauge","成立"]]}
        ]}""")!!
        val groups = splitA2UiCardGroups(doc.blocks)
        assertEquals(2, groups.size)
        val chart = groups[0].single() as A2UiNode.BarChart
        assertEquals(A2UiChartType.DONUT, chart.chartType)
        assertEquals(listOf("成立", "证伪"), chart.categories)
        assertEquals(listOf(4.0, 1.0), chart.series.single().values)
        val table = groups[1].single() as A2UiNode.Table
        assertEquals(listOf("批评", "裁决"), table.columns)
        assertEquals(listOf(listOf("gauge", "成立")), table.rows)
    }

    @Test
    fun parsesRichTableNewChartTypesCompareToneAndLabeledHeatmap() {
        val raw = """
            {
              "title": "扩展原生卡片",
              "blocks": [
                {
                  "type": "table",
                  "sortable": true,
                  "columns": ["服务", "状态", "P95", "成功率", "走势"],
                  "rows": [
                    [
                      "支付回调",
                      { "badge": "异常", "tone": "error" },
                      { "text": "486ms", "delta": "+168ms", "deltaTone": "error", "numeric": true },
                      { "text": "97.1%", "progress": 97.1, "max": 100, "tone": "error" },
                      { "sparkline": [185, 240, 310, 486], "tone": "error" }
                    ]
                  ]
                },
                {
                  "type": "chart",
                  "chartType": "horizontal_bar",
                  "categories": ["编译", "单测"],
                  "series": [{ "name": "耗时", "values": [38.4, 19.6] }]
                },
                {
                  "type": "chart",
                  "chartType": "stacked_bar",
                  "categories": ["周一", "周二"],
                  "series": [
                    { "name": "编译", "values": [32, 40] },
                    { "name": "单测", "values": [18, 22] }
                  ]
                },
                {
                  "type": "chart",
                  "chartType": "radar",
                  "categories": ["速度", "省Token", "一致性", "自由度", "定制性"],
                  "series": [{ "name": "a2ui", "values": [96, 95, 98, 52, 48] }]
                },
                {
                  "type": "compare",
                  "items": [
                    { "label": "错误率", "before": "0.2%", "after": "2.9%", "delta": "+2.7%", "tone": "error" }
                  ]
                },
                {
                  "type": "heatmap",
                  "columns": 3,
                  "rowLabels": ["W1", "W2"],
                  "colLabels": ["一", "二", "三"],
                  "unit": "次",
                  "values": [2, 5, 8, 6, 11, 7]
                }
              ]
            }
        """.trimIndent()

        val doc = requireNotNull(parseA2UiDocument(raw))
        assertEquals(6, doc.blocks.size)

        val table = doc.blocks[0] as A2UiNode.Table
        assertTrue(table.sortable)
        assertEquals(listOf("支付回调", "异常", "486ms", "97.1%", ""), table.rows.single())
        val rich = table.richRows.single()
        assertEquals("异常", rich[1].badge)
        assertEquals(A2UiTone.ERROR, rich[1].tone)
        assertEquals("+168ms", rich[2].delta)
        assertEquals(A2UiTone.ERROR, rich[2].deltaTone)
        assertEquals(97.1, rich[3].progress!!, 0.001)
        assertEquals(listOf(185.0, 240.0, 310.0, 486.0), rich[4].sparkline)

        assertEquals(A2UiChartType.HORIZONTAL_BAR, (doc.blocks[1] as A2UiNode.BarChart).chartType)
        assertEquals(A2UiChartType.STACKED_BAR, (doc.blocks[2] as A2UiNode.BarChart).chartType)
        assertEquals(A2UiChartType.RADAR, (doc.blocks[3] as A2UiNode.BarChart).chartType)

        val compare = doc.blocks[4] as A2UiNode.Compare
        assertEquals(A2UiTone.ERROR, compare.items.single().tone)

        val heatmap = doc.blocks[5] as A2UiNode.Heatmap
        assertEquals(3, heatmap.columns)
        assertEquals(listOf("W1", "W2"), heatmap.rowLabels)
        assertEquals(listOf("一", "二", "三"), heatmap.colLabels)
        assertEquals("次", heatmap.unit)
    }

    @Test
    fun fitsNarrowTwoColumnTableInsidePhoneWidthWithoutOverflow() {
        val widths = computeResponsiveColumnWidths(
            naturalWidths = listOf(175f, 260f),
            minWidths = listOf(84f, 84f),
            availableWidthDp = 320f,
            fitToViewport = true
        )
        assertEquals(2, widths.size)
        assertEquals(320f, widths.sum(), 0.5f)
        assertTrue(widths[0] in 84f..160f)
        assertTrue(widths[1] > widths[0])
    }

    @Test
    fun fitsFourColumnCompactTableInsidePhoneWidthWithoutCrushingFirstColumn() {
        val widths = computeResponsiveColumnWidths(
            naturalWidths = listOf(112f, 146f, 146f, 140f),
            minWidths = listOf(72f, 76f, 76f, 72f),
            availableWidthDp = 312f,
            fitToViewport = true
        )
        assertEquals(4, widths.size)
        assertEquals(312f, widths.sum(), 0.5f)
        assertTrue(widths.all { it >= 72f })
    }
}
