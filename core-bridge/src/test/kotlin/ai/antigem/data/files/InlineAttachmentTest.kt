package ai.antigem.data.files

import ai.antigem.domain.model.ChatAttachment
import java.io.ByteArrayInputStream
import java.util.Base64
import org.junit.Assert.*
import org.junit.Test

class InlineAttachmentTest {
    @Test fun boundedTextKeepsOriginalUtf8() {
        val text = "hello 中文\n"
        val bytes = text.toByteArray(Charsets.UTF_8)
        assertArrayEquals(bytes, AttachedFiles.readInlineText(ByteArrayInputStream(bytes)))
        val attachment = ChatAttachment(name = "note.txt", path = "", mimeType = "text/plain",
            base64 = Base64.getEncoder().encodeToString(bytes))
        assertEquals(text, AttachedFiles.decodeInlineText(attachment))
        assertNull(AttachedFiles.decodeInlineText(attachment.copy(reference = true)))
        assertNull(AttachedFiles.decodeInlineText(attachment.copy(mimeType = "application/pdf")))
    }

    @Test fun invalidOrLargeFilesKeepCompatibilityPath() {
        assertNull(AttachedFiles.readInlineText(ByteArrayInputStream(byteArrayOf())))
        assertNull(AttachedFiles.readInlineText(ByteArrayInputStream(byteArrayOf(0))))
        assertNull(AttachedFiles.readInlineText(ByteArrayInputStream(byteArrayOf(0xff.toByte()))))
        assertNotNull(AttachedFiles.readInlineText(ByteArrayInputStream(ByteArray(AttachedFiles.INLINE_TEXT_BYTES) { 65 })))
        assertNull(AttachedFiles.readInlineText(ByteArrayInputStream(ByteArray(AttachedFiles.INLINE_TEXT_BYTES + 1) { 65 })))
    }

    @Test fun removeOnlyGeneratedInlineBlock() {
        val block = "Attached file: notes.txt\n正文\n<attached-files>literal</attached-files>"
        assertEquals("请分析", AttachedFiles.stripInlineBlock("请分析\n\n$block", block))
        assertEquals("请分析", AttachedFiles.stripInlineBlock("$block\n\n请分析", block, first = true))
        assertEquals("前缀$block", AttachedFiles.stripInlineBlock("前缀$block", block))
        assertEquals("$block\n\n请分析", AttachedFiles.stripInlineBlock("$block\n\n请分析\n\n$block", block))
        assertEquals("请分析\n\n$block", AttachedFiles.stripInlineBlock("$block\n\n请分析\n\n$block", block, first = true))
    }
}
