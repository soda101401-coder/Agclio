package com.agclio.ui.chat

import com.agclio.data.remote.services.AgyTrajectoryReview
import com.agclio.domain.model.FileDiffEntry
import org.junit.Assert.assertEquals
import org.junit.Test

class AgyDiffReviewGroupingTest {
    @Test fun cumulativeDiffIsNeverDuplicatedOrFuzzyMatchedToATurn() {
        val common = FileDiffEntry("/work/A.kt")
        val only = FileDiffEntry("/work/B.kt")
        val other = FileDiffEntry("/else/a.kt")
        fun turn(prompt: String) = AgyTrajectoryReview.ReviewStep(true, prompt, emptyList())
        fun touched(vararg paths: String) = AgyTrajectoryReview.ReviewStep(false,null,paths.toList())
        val groups=buildAgyDiffTurnGroups(listOf(common,only,other), listOf(
            turn("first"), touched("file:///work/A.kt","/work/B.kt"),
            turn("next"), touched("/work/A.kt","a.kt")
        ))
        assertEquals(listOf(only), groups.single { it.turnNumber == 1 }.entries)
        assertEquals(listOf(common,other), groups.single { it.turnNumber == null }.entries)
        assertEquals(3, groups.sumOf { it.entries.size })
    }
}
