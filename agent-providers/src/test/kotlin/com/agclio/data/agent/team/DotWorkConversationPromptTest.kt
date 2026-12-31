package com.agclio.data.agent.team

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DotWorkConversationPromptTest {
    @Test fun nativeWorkPromptPreservesRoutingAndRequestsRealProgress() {
        val original = "[Dot IM Chat | room]\n[Delivery only]\nUser: check the files"
        val work = dotWorkConversationPrompt(original, pureChat = false)
        assertTrue(work.endsWith(original))
        assertTrue(work.contains("takes priority over prior work"))
        assertTrue(work.contains("answer it or acknowledge the change visibly before continuing"))
        assertTrue(work.contains("acknowledge the user briefly before tools"))
        assertTrue(work.contains("do not invent progress"))
        assertTrue(work.contains("Remain silent on delivery-only turns"))
        assertEquals(original, dotWorkConversationPrompt(original, pureChat = true))
    }
}
