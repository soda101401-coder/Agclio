package com.agclio.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ComposerFuzzyMatcherTest {
    @Test fun rankingPrefersExactOverPrefixOverWordBoundaryOverSubsequence() {
        val exact = ComposerFuzzyMatcher.match("compact", "/compact")!!
        val prefix = ComposerFuzzyMatcher.match("comp", "/compact")!!
        val boundary = ComposerFuzzyMatcher.match("review", "/code-review")!!
        val subseq = ComposerFuzzyMatcher.match("crv", "/code-review")!!

        assertTrue(exact.score > prefix.score)
        assertTrue(prefix.score > boundary.score)
        assertTrue(boundary.score > subseq.score)
        assertEquals(listOf(1..7), exact.titleRanges)
        assertEquals(listOf(1..4), prefix.titleRanges)
        assertEquals(listOf(6..11), boundary.titleRanges)
    }

    @Test fun supportsCamelCaseAndCjkSubsequenceHighlighting() {
        val camel = ComposerFuzzyMatcher.match("WMO", "WebMcpOverlay.kt")
        assertNotNull(camel)
        assertEquals(listOf(0..0, 3..3, 6..6), camel!!.titleRanges)

        val cjk = ComposerFuzzyMatcher.match("压上", "/compact · 压缩上下文")
        assertNotNull(cjk)
        assertEquals(listOf(11..11, 13..13), cjk!!.titleRanges)
    }

    @Test fun multiTermAndAliasMatchingWorkWithoutFalsePositives() {
        val hit = ComposerFuzzyMatcher.match("git work", "/worktrees", aliases = listOf("git worktree branch"))
        assertNotNull(hit)
        assertEquals(emptyList<IntRange>(), hit!!.titleRanges)

        val miss = ComposerFuzzyMatcher.match("zzz", "/compact", aliases = listOf("压缩上下文"))
        assertNull(miss)
    }
}
