package com.agclio.data.daemon

import org.junit.Assert.*
import org.junit.Test

class IdeSaveAsReceiptTest {
    private val target = OpenTab("B", "B", "old B", "old B", originalHash = "b0", editorScope = "owner")

    @Test fun cleanTargetReplacesBufferAndBaseline() {
        val updated = target.projectSaveAsReceipt(target, "A", "a1", "owner")
        assertEquals("A", updated.content)
        assertEquals("A", updated.originalContent)
        assertEquals("a1", updated.originalHash)
        assertFalse(updated.isModified)
        assertFalse(updated.diskConflict)
    }

    @Test fun newTargetEditDuringIoIsPreservedAsConflict() {
        val edited = target.copy(content = "mine", isModified = true)
        val updated = edited.projectSaveAsReceipt(target, "A", "a1", "owner")
        assertEquals("mine", updated.content)
        assertEquals("b0", updated.originalHash)
        assertTrue(updated.diskConflict)
        assertEquals("A", updated.diskContentOnConflict)
    }

    @Test fun foreignOwnerAndNewlyOpenedTabAreNotOverwritten() {
        val foreign = target.copy(editorScope = "other")
        assertEquals(foreign, foreign.projectSaveAsReceipt(target, "A", "a1", "owner"))
        val openedDuringIo = target.projectSaveAsReceipt(null, "A", "a1", "owner")
        assertEquals("old B", openedDuringIo.content)
        assertTrue(openedDuringIo.diskConflict)
    }

    @Test fun alreadyMatchingDiskReceiptIsIdempotent() {
        val matching = target.copy(content = "A", originalContent = "A", originalHash = "a1")
        assertEquals(matching, matching.projectSaveAsReceipt(target, "A", "a1", "owner"))
    }
}
