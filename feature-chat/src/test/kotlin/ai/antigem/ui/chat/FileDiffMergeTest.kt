package ai.antigem.ui.chat

import ai.antigem.domain.model.FileDiffEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FileDiffMergeTest {
    @Test fun preservesRenameAndRawCodeWithoutInventingTotalForUnknownEdit() {
        val first = FileDiffEntry("/work/to.kt","rename",diffPreview="rename from /work/from.kt\nrename to /work/to.kt",oldPath="/work/from.kt")
        val second = FileDiffEntry("/work/to.kt","modify",2,1," context\n- old\n+ new  ")
        val result=mergeGroupedFileDiffEntries(mapOf(first.path to listOf(first,second))).single()
        assertEquals("rename", result.changeType)
        assertEquals(first.oldPath,result.oldPath)
        assertEquals(first.diffPreview+"\n"+second.diffPreview,result.diffPreview)
        assertNull(result.addedLines)
        assertNull(result.removedLines)
    }
}
