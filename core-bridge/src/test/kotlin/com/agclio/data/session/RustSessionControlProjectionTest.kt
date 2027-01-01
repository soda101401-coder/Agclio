package com.agclio.data.session

import com.agclio.data.agent.AgentConnection
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RustSessionControlProjectionTest {

    private fun runningSnapshot(
        provider: ProviderId,
        phase: RunPhase = RunPhase.RUNNING,
        nativeExt: kotlinx.serialization.json.JsonElement = kotlinx.serialization.json.JsonNull,
        slashCommands: List<SlashCommand> = emptyList(),
    ) = SessionSnapshot(
        key = SessionKey(profile = "default", provider = provider, conversationId = "conv-1"),
        runState = RunState(phase = phase, activeTurnId = if (provider == ProviderId.CODEX &&
            (phase == RunPhase.RUNNING || phase == RunPhase.WAITING_APPROVAL)) "native-turn" else null),
        slashCommands = slashCommands,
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
    fun acpCanSteerDefaultsOffUnlessExtensionAdvertised() {
        val acpDefault = runningSnapshot(ProviderId.ACP)
            .projectChatControls(AgentConnection.READY, emptyList(), "")
        assertFalse(acpDefault.canSteer)

        val acpWithSteering = runningSnapshot(
            provider = ProviderId.ACP,
            nativeExt = buildJsonObject { put("supportsSteeringExtension", JsonPrimitive(true)) },
        ).projectChatControls(AgentConnection.READY, emptyList(), "")
        assertTrue(acpWithSteering.canSteer)

        val staticAcp = ProviderCapabilities(ProviderId.ACP, "acp", "acp_permission_options")
        assertTrue(runningSnapshot(
            provider = ProviderId.ACP,
            nativeExt = buildJsonObject { put("supportsSteeringExtension", JsonPrimitive(true)) },
        ).canSteerNow(staticAcp))
        assertFalse(runningSnapshot(
            provider = ProviderId.ACP,
            nativeExt = buildJsonObject { put("supportsSteeringExtension", JsonPrimitive(false)) },
        ).canSteerNow(staticAcp.copy(supportsSteer = true)))
        assertFalse(runningSnapshot(ProviderId.ACP).canSteerNow(staticAcp))

        val acpCancelling = runningSnapshot(
            provider = ProviderId.ACP,
            phase = RunPhase.CANCELLING,
            nativeExt = buildJsonObject { put("supportsSteeringExtension", JsonPrimitive(true)) },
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
    @Test fun nativeComposerRetainsTypedChoiceValues(){
        val nullValue=kotlinx.serialization.json.JsonNull
        val boolValue=JsonPrimitive(false)
        val objectValue=buildJsonObject{put("id",JsonPrimitive("native"))}
        fun row(id:String,value:kotlinx.serialization.json.JsonElement)=buildJsonObject{put("id",JsonPrimitive(id));put("value",value)}
        val option=ConfigOption(id="test",category="mode",label="Native",choices=listOf(row("default",nullValue),row("false",boolValue),row("full",objectValue)))
        assertEquals(nullValue,option.nativeComposerChoiceValue("default"));assertEquals(boolValue,option.nativeComposerChoiceValue("false"));assertEquals(objectValue,option.nativeComposerChoiceValue("full"));org.junit.Assert.assertNull(option.nativeComposerChoiceValue("not-advertised"));assertEquals(boolValue,ConfigOption(id="bool",category="mode",label="Native",controlType="boolean").nativeComposerChoiceValue("false"))
    }
    @Test fun claudeDeferredAndRejectedControlsDoNotReplaceNativeSelection() {
        val opts=listOf(ConfigOption(id="permission_mode",category="permission",label="Permission",
            value=JsonPrimitive("acceptEdits"),choices=listOf(JsonPrimitive("acceptEdits"),JsonPrimitive("plan"))))
        fun project(provider:ProviderId, ext:String) = runningSnapshot(
            provider,nativeExt=kotlinx.serialization.json.Json.parseToJsonElement(ext)
        ).copy(configOptions=opts).projectChatControls(AgentConnection.READY,emptyList(),"").options.single()
        val pending=project(ProviderId.CLAUDE,"""{"pendingConfig":{"set_permission_mode":{"subtype":"set_permission_mode","mode":"plan"}}}""")
        assertEquals("acceptEdits",pending.selectedId)
        assertEquals("plan",pending.transition?.targetId)
        assertEquals(com.agclio.data.agent.AgentControlWriteState.PreparedForNextTurn,pending.transition?.state)
        val rejection="""{"pendingConfigRejected":{"set_permission_mode":{"request":{"subtype":"set_permission_mode","mode":"plan"},"error":"not allowed"}}}"""
        val rejected=project(ProviderId.CLAUDE,rejection)
        assertEquals("acceptEdits",rejected.selectedId)
        assertEquals("plan",rejected.transition?.targetId)
        assertEquals(com.agclio.data.agent.AgentControlWriteState.Rejected("not allowed"),rejected.transition?.state)
        org.junit.Assert.assertNull(project(ProviderId.CODEX,rejection).transition)
    }
    @Test fun claudeAcknowledgedEffortIsPreparedNotObserved() {
        val opts=listOf(ConfigOption(id="effort",category="thought_level",label="Effort",
            value=JsonPrimitive("medium"),choices=listOf(JsonPrimitive("medium"),JsonPrimitive("high"))))
        val snapshot=runningSnapshot(ProviderId.CLAUDE,nativeExt=kotlinx.serialization.json.Json.parseToJsonElement(
            """{"acceptedConfig":{"apply_flag_settings":{"settings":{"effortLevel":"high"}}}}"""
        )).copy(configOptions=opts)
        val control=snapshot.projectChatControls(AgentConnection.READY,emptyList(),"").options.single()
        assertEquals("medium",control.selectedId)
        assertEquals("high",control.transition?.targetId)
        assertEquals(com.agclio.data.agent.AgentControlWriteState.PreparedForNextTurn,control.transition?.state)
    }

    @Test fun codexOfflineChoiceKeepsNativeSelectionAndPendingModelForSend() {
        val snap=runningSnapshot(ProviderId.CODEX,nativeExt=kotlinx.serialization.json.Json.parseToJsonElement(
            """{"pendingConfig":{"model":"new","effort":"high"}}"""
        )).copy(configOptions=listOf(
            ConfigOption(id="model",category="model",label="Model",value=JsonPrimitive("old"),choices=listOf(JsonPrimitive("old"),JsonPrimitive("new"))),
            ConfigOption(id="effort",category="thought_level",label="Effort",value=JsonPrimitive("medium"),choices=listOf(JsonPrimitive("medium"),JsonPrimitive("high")))
        ))
        val controls=snap.projectChatControls(AgentConnection.READY,emptyList(),"old").options
        val effort=controls.single{it.id=="effort"}
        assertEquals("medium",effort.selectedId)
        assertEquals("high",effort.transition?.targetId)
        assertEquals(com.agclio.data.agent.AgentControlWriteState.PreparedForNextTurn,effort.transition?.state)
        assertEquals("new",snap.pendingCodexModel())
    }
    @Test fun codexOfflinePlanAndNamedPermissionRetainObservedValues() {
        val snap=runningSnapshot(ProviderId.CODEX,nativeExt=kotlinx.serialization.json.Json.parseToJsonElement(
            """{"pendingConfig":{"collaborationMode":{"mode":"plan"},"permissions":":workspace"}}"""
        )).copy(configOptions=listOf(
            ConfigOption(id="collaborationMode",category="mode",label="Mode",value=JsonPrimitive("default"),choices=listOf(JsonPrimitive("default"),JsonPrimitive("plan"))),
            ConfigOption(id="permissionProfile",category="permission",label="Permission",value=JsonPrimitive(":read-only"),choices=listOf(JsonPrimitive(":read-only"),JsonPrimitive(":workspace")))
        ))
        val controls=snap.projectChatControls(AgentConnection.READY,emptyList(),"m").options
        assertEquals("default",controls.single{it.id=="collaborationMode"}.selectedId)
        assertEquals("plan",controls.single{it.id=="collaborationMode"}.transition?.targetId)
        assertEquals(":read-only",controls.single{it.id=="permissionProfile"}.selectedId)
        assertEquals(":workspace",controls.single{it.id=="permissionProfile"}.transition?.targetId)
        controls.forEach { assertEquals(com.agclio.data.agent.AgentControlWriteState.PreparedForNextTurn,it.transition?.state) }
    }

    @Test fun codexObservedAndPendingSandboxMatchNativeKebabCaseChoices() {
        val snap=runningSnapshot(ProviderId.CODEX,nativeExt=kotlinx.serialization.json.Json.parseToJsonElement(
            """{"pendingConfig":{"sandboxPolicy":{"type":"dangerFullAccess"}}}"""
        )).copy(configOptions=listOf(
            ConfigOption(id="sandboxMode",category="permission",label="Sandbox",value=JsonPrimitive("workspaceWrite"),choices=listOf(JsonPrimitive("read-only"),JsonPrimitive("workspace-write"),JsonPrimitive("danger-full-access")))
        ))
        val control=snap.projectChatControls(AgentConnection.READY,emptyList(),"m").options.single()
        assertEquals("workspace-write",control.selectedId)
        assertEquals("danger-full-access",control.transition?.targetId)
        assertEquals(com.agclio.data.agent.AgentControlWriteState.PreparedForNextTurn,control.transition?.state)
    }

    @Test fun canonicalControlTransitionsOverrideLegacyRawAndEmptyListClears() {
        val snap = runningSnapshot(
            ProviderId.CLAUDE,
            nativeExt = kotlinx.serialization.json.Json.parseToJsonElement(
                """{"pendingConfig":{"set_model":{"model":"stale-model"}}}"""
            ),
        ).copy(
            configOptions = listOf(
                ConfigOption(id = "model", category = "model", label = "Model", value = JsonPrimitive("sonnet"), choices = listOf(JsonPrimitive("sonnet"), JsonPrimitive("opus"))),
                ConfigOption(id = "fast_mode", category = "mode", label = "Fast", value = JsonPrimitive("off"), choices = listOf(JsonPrimitive("on"), JsonPrimitive("off"))),
            ),
            canonicalMeta = SessionCanonicalMeta(
                controlTransitions = listOf(
                    CanonicalControlTransition(controlId = "model", targetChoiceId = "opus", state = "preparedForNextTurn"),
                    CanonicalControlTransition(controlId = "fast_mode", targetChoiceId = "on", state = "rejected", reason = "denied"),
                ),
            ),
        )
        val controls = snap.projectChatControls(AgentConnection.READY, emptyList(), "sonnet").options
        assertEquals("opus", controls.single { it.id == "model" }.transition?.targetId)
        assertEquals(com.agclio.data.agent.AgentControlWriteState.PreparedForNextTurn, controls.single { it.id == "model" }.transition?.state)
        assertEquals("on", controls.single { it.id == "fast_mode" }.transition?.targetId)
        assertEquals(com.agclio.data.agent.AgentControlWriteState.Rejected("denied"), controls.single { it.id == "fast_mode" }.transition?.state)

        val cleared = snap.copy(canonicalMeta = SessionCanonicalMeta(controlTransitions = emptyList()))
            .projectChatControls(AgentConnection.READY, emptyList(), "sonnet").options
        assertEquals(null, cleared.single { it.id == "model" }.transition)
    }

}
