package ai.antigem.ui.ide

import ai.antigem.data.daemon.GitStatusResponse

internal enum class GitStatusDisplay {
    PENDING,
    FAILED,
    NON_REPOSITORY,
    DIRTY,
    CLEAN
}

internal fun gitStatusDisplay(status: GitStatusResponse?, readCompleted: Boolean): GitStatusDisplay = when {
    !readCompleted -> GitStatusDisplay.PENDING
    status == null || !status.error.isNullOrBlank() -> GitStatusDisplay.FAILED
    !status.isGitRepo -> GitStatusDisplay.NON_REPOSITORY
    status.hasChanges -> GitStatusDisplay.DIRTY
    else -> GitStatusDisplay.CLEAN
}
