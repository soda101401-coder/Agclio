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

    @Test fun partialQuotaRefreshPreservesOrderAndDoesNotExtendMissingDeadline() {
        val first = QuotaWindowUi("5h", .75f)
        val second = QuotaWindowUi("7d", .5f)
        val before = panelQuotas(listOf("" to listOf(first, second)), null, 100)
        val update = panelQuotas(listOf("" to listOf(first.copy(remaining = .25f))), null, 200)
        val merged = mergePanelQuotas(before, update)
        assertEquals(listOf(update.single().second.first(), before.single().second.last()), merged.single().second)
        assertEquals(merged, mergePanelQuotas(merged, emptyList()))
    }
}
