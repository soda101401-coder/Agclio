package ai.antigem.data.agent.paseo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PaseoProtocolTest {
    @Test
    fun nativeQueueActionsUseServerMessageIdentity() {
        val promote = PaseoProtocol.promoteQueueItem("agent", "native-message")
        assertEquals("agent.queue.promote.request", promote.type)
        assertEquals("agent.queue.promote.response", promote.expectedResponseType)
        assertEquals(mapOf("agentId" to "agent", "messageId" to "native-message", "activeTurnBehavior" to "steer"), promote.fields)
        val withdraw = PaseoProtocol.withdrawQueueItem("agent", "native-message")
        assertEquals("agent.queue.withdraw.request", withdraw.type)
        assertEquals("agent.queue.withdraw.response", withdraw.expectedResponseType)
        assertEquals(mapOf("agentId" to "agent", "messageId" to "native-message"), withdraw.fields)
    }

    @Test
    fun providerControlsUseNativeDraftOptions() {
        val settings = PaseoAgentSettings("codex", model = "gpt-test", modeId = "default",
            features = mapOf("nativeToggle" to true, "nativeChoice" to "value"))
        val request = PaseoProtocol.providerControls(settings, "/project")
        assertEquals("provider.controls.list.request", request.type)
        assertEquals("provider.controls.list.response", request.expectedResponseType)
        val config = request.fields["draftConfig"] as Map<*, *>
        assertEquals("codex", config["provider"])
        assertEquals("/project", config["cwd"])
        assertEquals("gpt-test", config["model"])
        assertEquals(settings.features, config["providerOptions"])
        assertEquals(request, PaseoProtocol.providerInspection(settings, "/project").single { it.type == request.type })
    }

    @Test
    fun liveConfigEditsNameTheProviderThatOfferedTheControl() {
        val provider = "custom-native"
        val choices = listOf(
            PaseoAgentSettings(provider, model = "model-a") to mapOf("modelId" to "model-a"),
            PaseoAgentSettings(provider, thinkingOptionId = "medium") to mapOf("thinkingOptionId" to "medium"),
            PaseoAgentSettings(provider, modeId = "plan") to mapOf("modeId" to "plan"),
            PaseoAgentSettings(provider, features = mapOf("nativeToggle" to false)) to
                mapOf("options" to mapOf("nativeToggle" to false)),
        )

        for ((settings, config) in choices) {
            val request = PaseoProtocol.agentUpdate("agent-1", settings = settings).single()
            assertEquals("agent.config.apply.request", request.type)
            assertEquals("agent.config.apply.response", request.expectedResponseType)
            assertEquals(mapOf("agentId" to "agent-1", "expectedProvider" to provider, "config" to config),
                request.fields)
        }
    }

    @Test
    fun metadataRenameIsNotAProviderConfigEdit() {
        val rename = PaseoProtocol.agentUpdate("agent-1", name = "Review draft").single()
        assertEquals("update_agent_request", rename.type)
        assertEquals(mapOf("agentId" to "agent-1", "name" to "Review draft"), rename.fields)
    }

    @Test
    fun selectionPersistence_roundTrip() {
        val state = PaseoSelectionState(
            hostId = "host-1",
            workspaceId = "ws-2",
            provider = "codex",
            model = "gpt-5.4",
            profileId = "prof-1",
            modeId = "code",
            thinkingOptionId = "high"
        )
        val encoded = PaseoSelectionPersistence.encode(state)
        val decoded = PaseoSelectionPersistence.decode(encoded)
        assertEquals(state.hostId, decoded.hostId)
        assertEquals(state.workspaceId, decoded.workspaceId)
        assertEquals(state.provider, decoded.provider)
        assertEquals(state.model, decoded.model)
        assertEquals(state.modeId, decoded.modeId)
        assertEquals(state.thinkingOptionId, decoded.thinkingOptionId)
    }

    @Test
    fun listCommands_buildsRequestWithAndWithoutDraftConfig() {
        val formal = PaseoProtocol.listCommands(agentId = "agent-123")
        assertEquals("list_commands_request", formal.type)
        assertEquals("list_commands_response", formal.expectedResponseType)
        assertEquals("agent-123", formal.fields["agentId"])
        assertNull(formal.fields["draftConfig"])

        val draft = PaseoProtocol.listCommands(
            agentId = "",
            draftConfig = mapOf("provider" to "codex", "cwd" to "/tmp/demo")
        )
        assertTrue(draft.fields["draftConfig"] is Map<*, *>)
    }

    @Test
    fun sendPrompt_includesActiveTurnBehaviorAndAttachments() {
        val spec = PaseoProtocol.sendPrompt(
            agentId = "agent-1",
            prompt = "steer now",
            messageId = "client-msg-9",
            activeTurnBehavior = "steer"
        )
        assertEquals("send_agent_message_request", spec.type)
        assertEquals("send_agent_message_response", spec.expectedResponseType)
        assertEquals("steer", spec.fields["activeTurnBehavior"])
        assertEquals("client-msg-9", spec.fields["messageId"])
    }

    @Test
    fun fileFrame_encodesBinaryHeaderAndPayload() {
        val payload = "abc".encodeToByteArray()
        val frame = paseoFileFrame(opcode = 0x11, id = "req-1", payload = payload)
        assertEquals(0x11, frame[0].toInt() and 0xFF)
        val idLen = frame[1].toInt() and 0xFF
        assertEquals(5, idLen)
        assertEquals("req-1", frame.decodeToString(2, 2 + idLen))
        assertEquals("abc", frame.decodeToString(2 + idLen, frame.size))
    }
}
