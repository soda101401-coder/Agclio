package ai.antigem.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceGitPreviewKeyTest {
    private data class RuntimeBinding(val id: String)

    @Test
    fun aNewExecutorOrReinstalledRootfsNeverMatchesOldPreviewForTheSameProject() {
        val first = RuntimeBinding("ubuntu")
        val second = RuntimeBinding("ubuntu")
        assertEquals(first, second)

        val old = WorkspaceGitPreviewKey(first, "/opt/agclio/projects/repo")
        val current = WorkspaceGitPreviewKey(second, old.path)
        assertFalse(old == current)
        assertFalse(mapOf(old to "stale").containsKey(current))
    }

    @Test
    fun aPreviewBelongsToExactlyOneProjectOnTheSameBinding() {
        val binding = RuntimeBinding("ubuntu")
        val old = WorkspaceGitPreviewKey(binding, "/opt/agclio/projects/a")
        assertTrue(old == WorkspaceGitPreviewKey(binding, old.path))
        assertFalse(old == WorkspaceGitPreviewKey(binding, "/opt/agclio/projects/b"))
    }
}
