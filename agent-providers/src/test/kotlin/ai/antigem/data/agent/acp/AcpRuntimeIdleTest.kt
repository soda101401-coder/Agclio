package ai.antigem.data.agent.acp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AcpRuntimeIdleTest {
    private val instance = Any()

    private fun candidate(
        conversation: String = "chat",
        provider: String = "provider",
        runtime: String = "linux",
        owner: Any = instance,
        revision: Long = 1,
        idle: Boolean = true,
        scope: AcpRestorableSession = AcpRestorableSession("native", "/project", "workspace", "account"),
    ) = AcpRuntimeIdleCandidate(conversation, provider, runtime, owner, revision, idle, scope)

    @Test fun reclaimsTheSameIdleOwner() {
        assertTrue(candidate().canReclaim(candidate()))
    }

    @Test fun neverReclaimsAnOwnerThatStartedWorkSinceScheduling() {
        assertFalse(candidate().canReclaim(candidate(idle = false)))
        assertFalse(candidate(idle = false).canReclaim(candidate()))
    }

    @Test fun staleTimerCannotStopAReplacementClientOrNewGeneration() {
        assertFalse(candidate().canReclaim(candidate(owner = Any())))
        assertFalse(candidate().canReclaim(candidate(revision = 2)))
    }

    @Test fun rejectsAnotherConversationProviderOrEnvironment() {
        assertFalse(candidate().canReclaim(candidate(conversation = "elsewhere")))
        assertFalse(candidate().canReclaim(candidate(provider = "elsewhere")))
        assertFalse(candidate().canReclaim(candidate(runtime = "elsewhere")))
    }

    @Test fun doesNotReclaimWhenNativeSessionWorkspaceOrAccountChanged() {
        val baseline = candidate()
        for (scope in listOf(baseline.owner.copy(nativeId = "other"), baseline.owner.copy(directory = "/other"),
            baseline.owner.copy(workspace = "other"), baseline.owner.copy(account = "other"))) {
            assertFalse(baseline.canReclaim(candidate(scope = scope)))
        }
    }

    @Test fun restoreNeverAcceptsAChangedNativeSession() {
        assertEquals("original", resolveAcpSessionIdentity(null, "original"))
        assertEquals("original", resolveAcpSessionIdentity("original", "original"))
        assertThrows(IllegalStateException::class.java) { resolveAcpSessionIdentity("replacement", "original") }
        assertThrows(IllegalArgumentException::class.java) { resolveAcpSessionIdentity(null, null) }
    }
}
