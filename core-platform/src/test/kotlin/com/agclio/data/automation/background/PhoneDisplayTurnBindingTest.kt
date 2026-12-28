package com.agclio.data.automation.background
import org.junit.Assert.*
import org.junit.Test
class PhoneDisplayTurnBindingTest {
    private fun owner(turn: String, runtime: String = "r") =
        ExperimentalPhoneOwner("p", "codex", "thread", runtime, "native", turn)
    @Test fun oldTurnCannotFallThroughAfterScreenModeChanges() {
        val turns = PhoneDisplayTurnBinding()
        assertTrue(turns.bind(owner("a"), 0))
        assertTrue(turns.bind(owner("a"), 0))
        assertFalse(turns.bind(owner("a"), 1))
        assertTrue(turns.bind(owner("b"), 1))
        assertFalse(turns.bind(owner("a"), 1))
        assertFalse(turns.bind(owner("b"), 2))
        assertTrue(turns.bind(owner("c"), 2))
    }
    @Test fun identicalTurnIdsFromDifferentNativeOwnersDoNotShareTheBinding() {
        val turns = PhoneDisplayTurnBinding()
        assertTrue(turns.bind(owner("same", "one"), 1))
        assertTrue(turns.bind(owner("same", "two"), 2))
        assertFalse(turns.bind(owner("same", "one"), 2))
    }
}
