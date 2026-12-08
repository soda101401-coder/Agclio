package ai.antigem.ui.chat

import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentControlCategory
import ai.antigem.data.agent.AgentControlChoice
import ai.antigem.data.agent.AgentControlPlacement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ComposerPresentationResolverTest {
    @Test
    fun preservesExactBackendSelectedIdAndPendingConfirmation() {
        val selectedCalls = mutableListOf<Pair<String, String>>()
        val permission = AgentControl(
            id = "permission",
            label = "权限",
            selectedId = "manual",
            choices = listOf(
                AgentControlChoice("manual", "手动"),
                AgentControlChoice("auto", "完全"),
            ),
            category = "permission",
            confirmedWrite = true,
            placement = AgentControlPlacement.QUICK,
        )
        val pending = ConfirmedComposerChoice(target = "auto", inFlight = "auto")
        val groups = projectComposerControlGroups(
            controls = listOf(permission),
            localize = { it },
            pendingOf = { pending },
            onSelect = { control, choiceId -> selectedCalls += control.id to choiceId },
        )

        assertEquals(1, groups.size)
        val group = groups.single()
        assertFalse(group.advanced)
        assertEquals(AgentControlCategory.PERMISSION, group.category)
        // Confirmed backend state remains "manual" while "auto" is only requested/confirming.
        val manual = group.options.first { it.id == "manual" }
        val auto = group.options.first { it.id == "auto" }
        assertTrue(manual.selected)
        assertFalse(manual.requested)
        assertFalse(auto.selected)
        assertTrue(auto.requested)
        assertTrue(auto.confirming)
        assertTrue(auto.confirmedWrite)

        auto.onSelect()
        assertEquals(listOf("permission" to "auto"), selectedCalls)
    }

    @Test
    fun unknownSpeedDoesNotSelectStandardOrInventAnInheritChoice() {
        val speed = AgentControl(
            id = "speed", label = "Next turn speed", selectedId = null,
            choices = listOf(AgentControlChoice("default", "Standard"), AgentControlChoice("priority", "Fast")),
            category = "speed",
        )
        val calls = mutableListOf<String>()
        val group = projectComposerControlGroups(
            controls = listOf(speed), localize = { it },
            onSelect = { _, id -> calls += id },
        ).single()
        assertEquals(listOf("default", "priority"), group.options.map { it.id })
        assertTrue(group.options.none { it.selected })
        group.options.last().onSelect()
        assertEquals(listOf("priority"), calls)
    }

    @Test
    fun explicitQuickPlacementKeepsModelVariantsVisible() {
        val variant = AgentControl("reasoning", "Model variant", "low",
            listOf(AgentControlChoice("low", "Low"), AgentControlChoice("high", "High")),
            category = "model_config", placement = AgentControlPlacement.QUICK)
        val group = projectComposerControlGroups(listOf(variant), { it }, onSelect = { _, _ -> }).single()
        assertFalse(group.advanced)
        assertEquals("low", group.options.single { it.selected }.id)
    }

    @Test
    fun partitionsCoreAndAdvancedConsistentlyAndDropsSettingsPlacement() {
        val controls = listOf(
            AgentControl("reasoning", "推理", "medium", listOf(AgentControlChoice("medium", "中"), AgentControlChoice("high", "高")), category = "reasoning"),
            AgentControl("review", "成果审阅", "auto", listOf(AgentControlChoice("auto", "自动")), category = "review", placement = AgentControlPlacement.MORE),
            AgentControl("hidden", "仅设置", "a", listOf(AgentControlChoice("a", "A")), category = "other", placement = AgentControlPlacement.SETTINGS),
            AgentControl("empty", "空选项", null, emptyList(), category = "mode"),
        )
        val groups = projectComposerControlGroups(
            controls = controls,
            localize = { it },
            onSelect = { _, _ -> },
        )

        assertEquals(listOf("reasoning", "review"), groups.map { it.id })
        assertFalse(groups[0].advanced)
        assertTrue(groups[1].advanced)
        assertEquals("medium", groups[0].options.single { it.selected }.id)
    }
}
