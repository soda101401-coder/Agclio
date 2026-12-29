package com.agclio.data.local

import com.agclio.domain.model.AgentKind
import org.junit.Assert.*
import org.junit.Test

class EnabledCliStartupStateTest {
    private val agents = setOf(AgentKind.CODEX)

    @Test fun oldEnvironmentFailureCannotSuppressNewSelection() {
        val state = EnabledCliStartupState()
        assertTrue(state.select(1))
        assertEquals(agents.toList(), state.pending(agents, null, 100))
        state.begin(AgentKind.CODEX, 1)
        assertTrue(state.select(2))
        assertTrue(state.pending(agents, null, 200).isEmpty())
        state.complete(EnabledCliStartCompletion(AgentKind.CODEX, 1, true, 200))
        assertEquals(agents.toList(), state.pending(agents, null, 200))
        state.begin(AgentKind.CODEX, 2)
        state.complete(EnabledCliStartCompletion(AgentKind.CODEX, 1, false, null))
        assertTrue(state.pending(agents, null, 200).isEmpty())
        state.complete(EnabledCliStartCompletion(AgentKind.CODEX, 2, false, null))
        assertTrue(state.pending(agents, null, 200).isEmpty())
    }

    @Test fun currentFailureRetainsBackoffAndEnableSelectionAllowsFreshLaunch() {
        val state = EnabledCliStartupState()
        state.select(1)
        state.begin(AgentKind.CODEX, 1)
        state.complete(EnabledCliStartCompletion(AgentKind.CODEX, 1, true, 200))
        assertTrue(state.pending(agents, null, 5199).isEmpty())
        assertEquals(agents.toList(), state.pending(agents, null, 5200))
        state.retain(emptySet())
        assertEquals(agents.toList(), state.pending(agents, null, 201))
    }
}
