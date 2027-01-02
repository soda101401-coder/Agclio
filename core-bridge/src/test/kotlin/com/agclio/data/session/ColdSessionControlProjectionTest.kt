package com.agclio.data.session

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class ColdSessionControlProjectionTest {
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
