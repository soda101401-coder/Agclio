package ai.antigem.ui.components

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationExpansionStateTest {
    @Test
    fun sameConversationRetainsExpansionAndSwitchClearsIt() {
        val state = ConversationExpansionState()
        state.setChat("first")
        assertTrue(state.toggle("item"))
        state.setChat("first")
        assertTrue(state.isExpanded("item"))
        state.setChat("second")
        assertFalse(state.isExpanded("item"))
        assertTrue(state.isExpanded("item", default = true))
    }

    @Test
    fun trajectoryChangesOnlyResetBoundStore() {
        val state = ConversationExpansionState()
        state.setExpanded("item", true)
        state.checkTrajectory("first")
        assertTrue(state.isExpanded("item"))
        state.setChat("first")
        assertFalse(state.isExpanded("item"))
        state.setExpanded("item", true)
        state.checkTrajectory("")
        state.checkTrajectory(null)
        state.checkTrajectory("first")
        assertTrue(state.isExpanded("item"))
        state.checkTrajectory("second")
        assertFalse(state.isExpanded("item"))
    }

    @Test
    fun storesRemainIndependentAndClearResetsUnboundValues() {
        val tools = ConversationExpansionState()
        val code = ConversationExpansionState()
        tools.setExpanded("item", true)
        assertFalse(code.isExpanded("item"))
        tools.clear()
        assertFalse(tools.isExpanded("item"))
    }
}
