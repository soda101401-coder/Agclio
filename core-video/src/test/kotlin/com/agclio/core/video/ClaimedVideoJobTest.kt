package com.agclio.core.video

import org.junit.Assert.*
import org.junit.Test

class ClaimedVideoJobTest {
    private val plan = EditPlan(
        planId = "video-a", version = 2, style = EditStyle.NATURAL,
        aspectRatio = AspectRatio.PORTRAIT_9X16, captionPreset = CaptionPreset.CLEAN,
        safeZone = SafeZone(0f, 0f, 0f, 0f),
        probe = MediaProbe(5000L, 480, 800, contentUri = "content://fixture/video"),
        captions = listOf(CaptionEvent(0, 0L, 1000L, "hello")),
    )

    @Test fun claimUsesImmutableVersionAndSubtitle() {
        val job = ClaimedVideoJob("job-a", "video-a", 2, "720p", true, plan, "subtitle")
        val raw = VideoBridgeClient.json.encodeToString(ClaimedVideoJob.serializer(), job)
        val decoded = VideoBridgeClient.json.decodeFromString(ClaimedVideoJob.serializer(), raw).validate()
        assertEquals(job, decoded)
        assertEquals(Media3VideoEngine.ExportResolution.P720, decoded.resolutionValue())
        assertEquals("content://fixture/video", decoded.plan.probe.contentUri)
    }

    @Test fun rejectsMismatchedVersionOrOwner() {
        val job = ClaimedVideoJob("job-a", "video-a", 2, "1080p", true, plan, "subtitle")
        assertThrows(IllegalArgumentException::class.java) { job.copy(version=3).validate() }
        assertThrows(IllegalArgumentException::class.java) { job.copy(planId="video-b").validate() }
    }

    @Test fun requiresOnlyActuallyRequestedSubtitles() {
        val job = ClaimedVideoJob("job-a", "video-a", 2, "source", true, plan)
        assertThrows(IllegalArgumentException::class.java) { job.validate() }
        assertEquals(Media3VideoEngine.ExportResolution.SOURCE, job.copy(includeSrt=false).validate().resolutionValue())
        assertNotNull(job.copy(plan=plan.copy(captions=emptyList())).validate())
    }
}
