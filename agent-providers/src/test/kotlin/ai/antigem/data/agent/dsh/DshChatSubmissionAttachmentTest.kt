package ai.antigem.data.agent.dsh

import ai.antigem.data.files.AttachedFiles
import ai.antigem.domain.model.ChatAttachment
import java.io.ByteArrayInputStream
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test

class DshChatSubmissionAttachmentTest {
    @Test
    fun readsLocalUriWhenPathIsBlank() {
        val payload = "hello dsh attachment".toByteArray()
        val att = ChatAttachment(
            id = "att_1",
            name = "spec.pdf",
            path = "",
            localUri = "content://ai.antigem.fileprovider/chat_attachments/blobs/abc.pdf",
            mimeType = "application/pdf",
        )
        val bytes = resolveDshAttachmentBytes(
            att = att,
            openLocalUri = { uri ->
                assertEquals(att.localUri, uri)
                ByteArrayInputStream(payload)
            },
            resolveHostFile = { fail("Should not resolve blank host path"); null },
        )
        assertArrayEquals(payload, bytes)
    }

    @Test
    fun fallsBackToHostPathWhenLocalUriUnavailable() {
        val tmp = File.createTempFile("dsh-att-", ".bin")
        try {
            val payload = byteArrayOf(1, 2, 3, 4)
            tmp.writeBytes(payload)
            val att = ChatAttachment(
                id = "att_2",
                name = "data.bin",
                path = tmp.absolutePath,
                localUri = null,
            )
            val bytes = resolveDshAttachmentBytes(
                att = att,
                openLocalUri = { null },
                resolveHostFile = { File(it) },
            )
            assertArrayEquals(payload, bytes)
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun returnsNullWhenNeitherLocalUriNorHostFileExists() {
        val att = ChatAttachment(id = "att_3", name = "missing.zip", path = "", localUri = null)
        val bytes = resolveDshAttachmentBytes(
            att = att,
            openLocalUri = { null },
            resolveHostFile = { File("/nonexistent/path/missing.zip") },
        )
        assertNull(bytes)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsAttachmentExceedingMaxBytes() {
        val att = ChatAttachment(id = "att_4", name = "big.bin", path = "", localUri = "content://test/big")
        resolveDshAttachmentBytes(
            att = att,
            openLocalUri = { ByteArrayInputStream(ByteArray(32)) },
            resolveHostFile = { null },
            maxBytes = 16L,
        )
    }

    @Test
    fun doesNotDuplicateAttachedFilesBlockAlreadyAddedUpstream() {
        val att = ChatAttachment(
            id = "att_ref",
            name = "README.md",
            path = "/workspace/README.md",
            size = 120L,
            mimeType = "text/markdown",
            reference = true,
        )
        val upstream = "请看文件\n\n" + AttachedFiles.block(AttachedFiles.refsOf(listOf(att)))
        assertEquals(upstream, buildDshWireText(upstream, listOf(att)))
        val direct = buildDshWireText("请看文件", listOf(att))
        assertEquals(1, AttachedFiles.parse(direct).size)
    }
}
