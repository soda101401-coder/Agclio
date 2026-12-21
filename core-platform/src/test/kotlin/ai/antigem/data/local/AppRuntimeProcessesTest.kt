package ai.antigem.data.local

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AppRuntimeProcessesTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun entry(vararg fields: String, trailingNul: Boolean = false): AppRuntimeProcesses.Entry {
        val dir = temporary.newFolder()
        File(dir, "environ").writeText(fields.joinToString("\u0000", postfix = if (trailingNul) "\u0000" else ""))
        return AppRuntimeProcesses.Entry(123, dir)
    }

    @Test fun ignoresSimilarNamesAndMatchesOnlyAtFieldBoundary() {
        val entry = entry("OTHER=PASEO_HOME=/not-mine", "PASEO_HOME_EXTRA=/also-not-mine", "PASEO_HOME=/用户/🧰=x")
        assertEquals("/用户/🧰=x", entry.environment("PASEO_HOME"))
    }

    @Test fun preservesFirstMatchEvenIfItIsBlank() {
        assertNull(entry("PASEO_HOME= \t", "PASEO_HOME=/later", trailingNul = true).environment("PASEO_HOME"))
        assertEquals("/first", entry("PASEO_HOME=/first", "PASEO_HOME=/later").environment("PASEO_HOME"))
    }

    @Test fun absentAndUnreadableEnvironmentStayAbsent() {
        assertNull(entry("OTHER=PASEO_HOME=/not-mine", trailingNul = true).environment("PASEO_HOME"))
        assertNull(AppRuntimeProcesses.Entry(123, temporary.newFolder()).environment("PASEO_HOME"))
    }

    @Test fun malformedUtf8StillUsesTheSameReplacementDecoding() {
        val dir = temporary.newFolder()
        File(dir, "environ").writeBytes("PASEO_HOME=/".toByteArray() + byteArrayOf(0xFF.toByte(), 0))
        assertEquals("/\uFFFD", AppRuntimeProcesses.Entry(123, dir).environment("PASEO_HOME"))
    }
}
