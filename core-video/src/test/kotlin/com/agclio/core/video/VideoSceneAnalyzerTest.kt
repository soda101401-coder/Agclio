package com.agclio.core.video

import org.junit.Assert.*
import org.junit.Test

class VideoSceneAnalyzerTest {
    private val dark = 0xff202020.toInt()
    private val light = 0xffeeeeee.toInt()
    private val red = 0xffe02020.toInt()
    private val blue = 0xff2020e0.toInt()

    private fun shot(i: Int, time: Long, rgb: Int, source: Long = time,
        srcStart: Long = 0, srcEnd: Long = 20_000, outStart: Long = 0) =
        VideoSceneAnalyzer.Sample(i, source, time, srcStart, srcEnd, outStart, IntArray(24) { rgb })

    @Test fun staticSamplesCollapseToOneActualMidpointRepresentative() {
        val observed = listOf(shot(3, 200, dark), shot(0, 800, dark), shot(2, 1700, dark), shot(1, 2800, dark))
        val scenes = VideoSceneAnalyzer.analyze(observed, 0, 3000, 12)
        assertEquals(1, scenes.size)
        assertEquals(VideoSceneAnalyzer.Scene(0, 3000, 2), scenes.single())
    }

    @Test fun hardCutReturnsTwoBoundedApproximateScenes() {
        val observed = (0..7).map { shot(it, it * 500L, if(it < 4) dark else light) }
        val scenes = VideoSceneAnalyzer.analyze(observed, 0, 4000, 12)
        assertEquals(2, scenes.size)
        assertEquals(1750L, scenes.first().endMs)
        assertEquals(1750L, scenes.last().startMs)
        assertTrue(scenes.first().representativeIndex < 4)
        assertTrue(scenes.last().representativeIndex >= 4)
        assertTrue(scenes.all { it.approximate })
    }

    @Test fun singleFlashDoesNotInventTwoScenes() {
        val observed = (0..7).map { shot(it, it * 500L, if(it == 4) light else dark) }
        assertEquals(1, VideoSceneAnalyzer.analyze(observed, 0, 4000, 12).size)
    }

    @Test fun continuousMotionDoesNotTriggerEverySample() {
        val observed = (0..11).map { i ->
            VideoSceneAnalyzer.Sample(i, i * 200L, i * 200L, 0, 20_000, 0,
                IntArray(24) { x -> if ((x + i) % 4 < 2) red else blue })
        }
        assertEquals(1, VideoSceneAnalyzer.analyze(observed, 0, 2400, 12).size)
    }

    @Test fun knownEditBoundaryUsesOutputCoordinateAndPreciseSourceOwnership() {
        val observed = listOf(shot(0, 0, dark, 1000, 1000, 2500, 0),
            shot(1, 1000, dark, 2000, 1000, 2500, 0),
            shot(2, 1600, dark, 5100, 5000, 6500, 1500),
            shot(3, 2600, dark, 6100, 5000, 6500, 1500))
        val scenes = VideoSceneAnalyzer.analyze(observed, 0, 3000, 12)
        assertEquals(2, scenes.size)
        assertEquals(1500L, scenes.first().endMs)
        assertEquals(1500L, scenes.last().startMs)
        assertTrue(scenes.last().representativeIndex >= 2)
    }

    @Test fun deduplicatesRealPtsAndBoundsRepresentativeBudget() {
        val observed = (0..16).flatMap { i ->
            val color = if(i % 2 == 0) red else light
            val ms = i * 1000L
            listOf(shot(i*2, ms, color), shot(i*2+1, ms, color))
        }
        val scenes = VideoSceneAnalyzer.analyze(observed, 0, 17_000, 3)
        assertTrue(scenes.size in 1..3)
        assertEquals(0L, scenes.first().startMs)
        assertEquals(17_000L, scenes.last().endMs)
        assertTrue(scenes.all { it.representativeIndex % 2 == 0 })
        assertEquals(scenes.size, scenes.map { it.representativeIndex }.distinct().size)
    }

    @Test fun sourceOutsideRequestedRangeOrWrongSegmentCannotSupplyEvidence() {
        val observed = listOf(shot(0, 100, dark), shot(1, 1200, blue, 20_500),
            shot(2, 1600, red), shot(3, 2500, dark))
        val scenes = VideoSceneAnalyzer.analyze(observed, 1000, 2000, 12)
        assertEquals(listOf(VideoSceneAnalyzer.Scene(1000, 2000, 2)), scenes)
    }
}
