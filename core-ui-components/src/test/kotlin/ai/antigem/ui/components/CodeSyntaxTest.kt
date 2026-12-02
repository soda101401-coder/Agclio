package ai.antigem.ui.components

import org.junit.Assert.*
import org.junit.Test

class CodeSyntaxTest {
    @Test fun pythonTripleStringPreservesStateAndDoesNotColorInnerKeywords() {
        val first = CodeSyntax.tokenizeLine("s = '''old", 0, "python")
        assertEquals(3, first.state)
        val next = CodeSyntax.tokenizeLine("if x: # text", first.state, "python")
        assertEquals(listOf(SyntaxToken(0, SyntaxRole.STRING)), next.tokens)
        val last = CodeSyntax.tokenizeLine("''' + read_text()", next.state, "python")
        assertEquals(0, last.state)
        assertTrue(last.tokens.any { it.role == SyntaxRole.FUNCTION })
    }

    @Test fun sourceAndLogLanguageAreNotConfused() {
        assertEquals("kotlin", CodeSyntax.fileLanguage("src/Main.kt:32"))
        assertNull(CodeSyntax.fileLanguage("build.log"))
        assertEquals("python", toolCommandLanguage("python3 - <<'PY'\nprint(1)\nPY", true))
        assertEquals("bash", toolCommandLanguage("cargo test", true))
        assertEquals("text", toolCommandLanguage("ordinary tool output", false))
    }

    @Test fun jsonKeysAreDistinctFromValues() {
        val result = CodeSyntax.tokenizeLine("""{"path":"Main.kt"}""", 0, "json")
        assertTrue(result.tokens.any { it.role == SyntaxRole.ATTRIBUTE })
        assertTrue(result.tokens.any { it.role == SyntaxRole.STRING })
    }

    @Test fun emptyLineKeepsMultilineState() {
        assertEquals(1, CodeSyntax.tokenizeLine("", 1, "rust").state)
    }
}
