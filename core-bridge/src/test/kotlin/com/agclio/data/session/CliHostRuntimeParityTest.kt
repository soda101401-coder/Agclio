package com.agclio.data.session

import com.agclio.domain.model.AgentRunPhase
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CliHostRuntimeParityTest {

    @Test
    fun approvalCountUsesRuntimeSnapshot() {
        val snap = SessionSnapshot(
            key = SessionKey(profile = "default", provider = ProviderId.ACP, conversationId = "acp-hygiene"),
            messages = listOf(
                SessionMessage(
                    id = "m1",
                    role = "assistant",
                    text = "",
                    toolCalls = listOf(
                        ToolRecord(id = "tc-done", kind = "command", name = "bash", status = "SUCCESS"),
                        ToolRecord(id = "tc-live", kind = "command", name = "bash", status = "RUNNING"),
                    ),
                )
            ),
            pendingApprovals = listOf(
                ApprovalItem(
                    requestId = "req-stale",
                    kind = "permission",
                    title = "Run bash",
                    payload = buildJsonObject { put("toolCallId", JsonPrimitive("tc-done")) },
                ),
                ApprovalItem(
                    requestId = "req-live",
                    kind = "permission",
                    title = "Run bash",
                    payload = buildJsonObject { put("toolCallId", JsonPrimitive("tc-live")) },
                ),
            ),
        )
        assertEquals(2, snap.toAgentRunSnapshot().pendingApprovalCount)
    }

    @Test
    fun acpCompactionAndPromptSuggestionsProjectedFromCanonicalMetaOnly() {
        val acpSnap = SessionSnapshot(
            key = SessionKey(profile = "default", provider = ProviderId.ACP, conversationId = "acp-29"),
            runState = RunState(phase = RunPhase.RUNNING),
            canonicalMeta = SessionCanonicalMeta(
                compacting = true,
                providerPresentation = SessionProviderPresentation(
                    promptSuggestions = listOf("Run unit tests", "Summarize diff"),
                ),
            ),
            nativeExt = buildJsonObject {
                put("compaction", buildJsonObject { put("status", JsonPrimitive("idle")) })
                put("promptSuggestions", buildJsonArray { add(JsonPrimitive("Stale legacy")) })
            },
        )
        assertTrue(acpSnap.isCompacting())
        assertTrue(acpSnap.toContextWindowState().isCompacting)
        assertEquals(AgentRunPhase.COMPACTING, acpSnap.toAgentRunSnapshot().phase)
        assertEquals(listOf("Run unit tests", "Summarize diff"), acpSnap.acpPromptSuggestions())

        val rawOnly = acpSnap.copy(canonicalMeta = SessionCanonicalMeta())
        assertEquals(false, rawOnly.isCompacting())
        assertEquals(emptyList<String>(), rawOnly.acpPromptSuggestions())
    }
}
