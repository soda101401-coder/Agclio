package ai.antigem.ui.run

import ai.antigem.data.session.ProviderId
import ai.antigem.data.session.SessionKey
import ai.antigem.data.webpreview.DesignTarget
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebPreviewHandoffPolicyTest {
    private val current = DesignTarget(SessionKey("default", ProviderId.CODEX, "t1"), "runtime", "/work/a", 3)
    private val other = current.copy(cwd = "/work/b")

    @Test fun manualPageMayBeSharedOnRequestWithoutClaimingRunOwnership() {
        assertTrue(canHandoffRenderedWebPreview(current, { it == current }, true, null, false, false))
        assertFalse(canHandoffRenderedWebPreview(current, { it == current }, true, null, false, true))
    }

    @Test fun explicitHandoffRequiresCurrentDocumentAndSelectedConversation() {
        assertFalse(canHandoffRenderedWebPreview(null, { true }, true, null, false, false))
        assertFalse(canHandoffRenderedWebPreview(current, { false }, true, null, false, false))
        assertFalse(canHandoffRenderedWebPreview(current, { true }, false, null, false, false))
    }

    @Test fun knownRunNeverFallsBackToManualWhenItsOwnerChangesOrRunIsStale() {
        assertTrue(canHandoffRenderedWebPreview(current, { true }, true, current, true, true))
        assertFalse(canHandoffRenderedWebPreview(current, { true }, true, other, true, false))
        assertFalse(canHandoffRenderedWebPreview(current, { true }, true, current, false, false))
    }
}
