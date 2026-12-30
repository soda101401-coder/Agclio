package com.agclio.domain.model

import org.junit.Assert.assertEquals
import org.junit.Test

class AgentRunPresentationTest {
    @Test fun nativeWaitingLabelsAffectOnlyPresentation() {
        val native = AgentRunSnapshot(
            phase = AgentRunPhase.WAITING_APPROVAL, label = "waitingOnUserInput"
        )
        assertEquals(AgentRunPhase.WAITING_INPUT, native.presentationPhase)
        assertEquals(AgentRunPhase.WAITING_APPROVAL, native.phase)
        assertEquals("waitingOnUserInput", native.label)
        assertEquals(AgentRunPhase.WAITING_APPROVAL, native.copy(label = "waitingOnApproval").presentationPhase)
        assertEquals(AgentRunPhase.WAITING_APPROVAL, native.copy(label = "ask me").presentationPhase)
        assertEquals(AgentRunPhase.RUNNING_COMMAND, native.copy(phase = AgentRunPhase.RUNNING_COMMAND).presentationPhase)
        assertEquals(AgentRunPhase.WAITING_APPROVAL, native.copy(isCanceling = true).presentationPhase)
    }
}
