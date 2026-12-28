package com.agclio.data.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidVoiceInferenceTimingTest {

    @Test
    fun mergeTimedTokens_skipsControlTagsAndMergesLatinSubwords() {
        val tokens = arrayOf(
            "<|zh|>",
            "<|NEUTRAL|>",
            "<|Speech|>",
            "\u2581你",
            "好",
            "，",
            "\u2581Ag",
            "cl",
            "io",
            "。",
        )
        val timestamps = floatArrayOf(0f, 0f, 0f, 0.10f, 0.25f, 0.35f, 0.50f, 0.60f, 0.70f, 0.85f)

        val merged = AndroidVoiceInference.mergeTimedTokens(
            tokens = tokens,
            timestampsSec = timestamps,
            fallbackText = "你好，Agclio。",
            windowStartMs = 10_000L,
            windowDurationMs = 2_000L,
        )

        assertEquals(3, merged.size)
        assertEquals("你", merged[0].text)
        assertEquals(10_100L, merged[0].startMs)
        assertEquals("好，", merged[1].text)
        assertEquals("Agclio。", merged[2].text)
        assertEquals(10_500L, merged[2].startMs)
        assertTrue(merged[2].endMs > merged[2].startMs)
    }

    @Test
    fun mergeTimedTokens_mergesEnglishContractionsAndPreservesOpeningQuotes() {
        val tokens = arrayOf("\u2581don", "'", "t", "\u2581\"", "hi", "\"")
        val timestamps = floatArrayOf(0.10f, 0.18f, 0.22f, 0.40f, 0.45f, 0.60f)

        val merged = AndroidVoiceInference.mergeTimedTokens(
            tokens = tokens,
            timestampsSec = timestamps,
            fallbackText = "don't \"hi\"",
            windowStartMs = 0L,
            windowDurationMs = 1_000L,
        )

        assertEquals("don't", merged[0].text)
        assertTrue("Opening quote should not glue onto don't", !merged[0].text.endsWith("\""))
    }

    @Test
    fun mergeTimedTokens_clampsTailTokensStrictlyToWindowEnd() {
        val tokens = arrayOf("\u2581尾", "词")
        val timestamps = floatArrayOf(1.98f, 1.995f)

        val merged = AndroidVoiceInference.mergeTimedTokens(
            tokens = tokens,
            timestampsSec = timestamps,
            fallbackText = "尾词",
            windowStartMs = 10_000L,
            windowDurationMs = 2_000L,
        )

        assertEquals(2, merged.size)
        assertTrue(merged.all { it.endMs <= 12_000L && it.endMs > it.startMs })
        assertTrue(merged[1].startMs >= merged[0].startMs)
    }

    @Test
    fun mergeTimedTokens_fallsBackLinearlyWhenTimestampsMissing() {
        val merged = AndroidVoiceInference.mergeTimedTokens(
            tokens = emptyArray(),
            timestampsSec = FloatArray(0),
            fallbackText = "<|zh|>今天 test 一下",
            windowStartMs = 5_000L,
            windowDurationMs = 1_500L,
        )

        assertEquals(listOf("今", "天", "test", "一", "下"), merged.map { it.text })
        assertEquals(5_000L, merged.first().startMs)
        assertTrue(merged.last().endMs <= 6_500L)
    }

    @Test
    fun findSplitSampleIndex_picksSilenceValleyInsideSearchBand() {
        val sr = 16_000
        // 30 seconds of loud tone, with a 0.4 s silence valley at 15.0 s .. 15.4 s
        val samples = FloatArray(30 * sr) { 0.4f }
        for (i in (15 * sr) until (15 * sr + sr * 4 / 10)) {
            samples[i] = 0.0f
        }

        val split = AndroidVoiceInference.findSplitSampleIndex(samples, 0, samples.size, sr)
        assertTrue(
            "Expected split near 15.0s..15.4s valley, got ${split.toFloat() / sr}s",
            split in (15 * sr)..(15 * sr + sr * 4 / 10),
        )
    }
}
