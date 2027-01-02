package com.agclio.data.session

import com.agclio.data.agent.AgentConnection
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RustSessionControlProjectionTest {

    private fun runningSnapshot(
        provider: ProviderId,
        phase: RunPhase = RunPhase.RUNNING,
        nativeExt: kotlinx.serialization.json.JsonElement = kotlinx.serialization.json.JsonNull,
        slashCommands: List<SlashCommand> = emptyList(),
        canonicalMeta: SessionCanonicalMeta = SessionCanonicalMeta(),
    ) = SessionSnapshot(
        key = SessionKey(profile = "default", provider = provider, conversationId = "conv-1"),
        runState = RunState(phase = phase, activeTurnId = if (provider == ProviderId.CODEX &&
            (phase == RunPhase.RUNNING || phase == RunPhase.WAITING_APPROVAL)) "native-turn" else null),
        slashCommands = slashCommands,
        canonicalMeta = canonicalMeta,
        nativeExt = nativeExt,
    )

    @Test
    fun canSteerRespectsAdvertisedProviderCapabilities() {
        val codexCaps = ProviderCapabilities(
            provider = ProviderId.CODEX,
            protocol = "app-server-v2",
            permissionModel = "codex_decisions",
            supportsSteer = true,
        )
        val openCodeCaps = ProviderCapabilities(
            provider = ProviderId.OPENCODE,
            protocol = "http-sse",
            permissionModel = "opencode_rule_permissions",
            supportsSteer = false,
        )

        val codexRunning = runningSnapshot(ProviderId.CODEX)
            .projectChatControls(AgentConnection.READY, emptyList(), "", codexCaps)
        assertTrue(codexRunning.canSteer)
        assertTrue(codexRunning.canSend)

        val codexIdle = runningSnapshot(ProviderId.CODEX, phase = RunPhase.IDLE)
            .projectChatControls(AgentConnection.READY, emptyList(), "", codexCaps)
        assertFalse(codexIdle.canSteer)

        val openCodeRunning = runningSnapshot(ProviderId.OPENCODE)
            .projectChatControls(AgentConnection.READY, emptyList(), "", openCodeCaps)
        assertFalse(openCodeRunning.canSteer)
        assertTrue(openCodeRunning.canSend)
        val openCodeWithSteering = runningSnapshot(ProviderId.OPENCODE)
            .projectChatControls(AgentConnection.READY, emptyList(), "", openCodeCaps.copy(supportsSteer = true, supportsQueue = true))
        assertTrue(openCodeWithSteering.canSteer)
        assertTrue(openCodeWithSteering.canQueue)
    }

    @Test
    fun codexWaitingForNativeInputCanQueueButCannotSteer() {
        val waiting = runningSnapshot(ProviderId.CODEX, phase = RunPhase.WAITING_APPROVAL)
        val controls = waiting.projectChatControls(AgentConnection.READY, emptyList(), "")
        assertTrue(controls.canSend)
        assertTrue(controls.canQueue)
        assertFalse(controls.canSteer)
        val missing = runningSnapshot(ProviderId.CODEX).copy(runState = RunState(phase = RunPhase.RUNNING))
        assertFalse(missing.canSteerNow())
        assertTrue(missing.canQueueNow())
        assertFalse(waiting.copy(runState = RunState(phase = RunPhase.WAITING_APPROVAL)).canQueueNow())
        assertFalse(runningSnapshot(ProviderId.CLAUDE, phase = RunPhase.WAITING_APPROVAL).canQueueNow())
    }

    @Test
    fun acpCanSteerUsesCanonicalMetaAndIgnoresLegacyRawNativeExt() {
        val acpDefault = runningSnapshot(ProviderId.ACP)
            .projectChatControls(AgentConnection.READY, emptyList(), "")
        assertFalse(acpDefault.canSteer)

        val legacyRawOnly = runningSnapshot(
            provider = ProviderId.ACP,
            nativeExt = buildJsonObject { put("supportsSteeringExtension", JsonPrimitive(true)) },
        ).projectChatControls(AgentConnection.READY, emptyList(), "")
        assertFalse(legacyRawOnly.canSteer)

        val acpCanonical = runningSnapshot(
            provider = ProviderId.ACP,
            canonicalMeta = SessionCanonicalMeta(canSteer = true),
        ).projectChatControls(AgentConnection.READY, emptyList(), "")
        assertTrue(acpCanonical.canSteer)

        val staticAcp = ProviderCapabilities(ProviderId.ACP, "acp", "acp_permission_options")
        assertTrue(runningSnapshot(
            provider = ProviderId.ACP,
            canonicalMeta = SessionCanonicalMeta(canSteer = true),
        ).canSteerNow(staticAcp))
        assertFalse(runningSnapshot(ProviderId.ACP).canSteerNow(staticAcp))

        val acpCancelling = runningSnapshot(
            provider = ProviderId.ACP,
            phase = RunPhase.CANCELLING,
            canonicalMeta = SessionCanonicalMeta(canSteer = true),
        ).projectChatControls(AgentConnection.READY, emptyList(), "")
        assertFalse(acpCancelling.canSteer)
        assertFalse(acpCancelling.canSend)
    }

    @Test
    fun unobservedCapabilitiesStayFailOpenForNativeNonAcpProviders() {
        val claudeRunning = runningSnapshot(
            provider = ProviderId.CLAUDE,
            slashCommands = listOf(SlashCommand(name = "compact", description = "Compact context", argumentHint = "[focus]")),
        ).projectChatControls(AgentConnection.READY, emptyList(), "")

        assertTrue(claudeRunning.canSteer)
        assertEquals(1, claudeRunning.commands.size)
        assertEquals("compact", claudeRunning.commands.first().id)
        assertEquals("[focus]", claudeRunning.commands.first().argumentHint)

        assertFalse(runningSnapshot(ProviderId.OPENCODE).canSteerNow(null))
        assertTrue(runningSnapshot(ProviderId.AGY).canSteerNow(null))
        assertFalse(runningSnapshot(ProviderId.DSH).canSteerNow(null))
    }

    @Test
    fun canQueueAndQueuedCountProjectFromCapabilitiesAndCanonicalMeta() {
        val openCodeCaps = ProviderCapabilities(
            provider = ProviderId.OPENCODE,
            protocol = "http-sse",
            permissionModel = "opencode_rule_permissions",
            supportsSteer = false,
            supportsQueue = true,
        )
        val openCodeRunning = runningSnapshot(ProviderId.OPENCODE).copy(
            canonicalMeta = SessionCanonicalMeta(queuedCount = 2),
        ).projectChatControls(AgentConnection.READY, emptyList(), "", openCodeCaps)

        assertFalse(openCodeRunning.canSteer)
        assertTrue(openCodeRunning.canQueue)
        assertEquals(2, openCodeRunning.queuedCount)

        val openCodeIdle = runningSnapshot(ProviderId.OPENCODE, phase = RunPhase.IDLE)
            .projectChatControls(AgentConnection.READY, emptyList(), "", openCodeCaps)
        assertFalse(openCodeIdle.canQueue)

        assertTrue(runningSnapshot(ProviderId.CODEX).canQueueNow(null))
        assertTrue(runningSnapshot(ProviderId.CLAUDE).canQueueNow(null))
        assertTrue(runningSnapshot(ProviderId.OPENCODE).canQueueNow(null))
        assertTrue(runningSnapshot(ProviderId.AGY).canQueueNow(null))
        assertTrue(runningSnapshot(ProviderId.DSH).canQueueNow(null))
        assertFalse(runningSnapshot(ProviderId.ACP).canQueueNow(null))

        val canonicalSteer = runningSnapshot(ProviderId.ACP).copy(
            canonicalMeta = SessionCanonicalMeta(canSteer = true, queuedCount = -1),
        ).projectChatControls(AgentConnection.READY, emptyList(), "")
        assertTrue(canonicalSteer.canSteer)
        assertEquals(0, canonicalSteer.queuedCount)
    }

    @Test fun nativeComposerRetainsTypedChoiceValues() {
        val nullValue = kotlinx.serialization.json.JsonNull
        val boolValue = JsonPrimitive(false)
        val objectValue = buildJsonObject { put("id", JsonPrimitive("native")) }
        fun row(id: String, value: kotlinx.serialization.json.JsonElement) = buildJsonObject { put("id", JsonPrimitive(id)); put("value", value) }
        val option = ConfigOption(id = "test", category = "mode", label = "Native", choices = listOf(row("default", nullValue), row("false", boolValue), row("full", objectValue)))
        assertEquals(nullValue, option.nativeComposerChoiceValue("default"))
        assertEquals(boolValue, option.nativeComposerChoiceValue("false"))
        assertEquals(objectValue, option.nativeComposerChoiceValue("full"))
        assertNull(option.nativeComposerChoiceValue("not-advertised"))
        assertEquals(boolValue, ConfigOption(id = "bool", category = "mode", label = "Native", controlType = "boolean").nativeComposerChoiceValue("false"))
    }

    @Test fun canonicalControlTransitionsProjectPreparedRejectedAndCodexPendingModel() {
        val codexSnap = runningSnapshot(
            ProviderId.CODEX,
            canonicalMeta = SessionCanonicalMeta(
                controlTransitions = listOf(
                    CanonicalControlTransition(controlId = "model", targetChoiceId = "new", state = "preparedForNextTurn"),
                    CanonicalControlTransition(controlId = "effort", targetChoiceId = "high", state = "preparedForNextTurn"),
                    CanonicalControlTransition(controlId = "sandboxMode", targetChoiceId = "danger-full-access", state = "preparedForNextTurn"),
                ),
            ),
        ).copy(
            configOptions = listOf(
                ConfigOption(id = "model", category = "model", label = "Model", value = JsonPrimitive("old"), choices = listOf(JsonPrimitive("old"), JsonPrimitive("new"))),
                ConfigOption(id = "effort", category = "thought_level", label = "Effort", value = JsonPrimitive("medium"), choices = listOf(JsonPrimitive("medium"), JsonPrimitive("high"))),
                ConfigOption(id = "sandboxMode", category = "permission", label = "Sandbox", value = JsonPrimitive("workspace-write"), choices = listOf(JsonPrimitive("read-only"), JsonPrimitive("workspace-write"), JsonPrimitive("danger-full-access"))),
            ),
        )
        val controls = codexSnap.projectChatControls(AgentConnection.READY, emptyList(), "old").options
        val effort = controls.single { it.id == "effort" }
        assertEquals("medium", effort.selectedId)
        assertEquals("high", effort.transition?.targetId)
        assertEquals(com.agclio.data.agent.AgentControlWriteState.PreparedForNextTurn, effort.transition?.state)
        val sandbox = controls.single { it.id == "sandboxMode" }
        assertEquals("workspace-write", sandbox.selectedId)
        assertEquals("danger-full-access", sandbox.transition?.targetId)
        assertEquals("new", codexSnap.pendingCodexModel())
    }

    @Test fun legacyRawPendingConfigAndSlashCommandsInNativeExtAreIgnored() {
        val snap = runningSnapshot(
            ProviderId.CLAUDE,
            nativeExt = kotlinx.serialization.json.Json.parseToJsonElement(
                """{"pendingConfig":{"set_model":{"model":"stale-model"}},"slashCommands":["stale"]}"""
            ),
        ).copy(
            configOptions = listOf(
                ConfigOption(id = "model", category = "model", label = "Model", value = JsonPrimitive("sonnet"), choices = listOf(JsonPrimitive("sonnet"), JsonPrimitive("opus"))),
                ConfigOption(id = "fast_mode", category = "mode", label = "Fast", value = JsonPrimitive("off"), choices = listOf(JsonPrimitive("on"), JsonPrimitive("off"))),
            ),
        )
        val projectedWithoutCanonical = snap.projectChatControls(AgentConnection.READY, emptyList(), "sonnet")
        assertNull(projectedWithoutCanonical.options.single { it.id == "model" }.transition)
        assertTrue(projectedWithoutCanonical.commands.isEmpty())

        val codexLegacyOnly = runningSnapshot(
            ProviderId.CODEX,
            nativeExt = kotlinx.serialization.json.Json.parseToJsonElement("""{"pendingConfig":{"model":"legacy-only"}}"""),
        )
        assertNull(codexLegacyOnly.pendingCodexModel())

        val withCanonical = snap.copy(
            canonicalMeta = SessionCanonicalMeta(
                controlTransitions = listOf(
                    CanonicalControlTransition(controlId = "model", targetChoiceId = "opus", state = "preparedForNextTurn"),
                    CanonicalControlTransition(controlId = "fast_mode", targetChoiceId = "on", state = "rejected", reason = "denied"),
                ),
            ),
        ).projectChatControls(AgentConnection.READY, emptyList(), "sonnet").options
        assertEquals("opus", withCanonical.single { it.id == "model" }.transition?.targetId)
        assertEquals(com.agclio.data.agent.AgentControlWriteState.PreparedForNextTurn, withCanonical.single { it.id == "model" }.transition?.state)
        assertEquals("on", withCanonical.single { it.id == "fast_mode" }.transition?.targetId)
        assertEquals(com.agclio.data.agent.AgentControlWriteState.Rejected("denied"), withCanonical.single { it.id == "fast_mode" }.transition?.state)

        val cleared = snap.copy(canonicalMeta = SessionCanonicalMeta(controlTransitions = emptyList()))
            .projectChatControls(AgentConnection.READY, emptyList(), "sonnet").options
        assertNull(cleared.single { it.id == "model" }.transition)
    }
}
