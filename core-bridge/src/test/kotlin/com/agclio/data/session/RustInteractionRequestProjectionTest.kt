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
        nativeExt = JsonObject(mapOf("interactionRequests" to JsonArray(requests.map {
            SessionRuntimeJson.encodeToJsonElement(ApprovalItem.serializer(), it)
        }))),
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

    @Test fun rejectsAmbiguousMetadataAndAcceptsOnlyActualContinuedRequests() {
        assertEquals(listOf(blocking), snapshot(continued, continued, blocking).projectInteractionRequests())
        val active = snapshot(continued, pending = emptyList())
        assertEquals("question-1", active.projectInteractionRequests().single().requestId)
        assertTrue(snapshot(pending = emptyList()).projectInteractionRequests(active.projectInteractionRequests()).isEmpty())
    }

    @Test fun canonicalNonBlockingInteractionsOverrideLegacyRawAndEmptyListClears() {
        val stale = snapshot(continued, pending = listOf(blocking))
        val rustItem = ApprovalItem("rust-q", "dsh_question", "From Rust")
        val projected = stale.copy(
            canonicalMeta = SessionCanonicalMeta(nonBlockingInteractions = listOf(rustItem)),
        ).projectInteractionRequests()
        assertEquals(listOf("allow-1", "rust-q"), projected.map { it.requestId })
        assertTrue(projected.last().nonBlockingInteraction)

        val cleared = stale.copy(
            canonicalMeta = SessionCanonicalMeta(nonBlockingInteractions = emptyList()),
        ).projectInteractionRequests()
        assertEquals(listOf("allow-1"), cleared.map { it.requestId })
    }
}
