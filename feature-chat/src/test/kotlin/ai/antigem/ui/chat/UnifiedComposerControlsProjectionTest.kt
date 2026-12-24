package ai.antigem.ui.chat

import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentControlCategory
import ai.antigem.data.agent.AgentControlChoice
import ai.antigem.data.agent.AgentControlPlacement
import ai.antigem.data.agent.AgentControlType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UnifiedComposerControlsProjectionTest {

    private fun control(
        id: String,
        category: AgentControlCategory,
        placement: AgentControlPlacement = AgentControlPlacement.QUICK,
        type: AgentControlType = AgentControlType.SELECT,
    ) = AgentControl(
        id = id,
        label = id,
        selectedId = "a",
        choices = listOf(AgentControlChoice("a", "A"), AgentControlChoice("b", "B")),
        category = category,
        type = type,
        placement = placement,
    )

    @Test
    fun `orders controls by Zed semantic priority and pushes MODEL_CONFIG to overflow`() {
        val raw = listOf(
            control("extra", AgentControlCategory.OTHER, AgentControlPlacement.MORE),
            control("thinking", AgentControlCategory.REASONING),
            control("temp", AgentControlCategory.MODEL_CONFIG, AgentControlPlacement.QUICK),
            control("fast", AgentControlCategory.SPEED, type = AgentControlType.TOGGLE),
            control("perm", AgentControlCategory.PERMISSION),
            control("mode", AgentControlCategory.MODE),
            control("model", AgentControlCategory.MODEL),
        )

        val groups = projectComposerControlGroups(
            controls = raw,
            localize = { it },
            onSelect = { _, _ -> },
        )

        assertEquals(
            listOf("mode", "fast", "model", "thinking", "perm", "temp", "extra"),
            groups.map { it.id },
        )
        assertFalse(groups.first { it.id == "mode" }.advanced)
        assertFalse(groups.first { it.id == "fast" }.advanced)
        assertTrue(groups.first { it.id == "temp" }.advanced)
        assertTrue(groups.first { it.id == "extra" }.advanced)
    }
}
