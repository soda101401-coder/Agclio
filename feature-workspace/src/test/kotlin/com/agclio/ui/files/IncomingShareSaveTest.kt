package com.agclio.ui.files

import org.junit.Assert.*
import org.junit.Test

class IncomingShareSaveTest {
    @Test fun singleSaveRequiresExplicitOverwriteAndMultiSaveKeepsBoth() {
        assertEquals("overwrite", incomingShareConflict(singleTarget = true, overwrite = true))
        assertEquals("fail", incomingShareConflict(singleTarget = true, overwrite = false))
        assertEquals("rename", incomingShareConflict(singleTarget = false, overwrite = false))
        assertEquals("rename", incomingShareConflict(singleTarget = false, overwrite = true))
    }

    @Test fun actualPublishedPathIsUsedAndUnexpectedSingleSaveNameIsNotSuccess() {
        assertNull(incomingShareSavedPath("", "file.txt"))
        assertNull(incomingShareSavedPath("/folder/file (2).txt", "file.txt"))
        assertEquals("/real/folder/file.txt", incomingShareSavedPath("/real/folder/file.txt", "file.txt"))
        assertEquals("/folder/file (2).txt", incomingShareSavedPath("/folder/file (2).txt", null))
    }
}
