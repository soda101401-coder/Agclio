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

    @Test
    fun windowPlanner_skipsExtendedSilenceAndMergesCloseSpeechBursts() {
        val sr = 16_000
        val total = 60L * sr
        // Speech at 2s..5s, 5.8s..8s (gap 0.8s -> should merge), then long silence until 40s..45s
        val raw = listOf(
            SampleRange(2L * sr, 5L * sr),
            SampleRange((5.8 * sr).toLong(), 8L * sr),
            SampleRange(40L * sr, 45L * sr),
        )

        val planned = VoiceTranscriptionWindowPlanner.mergeAndBoundIntervals(
            rawIntervals = raw,
            totalSamples = total,
            sampleRate = sr,
        )

        assertEquals(2, planned.size)
        // First merged window covers ~1.75s..8.25s (with 250ms padding)
        assertEquals((1.75 * sr).toLong(), planned[0].startSample)
        assertEquals((8.25 * sr).toLong(), planned[0].endSample)
        // Second window covers ~39.75s..45.25s, skipping the 31s silent B-roll gap
        assertEquals((39.75 * sr).toLong(), planned[1].startSample)
        assertEquals((45.25 * sr).toLong(), planned[1].endSample)
    }

    @Test
    fun windowPlanner_splitsLongContinuousSpeechAtValley() {
        val sr = 16_000
        val total = 45L * sr
        val raw = listOf(SampleRange(0L, total))

        val planned = VoiceTranscriptionWindowPlanner.mergeAndBoundIntervals(
            rawIntervals = raw,
            totalSamples = total,
            sampleRate = sr,
            valleyFinder = { start, _ -> start + 19L * sr },
        )

        assertEquals(3, planned.size)
        assertEquals(0L, planned[0].startSample)
        assertEquals(19L * sr, planned[0].endSample)
        assertEquals(19L * sr, planned[1].startSample)
        assertEquals(38L * sr, planned[1].endSample)
        assertEquals(38L * sr, planned[2].startSample)
        assertEquals(45L * sr, planned[2].endSample)
    }

    @Test
    fun windowPlanner_energyFallbackDetectsActiveSpeechAndIgnoresSilence() {
        val sr = 16_000
        val samples = FloatArray(10 * sr) { 0f }
        // Loud speech burst from 3.0s to 5.0s
        for (i in (3 * sr) until (5 * sr)) {
            samples[i] = 0.2f
        }

        val detected = VoiceTranscriptionWindowPlanner.detectActiveEnergyIntervals(
            totalSamples = samples.size.toLong(),
            sampleRate = sr,
        ) { start, count ->
            samples.copyOfRange(start.toInt(), (start + count).toInt())
        }

        assertEquals(1, detected.size)
        assertEquals(3L * sr, detected[0].startSample)
        assertEquals(5L * sr, detected[0].endSample)
    }
}
