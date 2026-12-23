package ai.antigem.domain.chat

import ai.antigem.domain.model.MessageRole
import exa.language_server_pb.CortexStepStatus
import exa.language_server_pb.CortexStepType
import exa.language_server_pb.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtoStepTranscriptMapperTest {
    @Test
    fun projectsEmptyStepListCleanly() {
        assertTrue(ProtoStepTranscriptMapper.projectSteps(emptyList(), "conv-1").isEmpty())
    }

    @Test
    fun detectsWaitingAndActiveStepStatuses() {
        val waiting = Step(status = CortexStepStatus.CORTEX_STEP_STATUS_WAITING)
        val running = Step(status = CortexStepStatus.CORTEX_STEP_STATUS_RUNNING)
        val done = Step(status = CortexStepStatus.CORTEX_STEP_STATUS_DONE)
        val ask = Step(
            type = CortexStepType.CORTEX_STEP_TYPE_ASK_QUESTION,
            status = CortexStepStatus.CORTEX_STEP_STATUS_RUNNING,
        )
        assertTrue(ProtoStepTranscriptMapper.isWaitingInteraction(waiting))
        assertTrue(ProtoStepTranscriptMapper.isWaitingInteraction(ask))
        assertTrue(ProtoStepTranscriptMapper.isAskInputStep(ask))
        assertTrue(ProtoStepTranscriptMapper.isActiveStep(running))
        assertFalse(ProtoStepTranscriptMapper.isActiveStep(done))
        assertFalse(ProtoStepTranscriptMapper.isWaitingInteraction(done))
    }

    @Test
    fun detectsUserStepByType() {
        val user = Step(type = CortexStepType.CORTEX_STEP_TYPE_USER_INPUT)
        assertTrue(ProtoStepTranscriptMapper.isUserStep(user))
        assertEquals(0, ProtoStepTranscriptMapper.projectSteps(listOf(user), "conv-1").size)
        assertEquals(MessageRole.USER, MessageRole.USER)
    }
}
