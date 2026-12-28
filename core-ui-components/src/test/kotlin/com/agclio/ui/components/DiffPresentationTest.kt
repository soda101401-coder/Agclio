package com.agclio.ui.components

import org.junit.Assert.assertEquals
import org.junit.Test

class DiffPresentationTest {
    @Test fun sourceMinusAndPlusAreNotMistakenForHeaders() {
        val lines = listOf("--- a/file", "+++ b/file", "@@ -1,2 +1,2 @@", "--- actual deleted code", "+++actual inserted code", " context")
        assertEquals(listOf(null,null,null,'-','+',' '), diffContentPrefixes(lines))
        assertEquals(1 to 1, unifiedDiffCounts(lines.joinToString("\n")))
    }

    @Test fun nativeSnippetsKeepDeletedLinesAndBlankDeletedLine() {
        val lines = listOf(" context", "--- actual deleted code", "++inserted", "-")
        assertEquals(listOf(null,'-','+','-'), diffContentPrefixes(lines))
        assertEquals(1 to 2, unifiedDiffCounts(lines.joinToString("\n")))
    }
}
