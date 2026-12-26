package ai.antigem.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SharedToolMenuStateTest {
    @Test fun loneGitUninstallHasNoLeadingSeparatorAndEveryRealPreviousRowDoes() {
        assertFalse(sharedToolMenuHasEarlierRows(false, false, false, false))
        for (mask in 1..15) {
            assertTrue(sharedToolMenuHasEarlierRows(mask and 1 != 0, mask and 2 != 0,
                mask and 4 != 0, mask and 8 != 0))
        }
    }

    @Test fun dangerousSelectionWaitsForActualMenuLandingAndOnlyRunsOnce() {
        val state = SharedToolMenuState<String>()
        val events = mutableListOf<String>()
        state.open("git")
        state.select("git") { events.add("open-confirmation") }
        assertFalse(state.isExpanded("git"))
        assertTrue(state.hasOwner("git"))
        assertEquals(emptyList<String>(), events)
        // Repeated lifted-finger/row clicks and another source cannot steal a chosen action.
        state.select("git") { events.add("second") }
        state.open("node")
        assertFalse(state.isExpanded("node"))
        assertNull(state.closed("node"))
        state.closed("git")?.invoke()
        assertEquals(listOf("open-confirmation"), events)
        assertFalse(state.hasOwner("git"))
        assertNull(state.closed("git"))
        state.open("node")
        assertTrue(state.isExpanded("node"))
    }

    @Test fun ordinaryDismissAndLongHoldReopenDoNotScheduleAnAction() {
        val state = SharedToolMenuState<String>()
        state.open("node")
        state.open("node") // stationary long-press then tap-release
        assertTrue(state.isExpanded("node"))
        state.dismiss("node")
        state.open("node") // interrupt the close
        assertNull(state.closed("node"))
        assertTrue(state.isExpanded("node"))
        state.dismiss("node")
        assertNull(state.closed("node"))
    }

    @Test fun rowAndRuntimeInvalidationDiscardPendingMutation() {
        val state = SharedToolMenuState<String>()
        val events = mutableListOf<String>()
        state.open("git")
        state.select("git") { events.add("remove") }
        state.invalidate("git")
        assertNull(state.closed("git"))
        state.open("node")
        state.select("node") { events.add("install") }
        state.abandon("node")
        assertFalse(state.hasOwner("node"))
        assertNull(state.closed("node"))
        assertTrue(events.isEmpty())
    }
}
