package com.agclio.domain.chat

import com.agclio.domain.model.MessageRole
import org.json.JSONObject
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
        val waiting = JSONObject().put("status", ProtoStepTranscriptMapper.STATUS_WAITING)
        val running = JSONObject().put("status", 2)
        val done = JSONObject().put("status", ProtoStepTranscriptMapper.STATUS_DONE)
        val ask = JSONObject()
            .put("type", "CORTEX_STEP_TYPE_ASK_QUESTION")
            .put("status", ProtoStepTranscriptMapper.STATUS_RUNNING)
        assertTrue(ProtoStepTranscriptMapper.isWaitingInteraction(waiting))
        assertTrue(ProtoStepTranscriptMapper.isWaitingInteraction(ask))
        assertTrue(ProtoStepTranscriptMapper.isAskInputStep(ask))
        assertTrue(ProtoStepTranscriptMapper.isActiveStep(running))
        assertFalse(ProtoStepTranscriptMapper.isActiveStep(done))
        assertFalse(ProtoStepTranscriptMapper.isWaitingInteraction(done))
    }

    @Test
    fun detectsUserStepAndProjectsJsonTranscript() {
        val emptyUser = JSONObject().put("type", "CORTEX_STEP_TYPE_USER_INPUT")
        assertTrue(ProtoStepTranscriptMapper.isUserStep(emptyUser))
        assertEquals(0, ProtoStepTranscriptMapper.projectSteps(listOf(emptyUser), "conv-1").size)

        val steps = listOf(
            """{"type":"CORTEX_STEP_TYPE_USER_INPUT","userInput":{"items":[{"text":"hello"}]}}""",
            """{"status":"CORTEX_STEP_STATUS_DONE","plannerResponse":{"thinking":"plan","response":"world"}}""",
        )
        val messages = AgyTrajectoryArchiveCodec.decodeJsonStepsToMessages(steps, "conv-1")
        assertEquals(2, messages.size)
        assertEquals(MessageRole.USER, messages[0].role)
        assertEquals("hello", messages[0].content)
        assertEquals(MessageRole.ASSISTANT, messages[1].role)
        assertEquals("world", messages[1].content)
        assertEquals("plan", messages[1].thoughtText)
    }
}
