package com.agclio.ui.team

import org.junit.Assert.*
import org.junit.Test

class DotProfileCollapseTest {
    @Test fun collapseUsesMeasuredHeroHeightAndRestoredLazyOffset() {
        assertEquals(0f, dotProfileCollapseProgress(0, 0, 180f, 148f), 0.001f)
        assertEquals(0.5f, dotProfileCollapseProgress(0, 90, 180f, 148f), 0.001f)
        assertEquals(0.5f, dotProfileCollapseProgress(0, 180, 360f, 296f), 0.001f)
        assertEquals(0.5f, dotProfileCollapseProgress(0, 74, 0f, 148f), 0.001f)
        assertEquals(1f, dotProfileCollapseProgress(0, 300, 180f, 148f), 0.001f)
        assertEquals(1f, dotProfileCollapseProgress(2, 0, 180f, 148f), 0.001f)
    }

    @Test fun filterChangeKeepsTheDockedAnchorButNotATopHeroOffset() {
        assertNull(dotProfileFilterAnchor(0))
        assertEquals(1, dotProfileFilterAnchor(1))
        assertEquals(1, dotProfileFilterAnchor(43))
    }

    @Test fun roomStateDeletionOnlyRemovesMissingVisitedRoomAndIgnoresLoading() {
        val saved = listOf("solo", "group-a")
        assertEquals(saved, dotRetainedRoomStateKeys(saved, emptySet(), ""))
        assertEquals(listOf("solo", "group-a", "group-b"),
            dotRetainedRoomStateKeys(saved, setOf("solo", "group-a", "group-b"), "group-b"))
        assertEquals(listOf("solo", "group-b"),
            dotRetainedRoomStateKeys(saved, setOf("solo", "group-b"), "group-b"))
    }

    @Test fun heroAndTitleBlendRemainContinuousAndBounded() {
        assertEquals(0f, dotProfileSmoothstep(0.42f, 0.88f, 0f), 0.001f)
        assertEquals(0.5f, dotProfileSmoothstep(0.42f, 0.88f, 0.65f), 0.001f)
        assertEquals(1f, dotProfileSmoothstep(0.42f, 0.88f, 1f), 0.001f)
        assertEquals(0f, dotProfileRubberBand(0f, 48f), 0.001f)
        val small = dotProfileRubberBand(20f, 48f)
        val large = dotProfileRubberBand(200f, 48f)
        assertTrue(small in 0f..20f && large > small && large < 48f)
    }
}
