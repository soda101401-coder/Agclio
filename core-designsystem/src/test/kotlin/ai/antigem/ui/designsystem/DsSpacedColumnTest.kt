package ai.antigem.ui.designsystem

import org.junit.Assert.assertArrayEquals
import org.junit.Test

class DsSpacedColumnTest {
    @Test
    fun regularChildrenPreserveFullSpacingIncludingThinDividers() {
        val gaps = computeCollapsibleSpacedGaps(
            heights = intArrayOf(120, 2, 120),
            collapsibleFlags = booleanArrayOf(false, false, false),
            spacingPx = 24
        )
        assertArrayEquals(intArrayOf(0, 24, 24), gaps)
    }

    @Test
    fun leadingCollapsibleTapersTrailingGapToZeroBeforeUnmount() {
        val expanded = computeCollapsibleSpacedGaps(
            heights = intArrayOf(200, 120),
            collapsibleFlags = booleanArrayOf(true, false),
            spacingPx = 24
        )
        val tapering = computeCollapsibleSpacedGaps(
            heights = intArrayOf(10, 120),
            collapsibleFlags = booleanArrayOf(true, false),
            spacingPx = 24
        )
        val collapsed = computeCollapsibleSpacedGaps(
            heights = intArrayOf(0, 120),
            collapsibleFlags = booleanArrayOf(true, false),
            spacingPx = 24
        )
        assertArrayEquals(intArrayOf(0, 24), expanded)
        assertArrayEquals(intArrayOf(0, 10), tapering)
        assertArrayEquals(intArrayOf(0, 0), collapsed)
    }

    @Test
    fun middleCollapsibleCollapsesOnlyItsExtraGapAndPreservesSiblingGap() {
        val expanded = computeCollapsibleSpacedGaps(
            heights = intArrayOf(100, 180, 100),
            collapsibleFlags = booleanArrayOf(false, true, false),
            spacingPx = 24
        )
        val tapering = computeCollapsibleSpacedGaps(
            heights = intArrayOf(100, 8, 100),
            collapsibleFlags = booleanArrayOf(false, true, false),
            spacingPx = 24
        )
        val collapsed = computeCollapsibleSpacedGaps(
            heights = intArrayOf(100, 0, 100),
            collapsibleFlags = booleanArrayOf(false, true, false),
            spacingPx = 24
        )
        assertArrayEquals(intArrayOf(0, 24, 24), expanded)
        assertArrayEquals(intArrayOf(0, 8, 24), tapering)
        assertArrayEquals(intArrayOf(0, 0, 24), collapsed)
    }

    @Test
    fun trailingCollapsibleTapersLeadingGapToZeroBeforeUnmount() {
        val expanded = computeCollapsibleSpacedGaps(
            heights = intArrayOf(100, 180),
            collapsibleFlags = booleanArrayOf(false, true),
            spacingPx = 24
        )
        val collapsed = computeCollapsibleSpacedGaps(
            heights = intArrayOf(100, 0),
            collapsibleFlags = booleanArrayOf(false, true),
            spacingPx = 24
        )
        assertArrayEquals(intArrayOf(0, 24), expanded)
        assertArrayEquals(intArrayOf(0, 0), collapsed)
    }

    @Test
    fun consecutiveLeadingCollapsiblesRemainContinuousAsEitherOrBothCollapse() {
        val firstCollapsed = computeCollapsibleSpacedGaps(
            heights = intArrayOf(0, 140, 100),
            collapsibleFlags = booleanArrayOf(true, true, false),
            spacingPx = 24
        )
        val bothCollapsed = computeCollapsibleSpacedGaps(
            heights = intArrayOf(0, 0, 100),
            collapsibleFlags = booleanArrayOf(true, true, false),
            spacingPx = 24
        )
        assertArrayEquals(intArrayOf(0, 0, 24), firstCollapsed)
        assertArrayEquals(intArrayOf(0, 0, 0), bothCollapsed)
    }
}
