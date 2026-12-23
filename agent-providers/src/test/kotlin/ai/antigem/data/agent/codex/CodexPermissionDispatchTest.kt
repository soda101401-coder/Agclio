package ai.antigem.data.agent.codex

import ai.antigem.data.agent.codex.CodexSessionFacade.PermissionScope
import ai.antigem.data.agent.codex.CodexSessionFacade.ScopedNativePermission
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CodexPermissionDispatchTest {
    private val approved = PermissionScope("a", "/work/a", "runtime", 15)
    private val mode = "native:project"

    @Test fun acceptsOnlyTheNativeProfileOfThatExactThreadWorkspaceAndGeneration() {
        val accepted = ScopedNativePermission(mode, approved)
        assertTrue(approvedCodexTurnPermission(approved, approved, accepted, mode, 1, 1))
        for (foreign in listOf(
            approved.copy(conversationId = "b"),
            approved.copy(cwd = "/work/b"),
            approved.copy(host = "another-runtime"),
            approved.copy(generation = 16),
        )) {
            assertFalse(approvedCodexTurnPermission(approved, foreign, accepted, mode, 1, 1))
            assertFalse(approvedCodexTurnPermission(approved, approved, ScopedNativePermission(mode, foreign), mode, 1, 1))
        }
    }

    @Test fun cannotApplyAChangedOrRejectedChoiceAfterSuspending() {
        val accepted = ScopedNativePermission(mode, approved)
        assertFalse(approvedCodexTurnPermission(approved, approved, accepted, mode, 1, 2))
        assertFalse(approvedCodexTurnPermission(approved, approved, null, mode, 1, 1))
        assertFalse(approvedCodexTurnPermission(approved, approved, accepted, "native:different", 1, 1))
    }

    @Test fun draftPromotionTransfersOnlyTheIdenticalScope() {
        val promoted = approved.copy(conversationId = "native-thread")
        assertTrue(approvedCodexTurnPermission(promoted, promoted, ScopedNativePermission(mode, promoted), mode, 1, 1))
        assertFalse(approvedCodexTurnPermission(promoted, promoted.copy(cwd = "/work/b"),
            ScopedNativePermission(mode, promoted), mode, 1, 1))
    }
}
