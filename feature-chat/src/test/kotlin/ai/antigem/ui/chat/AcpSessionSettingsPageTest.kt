package ai.antigem.ui.chat

import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentControlChoice
import ai.antigem.data.agent.AgentControlPlacement
import ai.antigem.data.agent.AgentChatControls
import ai.antigem.data.agent.AgentConnection
import ai.antigem.domain.model.Conversation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AcpSessionSettingsPageTest {
    @Test
    fun pageShowsNativeQuickAndAdvancedOptionsAndKeepsExactNativeIds() {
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
        val editable = (native + foreign).acpSessionGroups()
        assertEquals(listOf("model-mode", "permission:advanced"), editable.map { it.id })
        val permission = editable.last()
        assertEquals(selected.id, permission.options.single { it.selected }.id)
        assertEquals("原生名称", permission.options.last().label)
        permission.options.last().onSelect()
        assertEquals(listOf("permission:advanced" to "next-native-id"), calls)
    }

    @Test
    fun entryRequiresCurrentReadyNativeOptionsAndDoesNotDependOnModel() {
        val native = Conversation(id = "chat", sessionId = "session", acpProvider = "provider")
        val target = AcpSessionSettingsTarget("chat", "provider", "session")
        val option = AgentControl("mode", "Mode", "plan", listOf(AgentControlChoice("plan", "Plan")),
            placement = AgentControlPlacement.QUICK)
        val ready = AgentChatControls("chat", AgentConnection.READY, modelId = "a", options = listOf(option))
        assertEquals(target, resolveAcpSessionSettingsTarget(native, ready))
        assertEquals(target, resolveAcpSessionSettingsTarget(native, ready.copy(modelId = "b")))
        assertNull(resolveAcpSessionSettingsTarget(native, ready, advancedOnly = true))
        assertEquals(target, resolveAcpSessionSettingsTarget(native, ready.copy(
            options = listOf(option.copy(placement = AgentControlPlacement.MORE))), advancedOnly = true))
        assertNull(resolveAcpSessionSettingsTarget(native.copy(readOnly = true), ready))
        assertNull(resolveAcpSessionSettingsTarget(native.copy(paseo = true), ready))
        assertNull(resolveAcpSessionSettingsTarget(native.copy(sessionId = ""), ready))
        assertNull(resolveAcpSessionSettingsTarget(native.copy(acpProvider = null), ready))
        assertNull(resolveAcpSessionSettingsTarget(native, ready.copy(conversationId = "other")))
        assertNull(resolveAcpSessionSettingsTarget(native, ready.copy(connection = AgentConnection.DISCONNECTED)))
        assertNull(resolveAcpSessionSettingsTarget(native, ready.copy(options = emptyList())))
        assertNull(resolveAcpSessionSettingsTarget(native, ready.copy(options = listOf(
            option.copy(placement = AgentControlPlacement.SETTINGS)))))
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
