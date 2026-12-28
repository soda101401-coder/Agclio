package com.agclio.core.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoTrendModelsTest {

    @Test
    fun parseEvaluateJavascriptResultUnwrapsQuotedJsonString() {
        val rawJs = "\"{\\\"sourceUrl\\\":\\\"https://douhot.douyin.com/square\\\",\\\"pageTitle\\\":\\\"抖音热点宝\\\",\\\"items\\\":[{\\\"title\\\":\\\"百元无线麦实测\\\",\\\"metric\\\":\\\"热度 320万\\\"}],\\\"textExcerpt\\\":\\\"测试正文\\\"}\""
        val parsed = TrendDomExtractor.parseEvaluateJavascriptResult(
            rawJsResult = rawJs,
            fallbackUrl = "https://douhot.douyin.com/",
            fallbackTitle = "fallback",
            nicheNote = "  数码测评 ",
        )

        assertEquals("https://douhot.douyin.com/square", parsed.sourceUrl)
        assertEquals("抖音热点宝", parsed.pageTitle)
        assertEquals("数码测评", parsed.nicheNote)
        assertEquals(1, parsed.items.size)
        assertEquals("百元无线麦实测", parsed.items.first().title)
        assertEquals("热度 320万", parsed.items.first().metric)
        assertEquals("测试正文", parsed.textExcerpt)
    }

    @Test
    fun normalizeInputUrlHandlesBareHostsAndRejectsPlainWords() {
        assertEquals("https://douhot.douyin.com/", TrendDomExtractor.normalizeInputUrl("douhot.douyin.com/"))
        assertEquals("https://example.com/a", TrendDomExtractor.normalizeInputUrl("https://example.com/a"))
        assertNull(TrendDomExtractor.normalizeInputUrl("数码 测评"))
        assertNull(TrendDomExtractor.normalizeInputUrl("   "))
    }

    @Test
    fun buildTrendAnalysisPromptReferencesSkillSnapshotAndActivePlan() {
        val summary = TrendSnapshotSummary(
            snapshotId = "vt_123_abcd",
            sourceUrl = "https://douhot.douyin.com/",
            sourceHost = "douhot.douyin.com",
            pageTitle = "抖音热点宝 - 上升榜",
            nicheNote = "数码测评",
            itemCount = 18,
        )
        val prompt = TrendDomExtractor.buildTrendAnalysisPrompt(
            summary = summary,
            activePlanId = "vp_456",
            activeFileName = "demo.mp4",
        )

        assertTrue(prompt.contains("video-trend"))
        assertTrue(prompt.contains("snapshotId=vt_123_abcd"))
        assertTrue(prompt.contains("数码测评"))
        assertTrue(prompt.contains("planId=vp_456"))
        assertTrue(prompt.contains("video_plan"))
    }
}
