package com.agclio.data.agent.team

import com.agclio.data.session.ApprovalItem
import com.agclio.data.session.ProviderId
import com.agclio.data.session.SessionCanonicalMeta
import com.agclio.data.session.SessionKey
import com.agclio.data.session.SessionSnapshot
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DotGroupExecutionTest {
    @Test fun oneRequestCannotSendTwoApprovalAttempts() = runBlocking {
        var calls = 0
        val request = DotGroupNativeRequest(ApprovalItem("approval-1", "tool", "Read file"), ProviderId.CODEX) { _, _ ->
            calls++
            Result.success(JsonPrimitive(true))
        }
        assertTrue(request.respond(JsonPrimitive(true), null).isSuccess)
        assertFalse(request.respond(JsonPrimitive(false), null).isSuccess)
        org.junit.Assert.assertEquals(1, calls)
    }
    @Test fun exactNativeMemberAndGenerationAreRequired() {
        val owner = TeamNativeOwner("private", "codex", "member-a", "ubuntu", generation = "7")
        val snapshot = SessionSnapshot(
            key = SessionKey("private", ProviderId.CODEX, "member-a"),
            bridgeEpoch = 2,
            canonicalMeta = SessionCanonicalMeta(runtimeId = "ubuntu"),
            nativeExt = buildJsonObject {
                put("codexOwner", buildJsonObject { put("runtimeId", "ubuntu"); put("generation", 7) })
            },
        )
        assertTrue(owner.dotSnapshotBelongs(snapshot))
        assertFalse(owner.dotSnapshotBelongs(snapshot.copy(key = snapshot.key.copy(conversationId = "member-b"))))
        assertFalse(owner.dotSnapshotBelongs(snapshot.copy(key = snapshot.key.copy(profile = "other"))))
        assertFalse(owner.dotSnapshotBelongs(snapshot.copy(canonicalMeta = snapshot.canonicalMeta.copy(runtimeId = "debian"))))
        assertFalse(owner.copy(generation = "8").dotSnapshotBelongs(snapshot))
        assertFalse(owner.dotSnapshotBelongs(snapshot.copy(bridgeEpoch = 0)))
    }

    @Test fun acpApprovalUsesExecutionIdentityNotProviderName() {
        val owner = TeamNativeOwner("private", "acp", "member-a", "ubuntu", executionId = "acp-1")
        val snapshot = SessionSnapshot(
            key = SessionKey("private", ProviderId.ACP, "member-a"),
            bridgeEpoch = 2,
            nativeExt = buildJsonObject {
                put("runtimeId", "ubuntu"); put("executionId", "acp-1")
            },
        )
        assertTrue(owner.dotSnapshotBelongs(snapshot))
        assertFalse(owner.copy(executionId = "acp-2").dotSnapshotBelongs(snapshot))
        assertFalse(owner.copy(runtimeId = "debian").dotSnapshotBelongs(snapshot))
    }
}
