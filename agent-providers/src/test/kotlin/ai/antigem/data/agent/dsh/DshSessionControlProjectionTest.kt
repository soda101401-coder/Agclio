package ai.antigem.data.agent.dsh

import ai.antigem.protocol.dsh.DshModelCatalog
import ai.antigem.protocol.dsh.DshModelSelection
import ai.antigem.protocol.dsh.DshModelSpec
import ai.antigem.protocol.dsh.DshProviderCatalog
import ai.antigem.data.agent.AgentControlBinding
import ai.antigem.data.agent.AgentControlScope
import ai.antigem.data.agent.AgentControlTransition
import ai.antigem.data.agent.AgentControlWriteState
import org.junit.Assert.*
import org.junit.Test

class DshSessionControlProjectionTest {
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

    @Test fun liveSelectionNeverUsesAnUnrelatedDraftOrDefaultWithoutConfirmation() {
        val default = DshModelSelection("p", "default", "medium")
        assertNull(DshSessionControlState("s", null, null, false).displayedModel("s", default))
        assertNull(DshSessionControlState("a", null, default, true).displayedModel("b", default))
        assertEquals(default, DshSessionControlState("s", null, null, true).displayedModel("s", default))
    }
}
