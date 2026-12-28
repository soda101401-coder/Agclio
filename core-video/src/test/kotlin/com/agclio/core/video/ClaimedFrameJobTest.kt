package com.agclio.core.video

import org.junit.Assert.*
import org.junit.Test

class ClaimedFrameJobTest {
    private val plan = EditPlan(
        planId = "video-a", version = 4, style = EditStyle.NATURAL,
        aspectRatio = AspectRatio.PORTRAIT_9X16, captionPreset = CaptionPreset.OFF,
        safeZone = SafeZone(0f, 0f, 0f, 0f), probe = MediaProbe(10_000L, 480, 800),
        stats = PlanStats(outputDurationMs=5000),
        keptSegments = listOf(
            KeptSegment(0, 0L, 2000L, 0L, 2000L),
            KeptSegment(1, 5000L, 8000L, 2000L, 5000L),
        ),
    )
    private val a = VisualSample(0, 1000L, 1000L, 0L, 2000L, 0L)
    private val b = VisualSample(1, 2500L, 5500L, 5000L, 8000L, 2000L)
    private fun job() = ClaimedFrameJob("frames-1", "video-a", 4, plan,
        listOf(1000L, 2500L), listOf(a,b), "sync")

    @Test fun exactFixedVersionSamplesRoundTrip() {
        val j = job()
        val raw = VideoBridgeClient.json.encodeToString(ClaimedFrameJob.serializer(), j)
        assertEquals(j, VideoBridgeClient.json.decodeFromString(ClaimedFrameJob.serializer(), raw).validate())
    }

    @Test fun actualNativePtsMapsOnlyInsideTheRetainedSegment() {
        assertEquals(2200L, b.outputTime(5200L))
        assertEquals(2000L, b.outputTime(5000L))
        assertNull(b.outputTime(4999L))
        assertNull(b.outputTime(8000L))
        assertNull(b.outputTime(1000L))
    }

    @Test fun rejectsMismatchedVersionAndInvalidSampleMapping() {
        assertThrows(IllegalArgumentException::class.java) { job().copy(version = 3).validate() }
        assertThrows(IllegalArgumentException::class.java) { job().copy(samples = listOf(a, b.copy(requestedSourceMs=5400L))).validate() }
        assertThrows(IllegalArgumentException::class.java) { job().copy(samples = listOf(a,b.copy(outputStartMs = 3000L))).validate() }
        assertThrows(IllegalArgumentException::class.java) { job().copy(samples = listOf(a,b.copy(index=0))).validate() }
    }

    @Test fun enforcesRealContactSheetBudgetAndNoDroppedSamples() {
        assertThrows(IllegalArgumentException::class.java) { job().copy(samples=listOf(a)).validate() }
        val frames = List(13) { a.copy(index=it) }
        assertThrows(IllegalArgumentException::class.java) {
            job().copy(samples=frames, frameTimesMs=frames.map { it.requestedOutputMs }).validate()
        }
        assertNotNull(job().copy(sampling = "nearest").validate())
    }
    @Test fun duplicateSourceTimesDecodeOnlyOnceInAscendingOrder() {
        assertEquals(listOf(1000L,5500L), VideoFrameReader.decodeOrder(listOf(b,a,b.copy(index=2))))
        // A duplicate decoded source frame still maps to its actual output segment/index.
        val revisit = a.copy(index=2,requestedOutputMs=4000L,outputStartMs=3000L)
        assertEquals(1000L, a.outputTime(1000L))
        assertEquals(4000L, revisit.outputTime(1000L))
    }

    @Test fun sceneModeUsesActualRangeAndLargerBoundedSampleBudget() {
        val samples = List(48) { a.copy(index=it) }
        val scene = job().copy(sampling="scene", samples=samples, frameTimesMs=samples.map { it.requestedOutputMs },
            rangeStartMs=0L, rangeEndMs=5000L)
        assertEquals(scene, scene.validate())
        assertThrows(IllegalArgumentException::class.java) { scene.copy(rangeEndMs=5001L).validate() }
        assertThrows(IllegalArgumentException::class.java) { scene.copy(rangeEndMs=null).validate() }
        val tooMany=samples+a.copy(index=48)
        assertThrows(IllegalArgumentException::class.java) {
            scene.copy(samples=tooMany,frameTimesMs=tooMany.map { it.requestedOutputMs }).validate()
        }
    }
}
