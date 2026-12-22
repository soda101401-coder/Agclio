package ai.antigem.data.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimeModuleTest {
    @Test
    fun launchPlan_preservesExecPathAndEnvironmentValues() {
        val launch = LocalPtyLaunch("/bin/bash", "/tmp", arrayOf("-bash", "-c", "echo ok"),
            arrayOf("EMPTY=", "TOKEN=a=b", "PATH=/bin", "PATH=/usr/bin"))
        assertEquals(listOf("/bin/bash", "-c", "echo ok"), launch.execArgv)
        assertEquals(mapOf("EMPTY" to "", "TOKEN" to "a=b", "PATH" to "/usr/bin"), launch.envMap)
        assertEquals("-bash", launch.args.first())
    }

    @Test
    fun tmuxControlParser_encodesControlBytesAndSubranges() {
        val bytes = byteArrayOf(0x01, 0x00, 0x1b, 0x5b, 0x41, 0x80.toByte(), 0xff.toByte(), 0x0a)
        assertEquals("01 00 1b 5b 41 80 ff 0a", TmuxControlParser.encodeToHex(bytes))
        assertEquals("1b 5b 41 80 ff", TmuxControlParser.encodeToHex(bytes, offset = 2, count = 5))
        assertEquals("", TmuxControlParser.encodeToHex(bytes, offset = bytes.size, count = 0))
    }

    @Test
    fun tmuxControlParser_decodesPaneOutput() {
        var capturedPane: String? = null
        var capturedText = ""
        val parser = TmuxControlParser(
            onPaneOutput = { paneId, bytes ->
                capturedPane = paneId
                capturedText += String(bytes, Charsets.UTF_8)
            }
        )
        parser.feedData("%output %1 hello\\012\n".toByteArray(Charsets.UTF_8))
        assertTrue(parser.isControlModeActive)
        assertEquals("%1", capturedPane)
        assertEquals("hello\n", capturedText)
    }
}
