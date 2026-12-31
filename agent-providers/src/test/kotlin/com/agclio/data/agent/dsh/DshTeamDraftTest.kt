package com.agclio.data.agent.dsh

import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class DshTeamDraftTest {
    @Test fun ordinaryWorkDoesNotOverrideNativeDefaultPermission() {
        val draft = buildDshTeamDraft(false, false, "custom", "provider:model", "high")
        assertFalse(draft.containsKey("permissionPreset"))
        assertEquals(JsonPrimitive("custom"), draft["agentPreset"])
        assertEquals(JsonPrimitive("provider:model"), draft["reasoningModel"])
        assertEquals(JsonPrimitive("high"), draft["reasoningEffort"])
    }

    @Test fun autonomousDotWorkUsesNativeFullPreset() {
        val draft = buildDshTeamDraft(false, false, null, "provider:model", "high", autonomousDotWork = true)
        assertEquals(JsonPrimitive("danger-full-access"), draft["permissionPreset"])
        assertFalse(draft.containsKey("mode"))
        assertEquals(JsonPrimitive("provider:model"), draft["reasoningModel"])
    }

    @Test fun explicitReadOnlyAndIsolatedChatKeepReadOnlyPreset() {
        for ((readOnly, im) in listOf(true to false, false to true, true to true)) {
            assertEquals(JsonPrimitive("read-only"),
                buildDshTeamDraft(readOnly, im, null, "", null, autonomousDotWork = true)["permissionPreset"])
        }
    }
}
