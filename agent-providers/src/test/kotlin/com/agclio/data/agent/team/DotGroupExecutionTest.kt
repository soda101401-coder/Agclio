package com.agclio.data.agent.team

import com.agclio.data.session.ApprovalItem
import com.agclio.data.session.ProviderId
import com.agclio.data.session.SessionCanonicalMeta
import com.agclio.data.session.SessionKey
import com.agclio.data.session.SessionSnapshot
import com.agclio.data.session.SessionMessage
import com.agclio.data.session.ToolRecord
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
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

    @Test fun withdrawnRequestCannotAnswerAReusedIdAndFreshOwnerIsRechecked() = runBlocking {
        val owner = TeamNativeOwner("private", "codex", "member-a", "ubuntu", generation = "7")
        val request = ApprovalItem("same-id", "tool", "Run command")
        val initial = SessionSnapshot(
            key = SessionKey("private", ProviderId.CODEX, "member-a"), bridgeEpoch = 2, revision = 1,
            nativeExt = buildJsonObject {
                put("codexOwner", buildJsonObject { put("runtimeId", "ubuntu"); put("generation", 7) })
            },
        )
        var confirmed = initial
        var writes = 0
        var reads = 0
        val updates = mutableListOf<DotGroupExecutionUpdate>()
        val projection = DotExecutionProjection(owner, initial, { true }, { updates += it },
            confirm = { reads++; Result.success(confirmed) },
            respond = { _, _, _, canDispatch ->
                assertTrue(canDispatch())
                writes++
                Result.success(JsonPrimitive(true))
            },
        )
        projection.accept(initial.copy(revision = 2, pendingApprovals = listOf(request)))
        val old = updates.last().requests.single()
        projection.accept(initial.copy(revision = 3))
        projection.accept(initial.copy(revision = 4, pendingApprovals = listOf(request)))
        val current = updates.last().requests.single()
        assertFalse(old === current)
        assertFalse(old.respond(JsonPrimitive(true), null).isSuccess)
        assertEquals(0, reads)

        confirmed = initial.copy(bridgeEpoch = 3, revision = 5, pendingApprovals = listOf(request))
        assertFalse(current.respond(JsonPrimitive(true), null).isSuccess)
        assertEquals(1, reads)
        assertEquals(0, writes)
        projection.revoke()
        projection.accept(initial.copy(revision = 6, pendingApprovals = listOf(request)))
        confirmed = initial.copy(revision = 6, pendingApprovals = listOf(request))
        assertTrue(updates.last().requests.single().respond(JsonPrimitive(true), null).isSuccess)
        assertEquals(2, reads)
        assertEquals(1, writes)
    }

    @Test fun disconnectedAndStaleFramesCannotPublishRequestsButTerminalToolsRemain() = runBlocking {
        val owner = TeamNativeOwner("private", "agy", "member-a", "ubuntu", generation = "7")
        val request = ApprovalItem("a", "tool", "Read file")
        val initial = SessionSnapshot(
            key = SessionKey("private", ProviderId.AGY, "member-a"), bridgeEpoch = 2, revision = 1,
            nativeExt = buildJsonObject {
                put("agyHub", buildJsonObject { put("runtimeId", "ubuntu"); put("generation", 7) })
            },
        )
        val updates = mutableListOf<DotGroupExecutionUpdate>()
        val projection = DotExecutionProjection(owner, initial, { true }, { updates += it },
            confirm = { error("No read without a current publication") },
            respond = { _, _, _, _ -> error("No dispatch without a current publication") },
        )
        var connected = true
        projection.accept(initial.copy(revision = 4, pendingApprovals = listOf(request))) { connected }
        val removed = updates.last().requests.single()
        connected = false
        assertFalse(removed.respond(JsonPrimitive(true), null).isSuccess)
        projection.revoke()
        projection.accept(initial.copy(revision = 3, pendingApprovals = listOf(request)))
        assertTrue(updates.last().requests.isEmpty())
        val tool = ToolRecord("final", "shell", "last tool", "COMPLETED")
        projection.accept(initial.copy(revision = 5, pendingApprovals = listOf(request),
            messages = listOf(SessionMessage("assistant", "assistant", "done", toolCalls = listOf(tool)))),
            connected = { false })
        projection.revoke()
        assertEquals(listOf(tool), updates.last().tools)
        assertTrue(updates.last().requests.isEmpty())
    }
}
