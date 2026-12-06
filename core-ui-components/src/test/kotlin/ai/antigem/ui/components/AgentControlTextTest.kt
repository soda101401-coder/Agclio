package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentControlChoice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AgentControlTextTest {
    @Test fun sameNativeIdCanHaveDifferentPermissionSemantics() {
        val codex = AgentControlChoice("auto", "Default Permissions")
        val claude = AgentControlChoice("auto", "Auto mode")
        val control = AgentControl("mode", "Permission", "auto", listOf(codex), category = "permission")
        assertEquals(R.string.quick_permission_default, AgentControlText.choiceRes(control, codex))
        assertEquals(R.string.quick_permission_smart, AgentControlText.choiceRes(control, claude))
        assertNull(AgentControlText.choiceRes(control, AgentControlChoice("auto", "auto")))
    }

    @Test fun knownReasoningLabelsUseSharedTranslations() {
        val choice = AgentControlChoice("xhigh", "XHigh")
        val control = AgentControl("reasoning", "Reasoning", "xhigh", listOf(choice), category = "reasoning")
        assertEquals(R.string.claude_ui_kit_effort_xhigh, AgentControlText.choiceRes(control, choice))
        assertNull(AgentControlText.choiceRes(control, AgentControlChoice("custom", "Vendor-specific tier")))
        val variant = control.copy(category = "model_config")
        assertNull(AgentControlText.choiceRes(variant, choice))
        assertEquals("xhigh", choice.id)
    }
}
