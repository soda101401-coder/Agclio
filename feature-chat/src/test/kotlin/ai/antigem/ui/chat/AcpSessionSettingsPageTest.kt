package ai.antigem.ui.chat

import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentControlChoice
import ai.antigem.data.agent.AgentControlPlacement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AcpSessionSettingsPageTest {
    @Test
    fun pageShowsOnlyAdvancedAcpOptionsAndKeepsExactNativeIds() {
        val selected = AgentControlChoice("manual-native-id", "手动")
        val unselected = AgentControlChoice("next-native-id", "原生名称")
        val controls = listOf(
            AgentControl("model-mode", "模式", selected.id, listOf(selected), placement = AgentControlPlacement.QUICK),
            AgentControl("permission:advanced", "权限", selected.id, listOf(selected, unselected), placement = AgentControlPlacement.MORE),
            AgentControl("provider-setting", "设置", selected.id, listOf(selected), placement = AgentControlPlacement.SETTINGS),
        )
        val calls = mutableListOf<Pair<String, String>>()
        val native = projectComposerControlGroups(controls, { it }, acpSessionKey = "conversation:session") { control, option ->
            calls += control.id to option
        }
        val foreign = projectComposerControlGroups(controls, { it }) { _, _ -> error("Wrong backend") }
        val editable = (native + foreign).acpAdvancedSessionGroups()
        assertEquals(listOf("permission:advanced"), editable.map { it.id })
        assertEquals(selected.id, editable.single().options.single { it.selected }.id)
        assertEquals("原生名称", editable.single().options.last().label)
        editable.single().options.last().onSelect()
        assertEquals(listOf("permission:advanced" to "next-native-id"), calls)
    }

    @Test
    fun changingProviderNativeSessionOrChatInvalidatesThePageTarget() {
        val target = AcpSessionSettingsTarget("chat", "provider", "session")
        assertTrue(target.matches("chat", "provider", "session"))
        assertFalse(target.matches("other-chat", "provider", "session"))
        assertFalse(target.matches("chat", "different-provider", "session"))
        assertFalse(target.matches("chat", "provider", "resumed-session"))
        assertFalse(target.matches("chat", "provider", null))
    }
}
