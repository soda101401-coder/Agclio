package com.agclio.ui.chat

import com.agclio.data.git.GitProjectionOwner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class WorkspaceGitPreviewKeyTest {
    @Test fun aNewExecutorOrReinstalledRootfsNeverMatchesOldPreviewForTheSameProject() {
        val old = GitProjectionOwner("connection:home1:executor1", "ubuntu", "/opt/agclio/projects/repo")
        assertFalse(mapOf(old to "stale").containsKey(old.copy(scope = "connection:home2:executor1")))
        assertFalse(mapOf(old to "stale").containsKey(old.copy(scope = "connection:home1:executor2")))
    }

    @Test fun aPreviewBelongsToExactlyOneProjectAndRuntimeOnTheSameConnection() {
        val old = GitProjectionOwner("connection:home:executor", "ubuntu", "/opt/agclio/projects/a")
        assertEquals(old, old.copy())
        assertFalse(old == old.copy(path = "/opt/agclio/projects/b"))
        assertFalse(old == old.copy(runtimeId = "debian"))
    }
}
