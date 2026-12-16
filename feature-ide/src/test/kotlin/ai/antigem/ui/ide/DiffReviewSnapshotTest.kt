package ai.antigem.ui.ide

import org.junit.Assert.*
import org.junit.Test

class DiffReviewSnapshotTest {
    @Test
    fun identityAndExactContentAreDistinct() {
        assertNotEquals(diffReviewHash("ab", "c"), diffReviewHash("a", "bc"))
        assertNotEquals(diffReviewHash("+old"), diffReviewHash("+new"))
        assertEquals(diffReviewHash("+same"), diffReviewHash("+same"))
    }

    @Test
    fun rangesKeepOldAndNewCoordinatesAndNeverCrossHunks() {
        val lines = parseUnifiedDiff("--- a/file\n+++ b/file\n@@ -7,2 +14,2 @@\n---old\n+++new\n same\n@@ -30,1 +40,1 @@\n-old\n+new\n")
        assertNull(reviewCoordinates(lines, 0, 0))
        assertEquals("-7", reviewCoordinates(lines, 3, 3))
        assertEquals("+14", reviewCoordinates(lines, 4, 4))
        assertEquals("-7–8 / +14–15", reviewCoordinates(lines, 5, 3))
        assertNull(reviewCoordinates(lines, 5, 7))
    }

    @Test
    fun strippedAndPrefixedBlankContextPreserveRangeAndLaterCoordinates() {
        val patch = "@@ -7,4 +14,4 @@\n before\n\n \n-old\n+new\n"
        val lines = parseUnifiedDiff(patch)
        assertEquals(listOf("", ""), lines.subList(2, 4).map { it.text })
        assertEquals(listOf(8, 9), lines.subList(2, 4).map { it.oldLineNum })
        assertEquals(listOf(15, 16), lines.subList(2, 4).map { it.newLineNum })
        assertEquals("-7–10 / +14–17", reviewCoordinates(lines, 1, 5))
        assertEquals("-10", reviewCoordinates(lines, 4, 4))
        assertEquals("+17", reviewCoordinates(lines, 5, 5))
    }

    @Test
    fun crlfWhitespaceAndNoNewlineMarkerDoNotChangeCoordinates() {
        val lines = parseUnifiedDiff("@@ -1,3 +8,3 @@\r\n context  \r\n\r\n-old\r\n" +
            "\\ No newline at end of file\r\n+new  \r\n")
        assertEquals(listOf(" context  ".drop(1), "", "old", "new  "), lines.drop(1).map { it.text })
        assertEquals("-1–3 / +8–10", reviewCoordinates(lines, 1, 4))
    }

    @Test
    fun finalBlankContextIsNotAnEndMarkerAndSeparatorIsNotContext() {
        val lines = parseUnifiedDiff("@@ -1,2 +1,2 @@\n-old\n+new\n\n\n" +
            "@@ -20 +30 @@\n-before\n+after\n\n")
        assertEquals(7, lines.size)
        assertEquals("-2 / +2", reviewCoordinates(lines, 3, 3))
        assertNull(reviewCoordinates(lines, 3, 5))
        assertEquals("-20 / +30", reviewCoordinates(lines, 5, 6))
        assertEquals("-2 / +2", reviewCoordinates(parseUnifiedDiff("@@ -1,2 +1,2 @@\n-old\n+new\n\n"), 3, 3))
    }

    @Test
    fun zeroRangesDoNotTurnPatchSeparatorOrGhostFinalLineIntoContext() {
        val lines = parseUnifiedDiff("@@ -0,0 +1 @@\n+new\n\n" +
            "@@ -4 +4,0 @@\n-old\n")
        assertEquals(4, lines.size)
        assertEquals("+1", reviewCoordinates(lines, 1, 1))
        assertEquals("-4", reviewCoordinates(lines, 3, 3))
        assertEquals(2, parseUnifiedDiff("@@ -1,2 +1,2 @@\n line\n").size)
    }
}
