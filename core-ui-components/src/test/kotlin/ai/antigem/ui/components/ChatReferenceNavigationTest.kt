package ai.antigem.ui.components

import org.junit.Assert.*
import org.junit.Test

class ChatReferenceNavigationTest {
    @Test fun recognizesProjectDirectoriesAndExtensionlessFiles() {
        for (value in listOf("src/main/kotlin/", "/tmp/build/", "./src/", "../config/", "Dockerfile",
            ".github/workflows/", "project/.gitignore", "Makefile", ".env")) {
            assertTrue(value, PROJECT_REFERENCE.matches(value))
        }
        assertFalse(PROJECT_REFERENCE.matches("git status"))
        assertFalse(PROJECT_REFERENCE.matches("https://example.org/"))
    }

    @Test fun absoluteProjectPathsKeepTheirLeafAndDirectoryIcon() {
        val project = "/opt/agclio/projects/Agclio-latest"
        assertTrue(PROJECT_REFERENCE.matches(project))
        assertTrue(isDirectoryReference(project))
        assertEquals("…/Agclio-latest", compactFileLabel(project))
        assertEquals("…/AGENTS.md", compactFileLabel("$project/AGENTS.md"))
        assertFalse(isDirectoryReference("$project/AGENTS.md"))
        assertFalse(isDirectoryReference("$project/Makefile"))
        assertTrue(PROJECT_REFERENCE.matches(".git"))
        assertFalse(PROJECT_REFERENCE.matches("hello"))
        assertFalse(PROJECT_REFERENCE.matches("/help"))
        assertFalse(PROJECT_REFERENCE.matches("**重要**"))
    }

    @Test fun recognizesCompilerUrisAndGitHashes() {
        assertTrue(FILE_URI_REFERENCE.matches("file:///workspace/src/Main.kt:128:24"))
        assertTrue(FILE_URI_REFERENCE.matches("file:///workspace/My%20Project/build.yml"))
        assertTrue(GIT_HASH.matches("01be7eb"))
        assertTrue(GIT_HASH.matches("422819d0d653068bfab12ee1213624e3dfd28d2d"))
        assertFalse(GIT_HASH.matches("#ff00aabb"))
        assertFalse(GIT_HASH.matches("12345678"))
    }

    @Test fun mapsOnlyRealNewFileLinesInDiff() {
        val lines = listOf("--- a/Main.kt", "+++ b/Main.kt", "@@ -10,3 +10,4 @@",
            " context", "-old", "+new", "+++literal", " context2",
            "\\ No newline at end of file", "+++ b/Other.kt", "@@ -40,1 +50,0 @@", "-removed")
        assertEquals(listOf(null, null, null, 10, null, 11, 12, 13, null, null, null, null),
            diffNewLineNumbers(lines))
    }
}
