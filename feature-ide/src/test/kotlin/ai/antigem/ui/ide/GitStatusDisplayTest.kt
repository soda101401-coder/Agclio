package ai.antigem.ui.ide

import ai.antigem.data.daemon.GitFileStatus
import ai.antigem.data.daemon.GitStatusResponse
import org.junit.Assert.assertEquals
import org.junit.Test

class GitStatusDisplayTest {
    @Test
    fun initialStateCannotBeClean() {
        assertEquals(GitStatusDisplay.PENDING, gitStatusDisplay(null, readCompleted = false))
    }

    @Test
    fun apiErrorWithEmptyFileListsCannotBeClean() {
        val failure = GitStatusResponse(isGitRepo = true, error = "Git status read failed")
        assertEquals(GitStatusDisplay.FAILED, gitStatusDisplay(failure, readCompleted = true))
    }

    @Test
    fun missingResponseAfterSuccessDoesNotLeaveAStaleCleanState() {
        assertEquals(GitStatusDisplay.CLEAN, gitStatusDisplay(GitStatusResponse(), readCompleted = true))
        assertEquals(GitStatusDisplay.FAILED, gitStatusDisplay(null, readCompleted = true))
        assertEquals(GitStatusDisplay.CLEAN, gitStatusDisplay(GitStatusResponse(), readCompleted = true))
    }

    @Test
    fun successfulDirtyAndNonRepositoryStatesRemainDistinct() {
        val dirty = GitStatusResponse(unstagedFiles = listOf(GitFileStatus(path = "README.md", status = "M", staged = false)))
        assertEquals(GitStatusDisplay.DIRTY, gitStatusDisplay(dirty, readCompleted = true))
        val outsideRepo = GitStatusResponse(isGitRepo = false)
        assertEquals(GitStatusDisplay.NON_REPOSITORY, gitStatusDisplay(outsideRepo, readCompleted = true))
    }
}
