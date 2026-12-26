package ai.antigem.ui.agents

import ai.antigem.data.agent.claude.ClaudeStatus
import ai.antigem.data.agent.codex.CodexState
import ai.antigem.data.session.AuthPhase
import ai.antigem.data.session.ProviderAuthStatus
import ai.antigem.data.session.ProviderId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentStatusMappingTest {

    @Test
    fun authPhaseSignedOutOrExpiredCoversBothPhases() {
        assertTrue(AuthPhase.SIGNED_OUT.isSignedOutOrExpired())
        assertTrue(AuthPhase.EXPIRED.isSignedOutOrExpired())
        assertFalse(AuthPhase.SIGNED_IN.isSignedOutOrExpired())
        assertFalse(AuthPhase.SIGNING_IN.isSignedOutOrExpired())
        assertFalse((null as AuthPhase?).isSignedOutOrExpired())
    }

    @Test
    fun reconcileClaudeStateAppliesRustSigningInAndExpiredWithoutOverridingHardStops() {
        val signingIn = ProviderAuthStatus(ProviderId.CLAUDE, "default", phase = AuthPhase.SIGNING_IN)
        val expired = ProviderAuthStatus(ProviderId.CLAUDE, "default", phase = AuthPhase.EXPIRED)

        assertEquals(ClaudeStatus.SIGNING_IN, reconcileClaudeState(ClaudeStatus.SIGNED_OUT, signingIn))
        assertEquals(ClaudeStatus.SIGNING_IN, reconcileClaudeState(ClaudeStatus.READY, signingIn))
        assertEquals(ClaudeStatus.SIGNED_OUT, reconcileClaudeState(ClaudeStatus.READY, expired))
        assertEquals(ClaudeStatus.NOT_INSTALLED, reconcileClaudeState(ClaudeStatus.NOT_INSTALLED, signingIn))
        assertEquals(ClaudeStatus.BRIDGE_OFFLINE, reconcileClaudeState(ClaudeStatus.BRIDGE_OFFLINE, expired))
    }

    @Test
    fun reconcileCodexStateDemotesStaleReadyAndInactiveOnExpiredAuth() {
        val expired = ProviderAuthStatus(ProviderId.CODEX, "default", phase = AuthPhase.EXPIRED)

        assertEquals(CodexState.SIGNED_OUT, reconcileCodexState(CodexState.READY, expired))
        assertEquals(CodexState.SIGNED_OUT, reconcileCodexState(CodexState.INACTIVE, expired))
        assertEquals(CodexState.NOT_INSTALLED, reconcileCodexState(CodexState.NOT_INSTALLED, expired))
        assertEquals(CodexState.OFFLINE, reconcileCodexState(CodexState.OFFLINE, expired))
    }

    @Test
    fun formatReadyDetailTrimsFiltersAndJoins() {
        assertEquals("user@example.com · Pro", formatReadyDetail(" user@example.com ", "", null, "Pro"))
        assertNull(formatReadyDetail(null, "   ", ""))
    }

    @Test
    fun classifyAuthErrorDiagnosticDetectsExpiredPhaseAndTimeoutMessages() {
        val expired = ProviderAuthStatus(ProviderId.DSH, "default", phase = AuthPhase.EXPIRED)
        assertEquals(AuthErrorDiagnostic.REVOKED_OR_EXPIRED, classifyAuthErrorDiagnostic(authStatus = expired))
        assertEquals(
            AuthErrorDiagnostic.SIGN_IN_TIMED_OUT,
            classifyAuthErrorDiagnostic(rawError = "Browser login timed out after 120s"),
        )
        assertNull(classifyAuthErrorDiagnostic(rawError = "Connection refused"))
    }
}
