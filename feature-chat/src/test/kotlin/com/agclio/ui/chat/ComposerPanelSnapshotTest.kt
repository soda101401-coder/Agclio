package com.agclio.ui.chat

import com.agclio.data.agent.AgentControlCategory
import com.agclio.data.agent.AgentControlType
import com.agclio.domain.model.AiModel
import com.agclio.domain.model.QuotaWindowUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ComposerPanelSnapshotTest {
    private val empty = ComposerPanelSnapshot(AiModel("a", "A"), emptyList(), emptyList(), null, 500, false)
    private val level = ComposerOptionGroup(AgentControlCategory.REASONING, "effort",
        listOf(ComposerControlOption("high", "High", selected = true) { error("stale write") }), false)
    private val toggle = level.copy(id = "thinking", type = AgentControlType.TOGGLE)
    private val cached = empty.copy(
        groups = listOf(level.copy(thinkingToggle = toggle)),
        balance = ComposerBalanceUi("10", "top-up", "details"),
    ).displayOnly()

    @Test fun draftCachePrefetchDoesNotWakeOrNegotiateMissingCapabilities() {
        assertEquals(DraftCatalogRead.CACHED, draftCatalogRead("atRestCached", false))
        assertEquals(DraftCatalogRead.CACHED, draftCatalogRead("atRestCached", true))
        assertEquals(DraftCatalogRead.DEFER, draftCatalogRead(null, false))
        assertEquals(DraftCatalogRead.DEFER, draftCatalogRead("unavailable", false))
        assertEquals(DraftCatalogRead.NATIVE, draftCatalogRead(null, true))
    }

    @Test fun reopeningWithEmptyReadCannotReplayActions() {
        val result = empty.copy(model = AiModel("", "")).withPrevious(cached, true)
        assertEquals("a", result.model.id)
        val row = result.groups.single()
        assertTrue(row.options.single().selected)
        assertFalse(row.enabled)
        assertFalse(checkNotNull(row.thinkingToggle).enabled)
        row.options.single().onSelect()
        assertNull(result.balance?.topUpUrl)
        assertNull(result.balance?.usageUrl)
    }

    @Test fun partialReadOnlyEnablesTheReturningControl() {
        val result = empty.copy(groups = listOf(toggle)).withPrevious(cached, true)
        assertFalse(result.groups.single().enabled)
        assertTrue(checkNotNull(result.groups.single().thinkingToggle).enabled)
        val restored = empty.copy(groups = listOf(level)).withPrevious(result.displayOnly(), true)
        assertTrue(restored.groups.single().enabled)
        assertFalse(checkNotNull(restored.groups.single().thinkingToggle).enabled)
    }

    @Test fun explicitChangesOverrideCachedValues() {
        assertTrue(empty.copy(persistent = true).withPrevious(cached, true).groups.isEmpty())
        assertNull(empty.withPrevious(cached, false).balance)
        val other = empty.copy(model = AiModel("b", "B")).withPrevious(cached, true)
        assertTrue(other.groups.isEmpty())
        assertNull(other.balance)
    }

    @Test fun partialNativeReadKeepsSelectionAndReorderedChoicesKeepTheirBindings() {
        val old = level.copy(options = listOf(
            ComposerControlOption("medium", "Medium", false),
            ComposerControlOption("high", "High", true),
        ))
        var selected = ""
        val partial = old.copy(options = listOf(
            ComposerControlOption("high", "High", false, confirmedWrite = true, onSelect = { selected = "high" }),
            ComposerControlOption("medium", "Medium", false, onSelect = { selected = "medium" }),
        ))
        val prior = empty.copy(groups = listOf(old)).displayOnly()
        val merged = empty.copy(groups = listOf(partial)).withPrevious(prior, true).groups.single()
        assertEquals(listOf("medium", "high"), merged.options.map { it.id })
        assertTrue(merged.options.single { it.id == "high" }.selected)
        assertFalse(merged.options.single { it.id == "high" }.confirmedWrite)
        assertTrue(merged.enabled)
        merged.options.first().onSelect()
        assertEquals("medium", selected)

        val native = partial.copy(options = partial.options.map { it.copy(selected = it.id == "medium") })
        val updated = empty.copy(groups = listOf(native)).withPrevious(prior, true).groups.single()
        assertTrue(updated.options.single { it.id == "medium" }.selected)
        assertFalse(updated.options.single { it.id == "high" }.selected)

        val unmatched = partial.copy(unmatchedSelection = true)
        assertTrue(empty.copy(groups = listOf(unmatched)).withPrevious(prior, true)
            .groups.single().options.none { it.selected })
    }

    @Test fun exactHandoffKeepsTheMissingNativeRowOperableUntilAllRowsHaveObservations() {
        var selected = ""
        val draftLevel = level.copy(options = listOf(
            ComposerControlOption("medium", "Medium", false, onSelect = { selected = "draft-medium" }),
            ComposerControlOption("high", "High", true, onSelect = { selected = "draft-high" }),
        ))
        val permission = ComposerOptionGroup(AgentControlCategory.PERMISSION, "permission",
            listOf(ComposerControlOption("ask", "Ask", true, onSelect = { selected = "draft-ask" })), false)
        val draft = listOf(draftLevel, permission)
        val partial = draftLevel.copy(options = listOf(
            ComposerControlOption("medium", "Medium", false, onSelect = { selected = "native-medium" }),
        ))
        assertFalse(composerHandoffComplete(draft, listOf(partial)))
        val merged = mergeComposerSlots(draft, listOf(partial), false)
        val effort = merged.single { it.id == draftLevel.id }
        assertEquals(listOf("medium", "high"), effort.options.map { it.id })
        assertTrue(effort.options.single { it.id == "high" }.selected)
        effort.options.first().onSelect()
        assertEquals("native-medium", selected)
        merged.single { it.id == permission.id }.options.single().onSelect()
        assertEquals("draft-ask", selected)
        val actual = partial.copy(options = partial.options.map { it.copy(selected = true) })
        assertTrue(composerHandoffComplete(draft, listOf(actual, permission)))
        val final = mergeComposerSlots(draft, listOf(actual, permission), false)
        assertEquals("medium", final.single { it.id == draftLevel.id }.options.single().id)
        assertTrue(final.single { it.id == draftLevel.id }.options.single().selected)
    }

    @Test fun firstSendAcknowledgedBeforeNativeControlsDoesNotRevertPreparedSelection() {
        val draft = level.copy(options = listOf(
            ComposerControlOption("medium", "Medium", false),
            ComposerControlOption("high", "High", true),
        ))
        // Native thread creation may still report the default before the first
        // prompt applies the frozen intent. Delivery ACK does not settle this.
        val initial = draft.copy(options = draft.options.map { it.copy(selected = it.id == "medium") })
        val prepared = mapOf(draft.id to "high")
        assertFalse(composerHandoffComplete(listOf(draft), listOf(initial), prepared))
        val waiting = mergeComposerSlots(listOf(draft), listOf(initial), false, prepared).single()
        assertTrue(waiting.options.single { it.id == "high" }.selected)
        assertFalse(waiting.options.single { it.id == "high" }.confirmedWrite)
        assertFalse(waiting.options.single { it.id == "medium" }.selected)
        val confirmed = initial.copy(options = initial.options.map { it.copy(selected = it.id == "high") })
        assertTrue(composerHandoffComplete(listOf(draft), listOf(confirmed), prepared))

        // A real mismatch/rejection is an observation, rather than missing data.
        val rejected = initial.copy(transition = com.agclio.data.agent.AgentControlTransition(
            "high", com.agclio.data.agent.AgentControlWriteState.Rejected("Not accepted")))
        val actual = mergeComposerSlots(listOf(draft), listOf(rejected), false, prepared).single()
        assertTrue(actual.options.single { it.id == "medium" }.selected)
        assertFalse(actual.options.single { it.id == "high" }.selected)
    }

    @Test fun reopeningAfterFirstSendKeepsPreparedModelAndEffortUntilNativeSettles() {
        val previous = empty.copy(model = AiModel("chosen", "Chosen"), groups = listOf(level)).displayOnly()
        val incoming = empty.copy(model = AiModel("default", "Default"), persistent = true)
        val pending = mapOf("model" to "chosen", "effort" to "high")
        val interim = incoming.withPrevious(previous, true, pending)
        assertEquals("chosen", interim.model.id)
        assertFalse(interim.persistent)
        assertTrue(interim.groups.single().options.single().selected)
        assertEquals("default", incoming.withPrevious(previous, true).model.id)
    }

    @Test fun persistentEffortDoesNotHideADistinctNativeThinkingSwitch() {
        val live = empty.copy(groups = listOf(toggle), persistent = true)
        val result = live.withPrevious(cached, true, mapOf("effort" to "persistent"))
        assertEquals("thinking", result.groups.single().id)
        assertTrue(result.groups.single().enabled)
    }

    @Test fun partialQuotaRefreshPreservesOrderAndDoesNotExtendMissingDeadline() {
        val first = QuotaWindowUi("5h", .75f)
        val second = QuotaWindowUi("7d", .5f)
        val before = panelQuotas(listOf("" to listOf(first, second)), null, 100)
        val update = panelQuotas(listOf("" to listOf(first.copy(remaining = .25f))), null, 200)
        val merged = mergePanelQuotas(before, update)
        assertEquals(listOf(update.single().second.first(), before.single().second.last()), merged.single().second)
        assertEquals(merged, mergePanelQuotas(merged, emptyList()))
    }

    @Test fun accountReceiptAgeNeverRestartsOnPanelOpen() {
        val window = QuotaWindowUi("5h", .25f, observedAtMs = 100L)
        val before = panelQuotas(listOf("" to listOf(window)), null, 1_000L).single().second.single()
        val reopen = panelQuotas(listOf("" to listOf(window)), null, 900_000L).single().second.single()
        assertEquals(before.deadline, reopen.deadline)
        assertEquals(100L + com.agclio.data.agent.AgentQuotaStatus.NATIVE_FRESHNESS_MS, reopen.deadline)
        val unobserved = panelQuotas(listOf("" to listOf(window.copy(observedAtMs=0L))), null, 1_000L)
        assertEquals(0L, unobserved.single().second.single().deadline)
    }
    @Test fun explicitNativeUnsupportedRemovesPreviouslyPaintedEffortButNotIndependentThinking() {
        val fresh = empty.copy(retiredControlIds = setOf("effort"), groups = listOf(toggle))
        val result = fresh.withPrevious(cached, true)
        assertEquals("thinking", result.groups.single().id)
        assertNull(result.groups.single().thinkingToggle)
        assertEquals("thinking", empty.copy(retiredControlIds = setOf("effort")).withPrevious(cached, true).groups.single().id)
        assertTrue(empty.copy(retiredControlIds = setOf("effort", "thinking")).withPrevious(cached, true).groups.isEmpty())
    }

    @Test fun labeledInternalPlaceholderModelIdUpdatesSnapshotWhileUnlabeledFallsBack() {
        val named = empty.copy(model = AiModel("MODEL_PLACEHOLDER_M37", "Gemini Neon"))
        assertEquals("MODEL_PLACEHOLDER_M37", named.withPrevious(cached, true).model.id)
        assertEquals("Gemini Neon", named.withPrevious(cached, true).model.displayName)
        val unlabeled = empty.copy(model = AiModel("MODEL_PLACEHOLDER_M37", "MODEL_PLACEHOLDER_M37"))
        assertEquals("a", unlabeled.withPrevious(cached, true).model.id)
    }
}
