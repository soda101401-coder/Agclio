package com.agclio.data.agent.opencode

import com.agclio.data.agent.AgentControlCategory
import com.agclio.data.agent.AgentControlPlacement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OpenCodeChatVariantControlTest {
    @Test fun actualVariantsAreQuickReasoningAndKeepWireSelection() {
        val control = requireNotNull(openCodeChatVariantControl(listOf("low", "high", "max"), "high"))
        assertEquals(AgentControlCategory.REASONING, control.semantic)
        assertEquals(AgentControlPlacement.QUICK, control.placement)
        assertEquals("high", control.selectedId)
        assertEquals(listOf("default-model-variant", "low", "high", "max"), control.choices.map { it.id })
    }

    @Test fun unavailableNativeVariantsNeverInventReasoning() {
        assertNull(openCodeChatVariantControl(emptyList(), null))
    }
}
