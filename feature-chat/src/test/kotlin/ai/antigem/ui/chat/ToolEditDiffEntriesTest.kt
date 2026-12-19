package ai.antigem.ui.chat

import ai.antigem.domain.model.ToolCall
import ai.antigem.domain.model.ToolType
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolEditDiffEntriesTest {
    @Test
    fun dshApplyPatchListsEveryChangedFileWithCounts() {
        val patch = """
            *** Begin Patch
            *** Add File: /repo/New.kt
            +first
            +second
            *** Update File: /repo/Main.kt
            @@
             keep
            -oldOne
            -oldTwo
            +newOne
            *** Delete File: /repo/Old.kt
            *** End Patch
        """.trimIndent()
        val args = buildJsonObject { put("input", patch) }.toString()
        val entries = editToolDiffEntries(
            ToolCall(
                id = "call",
                name = "apply_patch",
                toolType = ToolType.EDIT_FILE,
                command = args,
                status = "SUCCESS",
                inputRaw = args
            )
        )
        assertEquals(listOf("/repo/New.kt", "/repo/Main.kt", "/repo/Old.kt"), entries.map { it.path })
        assertEquals(listOf("add", "modify", "delete"), entries.map { it.changeType })
        assertEquals(2, entries[0].addedLines)
        assertEquals(0, entries[0].removedLines)
        assertEquals(1, entries[1].addedLines)
        assertEquals(2, entries[1].removedLines)
        assertNull(entries[2].addedLines)
        assertNull(entries[2].removedLines)
        assertTrue(entries[1].diffPreview.contains("-oldOne"))
        assertTrue(entries[1].diffPreview.contains("+newOne"))
    }

    @Test
    fun countsHeaderLikeChangedLinesInsideUnifiedHunk() {
        val diff = """
            --- a/Guide.md
            +++ b/Guide.md
            @@ -1,3 +1,3 @@
             keep
            --- old
            -old line
            +++ new
            +new line
        """.trimIndent()
        val entry = editToolDiffEntries(
            ToolCall(
                id = "edit",
                name = "Edit",
                toolType = ToolType.EDIT_FILE,
                command = "Guide.md",
                status = "SUCCESS",
                output = diff
            )
        ).single()
        assertEquals(2, entry.addedLines)
        assertEquals(2, entry.removedLines)
        assertEquals(diff, entry.diffPreview)
    }

    @Test
    fun writeInputSuppliesCountsWhenProviderOutputHasNoDiff() {
        val input = buildJsonObject {
            put("file_path", "/repo/App.kt")
            put("content", "one\ntwo\nthree\n")
        }.toString()
        val entries = editToolDiffEntries(
            ToolCall(
                id = "write",
                name = "Write",
                toolType = ToolType.EDIT_FILE,
                command = "",
                status = "SUCCESS",
                output = "File created successfully",
                inputRaw = input,
                filePaths = listOf("/repo/App.kt")
            )
        )
        val entry = entries.single()
        assertEquals("add", entry.changeType)
        assertEquals(3, entry.addedLines)
        assertEquals(0, entry.removedLines)
        assertTrue(entry.diffPreview.startsWith("+one"))
    }

    @Test
    fun editInputSuppliesCountsWhenProviderOutputHasNoDiff() {
        val input = buildJsonObject {
            put("file_path", "/repo/App.kt")
            put("old_string", "a\nb")
            put("new_string", "a\nc\nd")
        }.toString()
        val entry = editToolDiffEntries(
            ToolCall(
                id = "edit",
                name = "Edit",
                toolType = ToolType.EDIT_FILE,
                command = "",
                status = "SUCCESS",
                output = "Updated",
                inputRaw = input,
                filePaths = listOf("/repo/App.kt")
            )
        ).single()
        assertEquals("modify", entry.changeType)
        assertEquals(3, entry.addedLines)
        assertEquals(2, entry.removedLines)
        assertTrue(entry.diffPreview.contains("-a\n-b"))
        assertTrue(entry.diffPreview.contains("+a\n+c\n+d"))
    }

    @Test
    fun agyReplacementChunksSupplyCountsWhenOutputHasNoDiff() {
        val input = """{"TargetFile":"/repo/Hub.kt","ReplacementChunks":[{"TargetContent":"old1\nold2","ReplacementContent":"new1\nnew2\nnew3"}]}"""
        val entry = editToolDiffEntries(
            ToolCall(
                id = "multi",
                name = "multi_replace_file_content",
                toolType = ToolType.EDIT_FILE,
                command = "Hub.kt (multi-replace)",
                status = "SUCCESS",
                output = "",
                inputRaw = input,
                filePaths = listOf("/repo/Hub.kt")
            )
        ).single()
        assertEquals("modify", entry.changeType)
        assertEquals(3, entry.addedLines)
        assertEquals(2, entry.removedLines)
        assertTrue(entry.diffPreview.contains("-old1"))
        assertTrue(entry.diffPreview.contains("+new3"))
    }
}
