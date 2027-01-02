package com.agclio.data.session

import com.agclio.domain.model.StructuredBlock
import com.agclio.domain.model.ToolCall
import com.agclio.domain.model.ToolType
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NativeFileDiffPresentationTest {
    @Test fun nativeDiffRetainsRawWhitespaceAndRenameIdentity() {
        val raw = " context\n--- actual deleted code\n+  inserted  "
        val record = ToolRecord(id="step:7", kind="file_change", name="move", status="SUCCESS",
            meta=buildJsonObject {
                put("diffs", buildJsonArray {
                    add(buildJsonObject {
                        put("path", "/work/to.kt")
                        put("oldPath", "/work/from.kt")
                        put("changeType", "rename")
                        put("diffPreview", raw)
                    })
                })
            })
        val tool = ToolCall(id=record.id, name=record.name, toolType=ToolType.EDIT_FILE,
            command="/work/to.kt", status=record.status, filePaths=listOf("/work/to.kt"))
        val entry = UnifiedToolTimelineMapper.extractCompanionBlocks("m", 1, record, tool, nextSeq = { 0 })
            .filterIsInstance<StructuredBlock.FileDiff>().single().entries.single()
        assertEquals(raw, entry.diffPreview)
        assertEquals("/work/from.kt", entry.oldPath)
        assertEquals("rename", entry.changeType)
        assertNull(entry.addedLines)
        assertNull(entry.removedLines)
    }
}
