package com.agclio.data.session

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class ColdSessionControlProjectionTest {
    @Test fun dshNativeReceiptSurvivesCachedDirectoryAndSessionChanges() {
        val first = Json.parseToJsonElement("""{"modelSelection":{"next":{"provider":"p","model":"a","reasoningEffort":"high"}},"permissions":{"currentValue":"read"},"plan":{"active":true},"agentPreset":"a"}""")
        val second = Json.parseToJsonElement("""{"modelSelection":{"next":{"provider":"p","model":"b"}},"permissions":{"currentValue":"write"},"plan":{"active":false},"agentPresetSelectable":false}""")
        assertEquals(JsonPrimitive("p:a"), dshObservedControlValue(first, "model"))
        assertEquals(JsonPrimitive("high"), dshObservedControlValue(first, "reasoningEffort"))
        assertEquals(JsonPrimitive("read"), dshObservedControlValue(first, "permissionPreset"))
        assertEquals(JsonPrimitive("plan"), dshObservedControlValue(first, "mode"))
        assertEquals(JsonPrimitive("a"), dshObservedControlValue(first, "agentPreset"))
        assertEquals(JsonPrimitive("p:b"), dshObservedControlValue(second, "model"))
        assertEquals(JsonNull, dshObservedControlValue(second, "reasoningEffort"))
        assertEquals(JsonPrimitive("write"), dshObservedControlValue(second, "permissionPreset"))
        assertEquals(JsonPrimitive("normal"), dshObservedControlValue(second, "mode"))
        assertNull(dshObservedControlValue(second, "agentPreset"))
        assertNull(dshObservedControlValue(JsonNull, "reasoningEffort"))
        assertEquals(JsonPrimitive("high"), dshObservedControlValue(first, "reasoningEffort"))
    }

    @Test fun cachedNullDefaultRequiresActualNativeSelection() {
        val option = ConfigOption("variant", "thought_level", "Variant", value = JsonNull, choices = listOf(
            Json.parseToJsonElement("""{"id":"default","value":null,"nativeSelected":true}"""),
            JsonPrimitive("high"),
        ))
        assertNull(option.withObservedCatalogValue(null, true).toAgentControl().selectedId)
        assertEquals("default", option.withObservedCatalogValue(JsonNull, true).toAgentControl().selectedId)
        assertEquals("high", option.withObservedCatalogValue(JsonPrimitive("high"), true).toAgentControl().selectedId)
    }

    @Test fun openCodeDeferredDefaultUsesCanonicalControlTransition() {
        val observed = ConfigOption("variant", "thought_level", "Variant", value = JsonPrimitive("high"), choices = listOf(
            Json.parseToJsonElement("""{"id":"default","value":null}"""), JsonPrimitive("high"),
        ))
        val snap = SessionSnapshot(
            key = SessionKey("work", ProviderId.OPENCODE, "session"),
            configOptions = listOf(observed),
            canonicalMeta = SessionCanonicalMeta(
                controlTransitions = listOf(
                    CanonicalControlTransition(controlId = "variant", targetChoiceId = "default", state = "preparedForNextTurn"),
                ),
            ),
        )
        fun controls(s: SessionSnapshot) = s.projectChatControls(com.agclio.data.agent.AgentConnection.READY, emptyList(), "").options.single()
        val staged = controls(snap)
        assertEquals("high", staged.selectedId)
        assertEquals("default", staged.transition?.targetId)
        assertEquals(com.agclio.data.agent.AgentControlWriteState.PreparedForNextTurn, staged.transition?.state)
        assertNull(controls(snap.copy(canonicalMeta = SessionCanonicalMeta(controlTransitions = emptyList()))).transition)
    }

    @Test fun acpReopeningShowsCanonicalPendingOptionNotConfirmedSelection() {
        val observed = ConfigOption("reasoning", "thought_level", "Reasoning", value = JsonPrimitive("low"),
            choices = listOf(JsonPrimitive("low"), JsonPrimitive("high")))
        val snap = SessionSnapshot(
            key = SessionKey("work", ProviderId.ACP, "session"),
            configOptions = listOf(observed),
            canonicalMeta = SessionCanonicalMeta(
                controlTransitions = listOf(
                    CanonicalControlTransition(controlId = "reasoning", targetChoiceId = "high", state = "preparedForNextTurn"),
                ),
            ),
        )
        val staged = snap.projectChatControls(com.agclio.data.agent.AgentConnection.READY, emptyList(), "").options.single()
        assertEquals("low", staged.selectedId)
        assertEquals("high", staged.transition?.targetId)
        assertEquals(com.agclio.data.agent.AgentControlWriteState.PreparedForNextTurn, staged.transition?.state)
        assertNull(snap.copy(canonicalMeta = SessionCanonicalMeta()).projectChatControls(com.agclio.data.agent.AgentConnection.READY, emptyList(), "").options.single().transition)
    }
}
