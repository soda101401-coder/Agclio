package com.agclio.data.session

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SnapshotPublicationInputsTest {
    private val base = SessionSnapshot(SessionKey("default",ProviderId.CODEX,"thread"),bridgeEpoch=7,
        nativeExt=buildJsonObject { put("cost",buildJsonObject { put("amount",2) }) })
    @Test fun pureStreamingRevisionKeepsCatalogInputsButOwnerOrNativeConfigDoesNot() {
        val token=base.copy(revision=10,updatedAtMs=1234)
        assertTrue(base.sameCatalogSignatureInputs(token))
        assertFalse(base.sameCatalogSignatureInputs(token.copy(bridgeEpoch=8)))
        assertFalse(base.sameCatalogSignatureInputs(token.copy(key=base.key.copy(conversationId="other"))))
        assertFalse(base.sameCatalogSignatureInputs(token.copy(canonicalMeta=base.canonicalMeta.copy(runtimeId="different"))))
        assertFalse(base.sameCatalogSignatureInputs(token.copy(nativeExt=buildJsonObject { put("modelId","native") })))
    }
    @Test fun unrelatedMetadataDoesNotDecodeInteractionOrAccountingButRealReceiptDoes() {
        val other=base.copy(nativeExt=JsonObject((base.nativeExt as JsonObject)+("unrelated" to JsonPrimitive(true))))
        assertTrue(base.sameNativeInteractionInputs(other))
        assertTrue(base.sameNativeUsageInputs(other))
        val approval=other.copy(nativeExt=JsonObject((other.nativeExt as JsonObject)+("interactionRequests" to JsonArray(listOf(JsonPrimitive("request"))))))
        assertFalse(other.sameNativeInteractionInputs(approval))
        val cost=other.copy(nativeExt=JsonObject((other.nativeExt as JsonObject)+("cost" to JsonPrimitive(3))))
        assertFalse(other.sameNativeUsageInputs(cost))
    }
    @Test fun nativeDeliveryReconciliationRetainsMapAndAllRowsWithoutChanges() {
        val rows=linkedMapOf("a" to 1,"b" to 2)
        var count=0
        assertSame(rows,rows.mapChangedValues { count++; it.value })
        assertEquals(2,count)
        val changed=rows.mapChangedValues { if(it.key=="b") 3 else it.value }
        assertEquals(listOf("a","b"),changed.keys.toList())
        assertEquals(mapOf("a" to 1,"b" to 3),changed)
        assertEquals(mapOf("a" to 1,"b" to 2),rows)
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
