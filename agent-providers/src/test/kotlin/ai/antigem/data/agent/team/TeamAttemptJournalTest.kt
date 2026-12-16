package ai.antigem.data.agent.team

import ai.antigem.domain.model.AgentKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TeamAttemptJournalTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun recoveredAttemptsAreScopedAndNeverTurnPendingIntoCompleted() {
        val dir = temp.newFolder()
        val scope = teamReceiptScope("profile", "linux", "/project", "root")
        val other = teamReceiptScope("profile", "linux", "/other", "root")
        val intent = TeamAttemptReceipt.begin(AgentKind.AGY, 10)
        val journal = TeamAttemptJournal(dir)
        assertTrue(journal.save(scope, intent))

        val reopened = TeamAttemptJournal(dir)
        assertEquals(listOf(intent), reopened.read(scope))
        assertTrue(reopened.read(other).isEmpty())
        assertFalse(reopened.read(scope).single().status.isTerminal)

        val end = intent.copy(sessionId = "child", status = TeamSessionStatus.COMPLETED,
            observedAtMs = 20, delivery = TeamResultDelivery.QUEUED)
        assertTrue(reopened.save(scope, end))
        assertEquals(listOf(end), TeamAttemptJournal(dir).read(scope))
        assertEquals(intent.taskId, end.taskId)
        assertEquals(intent.attemptId, end.attemptId)
    }

    @Test fun unresolvedKeyAfterRestartRefusesNewKeyUntilOriginalIsSettled() {
        val dir = temp.newFolder()
        val scope = teamReceiptScope("profile", "linux", "/project", "root")
        val first = TeamAttemptReceipt.begin(AgentKind.AGY, 10)
        val next = TeamAttemptReceipt.begin(AgentKind.OPENCODE, 30)
        assertEquals(first, TeamAttemptJournal(dir).claim(scope, "original", first).getOrThrow())

        val reopened = TeamAttemptJournal(dir)
        assertEquals(first, reopened.claim(scope, "original", next).getOrThrow())
        assertTrue(reopened.claim(scope, "new-key", next).exceptionOrNull() is TeamDispatchClaimUnsettled)
        assertTrue(reopened.save(scope, first.copy(status = TeamSessionStatus.COMPLETED, observedAtMs = 20)))
        assertEquals(next, reopened.claim(scope, "new-key", next).getOrThrow())
        assertEquals(first.attemptId, reopened.replay(scope, "original").getOrThrow()?.attemptId)
    }

    @Test fun corruptJournalIsNotTreatedAsANewEmptyLedger() {
        val dir = temp.newFolder()
        val scope = teamReceiptScope("profile", "linux", "/project", "root")
        dir.resolve("team-attempts.json").writeText("{")
        assertFalse(TeamAttemptJournal(dir).save(scope, TeamAttemptReceipt.begin(AgentKind.AGY, 10)))
        assertEquals("{", dir.resolve("team-attempts.json").readText())
    }
}
