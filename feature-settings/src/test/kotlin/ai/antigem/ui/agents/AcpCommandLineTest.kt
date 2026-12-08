package ai.antigem.ui.agents

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AcpCommandLineTest {
    @Test
    fun editingWithoutChangingCommandPreservesAllArguments() {
        val cases = listOf(
            listOf("gemini", "--acp"),
            listOf("agent", "--flag", "with spaces"),
            listOf("/tmp/test path/agent", "single'quote", "two" + Char(34) + "quotes"),
            listOf("agent", "--label", ""),
            listOf("agent", "folder" + Char(92) + "name"),
            listOf("agent", "folder " + Char(92) + "name"),
        )
        cases.forEach { argv -> assertEquals(argv, parseAcpCommandLine(formatAcpCommandLine(argv))) }
    }

    @Test
    fun refusesToSaveIncompleteInputAndPreservesAnExplicitEmptyArgument() {
        assertNull(parseAcpCommandLine("agent " + Char(34) + "unterminated"))
        assertNull(parseAcpCommandLine("agent dangling" + Char(92)))
        assertEquals(listOf("agent", "", "--acp"), parseAcpCommandLine("agent " + Char(34) + Char(34) + " --acp"))
    }
}
