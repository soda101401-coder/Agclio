package com.agclio.data.files

import com.agclio.domain.model.ChatAttachment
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


    @Test fun nativeAudioVideoPdfReadsExactBinaryWithinTransportBudget() {
        val bytes = byteArrayOf(0, 0x7f, 0xff.toByte(), 4)
        for (mime in listOf("audio/mpeg", "audio/wav", "video/mp4", "application/pdf")) {
            assertArrayEquals(bytes, AttachedFiles.readInlineNativeMedia(ByteArrayInputStream(bytes), mime, bytes.size))
            assertNull(AttachedFiles.readInlineNativeMedia(ByteArrayInputStream(bytes), mime, bytes.size - 1))
        }
        assertNull(AttachedFiles.readInlineNativeMedia(ByteArrayInputStream(bytes), "text/plain", bytes.size))
        val media = ChatAttachment(name = "sound.wav", path = "/uploads/sound.wav", mimeType = "audio/wav", reference = true,
            base64 = Base64.getEncoder().encodeToString(bytes))
        assertNull(AttachedFiles.decodeInlineText(media))
        assertTrue(AttachedFiles.nativeMediaInlineBudget(listOf(media)) > AttachedFiles.NATIVE_MEDIA_INLINE_BYTES)
        val large = media.copy(base64 = "A".repeat(AttachedFiles.NATIVE_MEDIA_INLINE_BYTES))
        assertTrue(AttachedFiles.nativeMediaInlineBudget(listOf(large)) < AttachedFiles.NATIVE_MEDIA_INLINE_BYTES)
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
