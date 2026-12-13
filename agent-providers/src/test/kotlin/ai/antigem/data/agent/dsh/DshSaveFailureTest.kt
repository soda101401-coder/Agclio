package ai.antigem.data.agent.dsh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DshSaveFailureTest {
    private val path = "/sessions/project/session/session.v4.jsonl.zstd"
    private val raw = "EXDEV: cross-device link not permitted, link '$path.012345abcdef.tmp' -> '$path'"

    @Test fun sessionPublishErrorPreservesTheNativeDiagnostic() {
        val detail = requireNotNull(dshSaveFailure("id", raw, "UNKNOWN"))
        assertEquals("DSH 会话保存失败", detail.title)
        assertTrue(detail.userMessage.contains("可能未保存"))
        assertEquals("[UNKNOWN] $raw", detail.fullError)
        assertEquals("id", detail.id)
        assertTrue(dshDisplayError(raw).endsWith("\n$raw"))
    }

    @Test fun unrelatedFilesystemFailuresAreNotRelabeled() {
        for (message in listOf(
            raw.replace("EXDEV", "EEXIST"),
            raw.replace(", link ", ", rename "),
            raw.replace("-> '$path'", "-> '/other$path'"),
            raw.replace("012345abcdef", "other"),
            raw.replace("session.v4.jsonl.zstd", "package.json"),
            "UNKNOWN"
        )) {
            assertNull(dshSaveFailure("id", message))
            assertEquals(message, dshDisplayError(message))
        }
    }
}
