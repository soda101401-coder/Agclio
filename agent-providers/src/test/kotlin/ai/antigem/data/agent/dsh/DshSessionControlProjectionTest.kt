package ai.antigem.data.agent.dsh

import ai.antigem.protocol.dsh.DshModelCatalog
import ai.antigem.protocol.dsh.DshModelSelection
import ai.antigem.protocol.dsh.DshModelSpec
import ai.antigem.protocol.dsh.DshProviderCatalog
import ai.antigem.data.agent.AgentControlBinding
import ai.antigem.data.agent.AgentControlScope
import ai.antigem.data.agent.AgentControlTransition
import ai.antigem.data.agent.AgentControlWriteState
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class DshSessionControlProjectionTest {
    private fun obj(json: String) = Json.parseToJsonElement(json).jsonObject

    @Test fun inheritedDraftFollowsNativeDefaultWithoutReplacingExplicitPreference() {
        val cached = DshModelCatalog(defaultSelection = DshModelSelection("first", "one"))
        val live = cached.copy(defaultSelection = DshModelSelection("second", "two"))
        assertEquals("first:one", cached.dshDraftModelId(""))
        assertEquals("second:two", live.dshDraftModelId(""))
        assertEquals("", live.copy(defaultSelection = null).dshDraftModelId(""))
        assertEquals("first:one", live.dshDraftModelId("first:one"))
    }

    @Test fun legacyDraftPreferenceUsesTheFirstAvailableNativeProvider() {
        val catalog = DshModelCatalog(providers = listOf(
            DshProviderCatalog("unavailable", "Unavailable", available = false,
                models = listOf(DshModelSpec("unavailable", "Unavailable", "same", "Same"))),
            DshProviderCatalog("first", "First",
                models = listOf(DshModelSpec("first", "First", "same", "Same"))),
            DshProviderCatalog("second", "Second",
                models = listOf(DshModelSpec("second", "Second", "same", "Same"))),
        ))
        assertEquals("first:same", catalog.dshDraftModelId("SaMe"))
        assertEquals("unknown", catalog.dshDraftModelId("unknown"))
    }

    @Test fun draftEffortUsesOnlyNativeDefaultsForTheSelectedModel() {
        val model = DshModelSpec("provider", "Provider", "model", "Model",
            reasoningEfforts = listOf("off", "low", "high"), defaultReasoningEffort = "low")
        val profile = DshModelSelection("provider", "model", "high")
        assertEquals("high", model.dshReasoningEffort(null, profile))
        assertEquals("high", model.dshReasoningEffort("unsupported", profile))
        assertEquals("off", model.dshReasoningEffort("off", profile))
        assertEquals("low", model.dshReasoningEffort(null, profile.copy(provider = "other")))
        assertEquals("low", model.dshReasoningEffort(null, profile.copy(provider = "Provider")))
        assertEquals("low", model.dshReasoningEffort(null, profile.copy(reasoningEffort = "unsupported")))
        assertNull(model.copy(defaultReasoningEffort = null).dshReasoningEffort(null))
    }

    @Test fun onlyAnExplicitNativeSuccessConfirmsTheCommand() {
        assertEquals(AgentControlWriteState.Accepted, dshCommandWriteState(obj("""{"result":{"kind":"success"}}""")))
        assertEquals(AgentControlWriteState.Rejected("read-only not available"),
            dshCommandWriteState(obj("""{"result":{"kind":"error","text":"read-only not available"}}""")))
        listOf("""{}""", """{"ok":true}""", """{"result":{"kind":"unknown"}}""").forEach {
            assertEquals(AgentControlWriteState.AwaitingNative, dshCommandWriteState(obj(it)))
        }
    }

    @Test fun storedDraftPermissionsRequireExactOwnerAndActualCreationWorkspace() {
        val owner = DshDraftControlOwner("local:ubuntu", Any(), "a")
        val current = AgentControlBinding(owner, AgentControlScope.SESSION, "", null, "first", "initial-model")
        val stage = DshDraftAgentPreset(owner, "first", "read-only")
        assertTrue(stage.isFor(current, "first"))
        assertTrue(stage.isFor(current.copy(modelId = "another-model"), "first"))
        assertFalse(stage.isFor(current, "another-workspace"))
        assertFalse(stage.isFor(current.copy(workspaceId = "another-workspace")))
        assertFalse(stage.isFor(current.copy(owner = owner.copy(draftIdentity = Any()))))
        assertFalse(stage.isFor(current.copy(owner = owner.copy(accountId = "b"))))
        assertFalse(stage.isFor(null))
    }

    @Test fun nativePlanKeepsActualSelectionWhileTargetAwaitsNextStep() {
        val entering = DshPlanMode(active = false, pending = true)
        assertEquals("execute", entering.observedChoiceId)
        assertEquals(AgentControlTransition("plan", AgentControlWriteState.AwaitingNative), entering.transition)
        val exiting = DshPlanMode(active = true, pending = true)
        assertEquals("plan", exiting.observedChoiceId)
        assertEquals(AgentControlTransition("execute", AgentControlWriteState.AwaitingNative), exiting.transition)
        assertNull(DshPlanMode(active = true).transition)
    }

    @Test fun separateDraftsAndWorkspaceCannotReuseCapturedControl() = runBlocking<Unit> {
        val original = AgentControlBinding(DshDraftControlOwner("local:ubuntu", Any(), "account-a"),
            AgentControlScope.SESSION, "", null, "first-project", "official:pro")
        val draft = original.owner as DshDraftControlOwner
        val replacements = listOf(
            original.copy(owner = draft.copy(draftIdentity = Any())),
            original.copy(owner = draft.copy(origin = "local:fedora")),
            original.copy(owner = draft.copy(accountId = "account-b")),
            original.copy(workspaceId = "second-project"),
            original.copy(modelId = "official:flash"),
        )
        assertEquals("first-project", executeDshBound(original, { original }) { it.workspaceId })
        replacements.forEach { replacement ->
            assertThrows(IllegalStateException::class.java) { runBlocking {
                executeDshBound(original, { replacement }) { error("must not write") }
            } }
        }
    }

    @Test fun projectsForwardAndReverseFromNativePendingAndActive() {
        val p = DshSessionControlProjection()
        assertTrue(p.acceptBaseline(obj("""{"kind":"sequenced","asOfSeq":1,"values":{"plan":{"active":false,"pending":false}}}""")))
        assertTrue(p.acceptChange(obj("""{"seq":2,"changes":[{"key":"plan","val":{"active":false,"pending":true}}]}""")))
        assertEquals(DshPlanMode(false, true), p.plan)
        assertTrue(p.plan!!.target)
        assertTrue(p.acceptChange(obj("""{"seq":3,"changes":[{"key":"plan","val":{"active":true,"pending":false}}]}""")))
        assertTrue(p.plan!!.active)
        assertTrue(p.acceptChange(obj("""{"seq":4,"changes":[{"key":"plan","val":{"active":true,"pending":true}}]}""")))
        assertFalse(p.plan!!.target)
        assertTrue(p.plan!!.active)
        assertTrue(p.acceptChange(obj("""{"seq":5,"changes":[{"key":"plan","val":{"active":false,"pending":false}}]}""")))
        assertFalse(p.plan!!.active)
    }

    @Test fun newestProjectionWinsOverBacklogAndOldRuntimeFrames() {
        val p = DshSessionControlProjection()
        assertTrue(p.acceptBaseline(obj("""{"kind":"sequenced","asOfSeq":12,"values":{"plan":{"active":true,"pending":false}}}""")))
        assertFalse(p.acceptChange(obj("""{"seq":11,"changes":[{"key":"plan","val":{"active":false,"pending":true}}]}""")))
        assertTrue(p.acceptChange(obj("""{"seq":14,"changes":[{"key":"plan","val":{"active":true,"pending":true}}]}""")))
        assertFalse(p.acceptChange(obj("""{"seq":13,"changes":[{"key":"plan","val":{"active":true,"pending":false}}]}""")))
        assertFalse(p.acceptBaseline(obj("""{"kind":"sequenced","asOfSeq":12,"values":{}}""")))
        p.acceptLegacyEvent("plan/mode", obj("""{"active":false}"""), false)
        assertEquals(DshPlanMode(true, true), p.plan)
        val other = DshSessionControlProjection()
        assertFalse(other.acceptChange(obj("""{"seq":99,"changes":[{"key":"plan","val":{"active":true}}]}""")))
        assertNull(other.plan)
    }

    @Test fun doesNotInterpretUnverifiedOrMalformedState() {
        val p = DshSessionControlProjection()
        assertFalse(p.acceptBaseline(obj("""{"kind":"migration-required","asOfSeq":4,"values":{"plan":{"active":true}}}""")))
        assertNull(p.plan)
        assertTrue(p.acceptBaseline(obj("""{"kind":"sequenced","asOfSeq":4,"values":{"plan":{"active":"true"}}}""")))
        assertNull(p.plan)
    }

    @Test fun followSnapshotWinsOverItsOwnHistoryWithoutLiveProjection() {
        val p = DshSessionControlProjection()
        p.acceptOpening(obj("""{"values":{"plan":{"active":false,"pending":false},"permissions":{"currentValue":"workspace-write"}}}"""))
        p.acceptLegacyEvent("plan/mode", obj("""{"active":true}"""), true)
        p.acceptLegacyEvent("permission/preset", obj("""{"preset":"read-only"}"""), true)
        assertFalse(p.plan!!.active)
        assertEquals("workspace-write", p.permission)
        p.acceptLegacyEvent("plan/mode", obj("""{"active":true}"""), false)
        assertTrue(p.plan!!.active)
        val q = DshSessionControlProjection()
        q.acceptLegacyEvent("plan/mode", obj("""{"active":true}"""), true)
        q.acceptLegacyEvent("plan/mode", obj("""{"active":false}"""), true)
        assertFalse(q.plan!!.active)
    }

    @Test fun alignsCurrentPermissionAndNextModelButNeverUsesLastUsed() {
        val p = DshSessionControlProjection()
        p.acceptBaseline(obj("""{"kind":"sequenced","asOfSeq":1,"values":{"permissions":{"currentValue":"workspace-write"},"modelSelection":{"next":null,"lastUsed":{"provider":"p","model":"old"}}}}"""))
        assertEquals("workspace-write", p.permission)
        assertTrue(p.modelKnown)
        assertNull(p.model)
        assertTrue(p.acceptChange(obj("""{"seq":2,"changes":[{"key":"modelSelection","val":{"next":{"provider":"p","model":"new","reasoningEffort":"high"}}},{"key":"permissions","val":{"currentValue":"auto"}},{"key":"agentPreset","val":"minimal"},{"key":"agentPresetSelectable","val":false}]}""")))
        assertEquals(DshModelSelection("p", "new", "high"), p.model)
        assertEquals("auto", p.permission)
        assertEquals("minimal", p.agentPreset)
        assertEquals(false, p.agentPresetSelectable)
    }

    @Test fun latePresetAcknowledgementCannotOverwriteNativePreset() {
        val p = DshSessionControlProjection()
        assertTrue(p.acceptLegacyPresetAcknowledgement("legacy"))
        assertEquals("legacy", p.agentPreset)
        assertTrue(p.acceptBaseline(obj("""{"kind":"sequenced","asOfSeq":1,"values":{"agentPreset":"standard"}}""")))
        assertTrue(p.acceptChange(obj("""{"seq":2,"changes":[{"key":"agentPreset","val":"minimal"}]}""")))
        assertFalse(p.acceptLegacyPresetAcknowledgement("standard"))
        assertEquals("minimal", p.agentPreset)
    }

    @Test fun reasoningCanOnlyTargetTheModelItWasShownFor() {
        assertEquals("p:B", dshModelForWrite("p:B", null, "p:A"))
        assertEquals("p:B", dshModelForWrite("p:B", "p:B", "p:B"))
        assertThrows(IllegalStateException::class.java) { dshModelForWrite("p:A", "p:A", "p:B") }
        assertThrows(IllegalStateException::class.java) { dshModelForWrite("p:A", "p:A", null) }
        assertNull(dshModelForWrite("", "", ""))
    }

    @Test fun liveSelectionNeverUsesAnUnrelatedDraftOrDefaultWithoutConfirmation() {
        val default = DshModelSelection("p", "default", "medium")
        assertNull(DshSessionControlState("s", null, null, false).displayedModel("s", default))
        assertNull(DshSessionControlState("a", null, default, true).displayedModel("b", default))
        assertEquals(default, DshSessionControlState("s", null, null, true).displayedModel("s", default))
        val p = DshSessionControlProjection()
        assertTrue(p.acceptLegacyModelAcknowledgement(default))
        assertTrue(p.acceptBaseline(obj("""{"kind":"sequenced","asOfSeq":3,"values":{"modelSelection":{"next":{"provider":"p","model":"native"}}}}""")))
        assertFalse(p.acceptLegacyModelAcknowledgement(default))
        assertEquals("p:native", p.model?.compositeId)
    }

    @Test fun slashClassificationPreservesNativePlanAndPermissionText() {
        listOf("/plan", "/plan off", "/plan full prompt", "  /plan\nmore", "/permission read-only").forEach {
            assertTrue(isDshSessionControlCommand(it))
        }
        listOf("/planning", "/permission-list", "/compact", "some /plan").forEach {
            assertFalse(isDshSessionControlCommand(it))
        }
    }

    @Test fun queuedCommandCannotMoveToAnotherSessionOrRpc() = runBlocking<Unit> {
        class Target(val session: String, val rpc: String)
        val a = Target("same-session", "original-rpc")
        var current: Target? = a
        assertEquals("same-session", executeDshBound(a, { current }) { it.session })
        current = Target("same-session", "replacement-rpc")
        assertThrows(IllegalStateException::class.java) { runBlocking {
            executeDshBound(a, { current }) { error("must not write") }
        } }
        current = null
        assertThrows(IllegalStateException::class.java) { runBlocking {
            executeDshBound(a, { current }) { error("must not write") }
        } }
    }
}
