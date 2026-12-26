package ai.antigem.data.session

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ScopedApprovalIdentityTest {
    @Test fun sameNativeIdMayNotCarryApprovalIdentityAcrossHostBindings() {
        val old = ApprovalItem("step:2", "permission", "approve")
        val first = SessionSnapshot(SessionKey("a", ProviderId.AGY, "thread"), bridgeEpoch = 1,
            pendingApprovals = listOf(old), canonicalMeta = SessionCanonicalMeta(runtimeId = "guest-1"))
        val next = first.copy(canonicalMeta = first.canonicalMeta.copy(runtimeId = "guest-2"))
        assertFalse(first.sameInteractionScope(next))
        val projected = next.withInteractionIdentities(first.pendingApprovals, false)
        assertEquals(old, projected.pendingApprovals.single())
        assertNotSame(old, projected.pendingApprovals.single())
        assertFalse(first.sameInteractionScope(first.copy(bridgeEpoch = 2)))
        assertFalse(first.sameInteractionScope(first.copy(key = first.key.copy(profile = "b"))))
        assertFalse(first.sameInteractionScope(first.copy(key = first.key.copy(provider = ProviderId.PASEO))))
    }

    @Test fun unrelatedRequestDoesNotDiscardPublishedReceiptIdentity() {
        val known = ApprovalItem("r1", "permission", "approve")
        val newer = ApprovalItem("r2", "question", "answer")
        val first = SessionSnapshot(SessionKey("a", ProviderId.ACP, "thread"), bridgeEpoch = 1,
            pendingApprovals = listOf(known))
        val next = first.copy(revision = 5, pendingApprovals = listOf(known.copy(), newer))
        assertTrue(first.sameInteractionScope(next))
        val projected = next.withInteractionIdentities(first.pendingApprovals, true)
        assertSame(known, projected.pendingApprovals.first())
        assertSame(newer, projected.pendingApprovals.last())
    }

    @Test fun continuedAndExplicitNonblockingAreNeverMadeBlockingByAndroid() {
        val continued = buildJsonObject {
            put("requestId", "q")
            put("title", "continued")
            put("kind", "dsh_question")
        }
        val native = buildJsonObject { put("interactionRequests", JsonArray(listOf(continued))) }
        val snapshot = SessionSnapshot(SessionKey("a", ProviderId.DSH, "thread"), nativeExt = native)
        assertFalse(snapshot.projectInteractionRequests().single().blocksComposer())
        assertFalse(ApprovalItem("q", "question", "optional",
            buildJsonObject { put("presentation", buildJsonObject { put("isBlocking", JsonPrimitive(false)) }) }).blocksComposer())
        assertTrue(ApprovalItem("q", "question", "required").blocksComposer())
    }
}
