package ai.antigem.ui.ide

import ai.antigem.data.daemon.GitBranchInfo
import ai.antigem.data.daemon.GitCommitLog
import ai.antigem.data.daemon.GitStatusResponse
import ai.antigem.data.git.GitProjectionOwner
import ai.antigem.data.git.GitReadProjection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class IdeGitProjectionTest {
    private val owner = GitProjectionOwner("connection", "linux", "/project")
    private val original = GitStatusResponse(branch = "main", hasCommits = true)
    private val branch = GitBranchInfo("main", true, false)
    private val commit = GitCommitLog("hash", "short", "name", "date", "message")
    private suspend fun read(
        current: () -> Boolean = { true },
        status: suspend () -> GitStatusResponse? = { original },
        branches: suspend () -> List<GitBranchInfo> = { listOf(branch) },
        logs: suspend () -> List<GitCommitLog> = { listOf(commit) },
    ) = readIdeGitSnapshot(current, status, branches, logs)

    @Test fun refreshFailureDoesNotClearConfirmedBranchesOrHistory() = runBlocking {
        val cache = GitReadProjection<GitProjectionOwner, IdeGitSnapshot>()
        val first = cache.refresh(owner) { read() }.getOrThrow()
        val error = cache.refresh(owner, force = true) {
            read(logs = { error("HTTP 503") })
        }
        assertTrue(error.isFailure)
        assertEquals(first, cache.states.value[owner]?.snapshot)
        assertNotNull(cache.states.value[owner]?.error)
        val other = owner.copy(scope = "other account")
        cache.refresh(other) { read(status = { null }) }
        assertNull(cache.states.value[other]?.snapshot)
        assertEquals(first, cache.states.value[owner]?.snapshot)
    }

    @Test fun unbornAndNonRepositoryAreRealEmptyWithoutHistoryReads() = runBlocking {
        val unborn = read(status = { original.copy(hasCommits = false) },
            branches = { emptyList() }, logs = { error("must not query unborn history") }).getOrThrow()
        assertEquals(emptyList<GitCommitLog>(), unborn.logs)
        val noRepo = read(status = { original.copy(isGitRepo = false) },
            branches = { error("no repository") }, logs = { error("no repository") }).getOrThrow()
        assertFalse(noRepo.status.isGitRepo)
        assertTrue(noRepo.branches.isEmpty())
        val unknown = read(status = { original.copy(hasCommits = null) }).getOrThrow()
        assertEquals(listOf(commit), unknown.logs)
    }

    @Test fun changedConnectionCannotPublishAndSameOwnerReadsCoalesce() = runBlocking {
        val cache = GitReadProjection<GitProjectionOwner, IdeGitSnapshot>()
        val started = CompletableDeferred<Unit>()
        val complete = CompletableDeferred<Unit>()
        val first = async { cache.refresh(owner) {
            read(status = { started.complete(Unit); complete.await(); original })
        } }
        started.await()
        val second = async { cache.refresh(owner) { error("duplicate request") } }
        yield()
        complete.complete(Unit)
        assertEquals(first.await().getOrThrow(), second.await().getOrThrow())
        var current = true
        val changed = read(current = { current }, status = { current = false; original },
            branches = { error("must not cross connection") })
        assertTrue(changed.isFailure)
    }
}
