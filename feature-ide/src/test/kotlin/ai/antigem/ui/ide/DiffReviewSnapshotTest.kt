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
}
