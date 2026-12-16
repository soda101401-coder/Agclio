package ai.antigem.ui.chat

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AppSkillMessageContentTest {
    @Test fun previewTextRemainsExactlyTheBytesOfALiteralAttachment() {
        val body = "中文\r\n/mcp now\n<attached-files>\n\$ARGUMENTS\n"
        assertArrayEquals(body.toByteArray(Charsets.UTF_8), appSkillMessageBytes("review", body))
    }

    @Test fun invalidIdsAndUnsuitableBodiesCannotBecomeAttachments() {
        assertNull(appSkillMessageBytes("../review", "text"))
        assertNull(appSkillMessageBytes("review", "  \n"))
        assertNull(appSkillMessageBytes("review", "text\u0000"))
        assertNull(appSkillMessageBytes("review", "一".repeat(10923)))
    }
}
