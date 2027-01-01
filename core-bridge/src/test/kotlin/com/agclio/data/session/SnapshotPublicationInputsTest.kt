package com.agclio.data.session

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SnapshotPublicationInputsTest {
    private val base = SessionSnapshot(SessionKey("default", ProviderId.CODEX, "thread"), bridgeEpoch = 7,
        nativeExt = buildJsonObject { put("cost", buildJsonObject { put("amount", 2) }) })
    @Test fun pureStreamingRevisionKeepsCatalogInputsButOwnerOrNativeConfigDoesNot() {
        val token = base.copy(revision = 10, updatedAtMs = 1234)
        assertTrue(base.sameCatalogSignatureInputs(token))
        assertFalse(base.sameCatalogSignatureInputs(token.copy(bridgeEpoch = 8)))
        assertFalse(base.sameCatalogSignatureInputs(token.copy(key = base.key.copy(conversationId = "other"))))
        assertFalse(base.sameCatalogSignatureInputs(token.copy(canonicalMeta = base.canonicalMeta.copy(runtimeId = "different"))))
        assertFalse(base.sameCatalogSignatureInputs(token.copy(nativeExt = buildJsonObject { put("modelId", "native") })))
    }
    @Test fun unrelatedMetadataDoesNotDecodeInteractionOrAccountingButRealReceiptDoes() {
        val other = base.copy(nativeExt = JsonObject((base.nativeExt as JsonObject) + ("unrelated" to JsonPrimitive(true))))
        assertTrue(base.sameNativeInteractionInputs(other))
        assertTrue(base.sameNativeUsageInputs(other))
        val legacyRawApproval = other.copy(nativeExt = JsonObject((other.nativeExt as JsonObject) + ("interactionRequests" to JsonArray(listOf(JsonPrimitive("request"))))))
        assertTrue(other.sameNativeInteractionInputs(legacyRawApproval))
        val cost = other.copy(nativeExt = JsonObject((other.nativeExt as JsonObject) + ("cost" to JsonPrimitive(3))))
        assertFalse(other.sameNativeUsageInputs(cost))
    }
    @Test fun nativeUsageReceiptMintInvalidationAndScopeChangesRepublishWithoutUsageObjectChanges() {
        val scope = base.copy(revision = 3, canonicalMeta = SessionCanonicalMeta(runtimeId = "rt"))
        val receipt = CanonicalUsageProjection(
            version = 1, key = scope.key, bridgeEpoch = scope.bridgeEpoch, revision = 3,
            observedAtMs = 120, pricesComplete = true, runtimeId = "rt",
        )
        val minted = scope.copy(canonicalMeta = scope.canonicalMeta.copy(usageProjection = receipt))
        assertSame(scope.usage, minted.usage)
        assertSame(scope.nativeExt, minted.nativeExt)
        assertFalse(scope.sameNativeUsageInputs(minted))

        val ordinary = minted.copy(revision = 4, messages = listOf(SessionMessage("stream", "assistant", "live")))
        assertTrue(minted.sameNativeUsageInputs(ordinary))
        val invalidated = ordinary.copy(canonicalMeta = ordinary.canonicalMeta.copy(usageProjection = null))
        assertFalse(ordinary.sameNativeUsageInputs(invalidated))
        assertFalse(ordinary.sameNativeUsageInputs(ordinary.copy(
            canonicalMeta = ordinary.canonicalMeta.copy(runtimeId = "other")
        )))
        assertFalse(ordinary.sameNativeUsageInputs(ordinary.copy(bridgeEpoch = 8)))
        assertFalse(ordinary.sameNativeUsageInputs(ordinary.copy(key = ordinary.key.copy(conversationId = "other"))))

        val future = ordinary.copy(canonicalMeta = ordinary.canonicalMeta.copy(
            usageProjection = receipt.copy(revision = 5, observedAtMs = 140)
        ))
        assertFalse(ordinary.sameNativeUsageInputs(future))
        assertFalse(future.sameNativeUsageInputs(future.copy(revision = 5)))
        val current = future.copy(revision = 5)
        assertTrue(current.sameNativeUsageInputs(current.copy(revision = 6)))
    }
    @Test fun nativeDeliveryReconciliationRetainsMapAndAllRowsWithoutChanges() {
        val rows = linkedMapOf("a" to 1, "b" to 2)
        var count = 0
        assertSame(rows, rows.mapChangedValues { count++; it.value })
        assertEquals(2, count)
        val changed = rows.mapChangedValues { if (it.key == "b") 3 else it.value }
        assertEquals(listOf("a", "b"), changed.keys.toList())
        assertEquals(mapOf("a" to 1, "b" to 3), changed)
        assertEquals(mapOf("a" to 1, "b" to 2), rows)
    }
    @Test fun canonicalNonBlockingInteractionsDriveSameNativeInteractionInputs() {
        val a = base.copy(canonicalMeta = SessionCanonicalMeta(nonBlockingInteractions = emptyList()))
        val b = base.copy(
            canonicalMeta = SessionCanonicalMeta(nonBlockingInteractions = emptyList()),
            nativeExt = buildJsonObject { put("interactionRequests", JsonArray(listOf(JsonPrimitive("stale")))) },
        )
        assertTrue(a.sameNativeInteractionInputs(b))
        val c = base.copy(
            canonicalMeta = SessionCanonicalMeta(
                nonBlockingInteractions = listOf(ApprovalItem("req-1", "elicitation", "Input")),
            ),
        )
        assertFalse(a.sameNativeInteractionInputs(c))
    }
}
