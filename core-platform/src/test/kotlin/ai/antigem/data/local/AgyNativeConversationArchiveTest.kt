package ai.antigem.data.local

import org.junit.Assert.*
import org.junit.Test

class AgyNativeConversationArchiveTest {
    @Test fun sameConversationEntries() {
        assertEquals("abc-123", AgyNativeConversationArchive.entryOwner("conversations/abc-123.db-wal"))
        assertEquals("abc-123", AgyNativeConversationArchive.entryOwner("brain/abc-123/.system_generated/logs/transcript.jsonl"))
        assertEquals("abc-123", AgyNativeConversationArchive.entryOwner("annotations/abc-123.pbtxt"))
        assertNull(AgyNativeConversationArchive.entryOwner("brain/"))
    }

    @Test fun rejectsEscapesAndUnrelatedStorage() {
        for (name in listOf("../brain/a", "brain/a/../../token", "/brain/a", "brain/a\\secret",
            "conversations/a.db/extra", "annotations/a.json", ".gemini/token", "brain//a")) {
            assertTrue(name, runCatching { AgyNativeConversationArchive.entryOwner(name) }.isFailure)
        }
    }

    @Test fun recognizesZipNotJsonl() {
        assertTrue(AgyNativeConversationArchive.isZip(byteArrayOf(80, 75, 3, 4)))
        assertFalse(AgyNativeConversationArchive.isZip("{}".toByteArray()))
    }
}
