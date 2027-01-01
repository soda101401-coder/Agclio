package com.agclio.data.session

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class RustInteractionRequestProjectionTest {
    private val blocking = ApprovalItem("allow-1", "command", "Approve")
    private val continued = ApprovalItem("question-1", "dsh_question", "Question")
    private val key = SessionKey("default", ProviderId.DSH, "session")
    private fun snapshot(vararg requests: ApprovalItem, pending: List<ApprovalItem> = listOf(blocking)) = SessionSnapshot(
        key = key,
        runState = RunState(phase = RunPhase.RUNNING),
        pendingApprovals = pending,
        canonicalMeta = SessionCanonicalMeta(nonBlockingInteractions = requests.toList()),
    )

    @Test fun projectionDoesNotChangeBlockingStateOrWire() {
        val snap = snapshot(continued)
        val projected = snap.projectInteractionRequests()
        assertEquals(listOf("allow-1", "question-1"), projected.map { it.requestId })
        assertSame(blocking, projected.first())
        assertTrue(projected.last().nonBlockingInteraction)
        assertFalse(projected.first().nonBlockingInteraction)
        assertEquals(listOf(blocking), snap.pendingApprovals)
        assertEquals(RunPhase.RUNNING, snap.runState.phase)
        val encoded = SessionRuntimeJson.encodeToJsonElement(ApprovalItem.serializer(), projected.last()) as JsonObject
        assertFalse(encoded.containsKey("nonBlockingInteraction"))
        assertEquals(JsonPrimitive("question-1"), encoded["requestId"])
    }

    @Test fun onlyCurrentScopeAndUnchangedNativeContentPreserveIdentity() {
        val snap = snapshot(continued)
        val projected = snap.projectInteractionRequests()
        assertSame(projected.last(), snapshot(continued).projectInteractionRequests(projected).last())
        assertNotSame(projected.last(), snapshot(continued.copy(title = "Changed")).projectInteractionRequests(projected).last())
        assertNotSame(projected.last(), snapshot(continued).projectInteractionRequests().last())
    }

    @Test fun ignoresLegacyRawInteractionRequestsAndUsesCanonicalMeta() {
        val legacyOnly = SessionSnapshot(
            key = key,
            runState = RunState(phase = RunPhase.RUNNING),
            pendingApprovals = listOf(blocking),
            nativeExt = JsonObject(mapOf("interactionRequests" to JsonArray(listOf(
                SessionRuntimeJson.encodeToJsonElement(ApprovalItem.serializer(), continued),
            )))),
        )
        assertEquals(listOf(blocking), legacyOnly.projectInteractionRequests())

        val rustItem = ApprovalItem("rust-q", "dsh_question", "From Rust")
        val projected = legacyOnly.copy(
            canonicalMeta = SessionCanonicalMeta(nonBlockingInteractions = listOf(rustItem)),
        ).projectInteractionRequests()
        assertEquals(listOf("allow-1", "rust-q"), projected.map { it.requestId })
        assertTrue(projected.last().nonBlockingInteraction)

        val cleared = legacyOnly.copy(
            canonicalMeta = SessionCanonicalMeta(nonBlockingInteractions = emptyList()),
        ).projectInteractionRequests()
        assertEquals(listOf("allow-1"), cleared.map { it.requestId })
    }
}
