package com.agclio.data.automation.background
import com.agclio.data.automation.UiSnapshot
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

    @Test fun onlyTheRequestingTurnCanFollowItsConfirmedTransitions() {
        val turns = PhoneDisplayTurnBinding()
        val caller = owner("a")
        val other = owner("b")
        assertFalse(turns.switched(caller, 0, 1))
        assertTrue(turns.bind(caller, 0))
        assertTrue(turns.bind(other, 0))
        assertFalse(turns.switched(caller, 0, 2))
        assertTrue(turns.switched(caller, 0, 1))
        assertFalse(turns.bind(other, 1))
        assertFalse(turns.switched(other, 1, 2))
        assertTrue(turns.bind(caller, 1))
        assertTrue(turns.switched(caller, 1, 2))
        assertTrue(turns.bind(caller, 2))
        assertFalse(turns.bind(caller, 3))
    }

    @Test fun agentLeaseSurvivesFollowUpsButNeverMovesToAnotherSession() {
        val socket = PhoneDisplayTurnBinding()
        val first = owner("a")
        val lease = AgentDisplayLease(socket, first)
        assertTrue(lease.belongsTo(socket, owner("next")))
        assertFalse(lease.belongsTo(PhoneDisplayTurnBinding(), first))
        for (other in listOf(first.copy(profile = "different"), first.copy(provider = "different"),
            first.copy(conversationId = "different"), first.copy(runtimeId = "different"),
            first.copy(nativeGeneration = "different"))) {
            assertFalse(lease.belongsTo(socket, other))
        }
    }

    @Test fun displayDiffUsesFreshIdsAndOnlyTheSameCompactScope() {
        val scope = ExperimentalPhoneSession.Scope(9, 3L, 480, 800, "owner", "app", true)
        val elements = ExperimentalPhoneElements(owner("a"), scope, 1L)
        val base = UiSnapshot.scope(4, "app", null, 120, false)
        val key = elements.snapshotScope(base)
        val row = "Search results for the current query ".repeat(4)
        val old = UiSnapshot.capture(key, mapOf("bg3e1" to row), false)
        val rows = mapOf("bg3e2" to row)
        val next = UiSnapshot.capture(key, rows, false)
        assertTrue(next.render(rows, old, old.token).contains("bg3e1>bg3e2"))
        val other = ExperimentalPhoneElements(owner("a"), scope.copy(generation = 4L), 1L)
        for (changed in listOf(other.snapshotScope(base), elements.snapshotScope(base, compact = false),
            elements.snapshotScope(base, allWindows = true))) {
            assertFalse(old.accepts(old.token, changed))
            assertTrue(UiSnapshot.capture(changed, rows, false).render(rows, old, old.token).contains(row))
        }
        val truncated = UiSnapshot.capture(key, rows, true)
        assertFalse(truncated.accepts(truncated.token, key))
    }
}
