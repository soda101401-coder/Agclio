package com.agclio.data.session

import com.agclio.domain.model.ExecutionState
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AcpSubagentActivityProjectionTest {
    @Test fun nativeUnknownClearsRunningButOmittedMetadataDoesNot() {
        fun row(status: String, state: String?, cancel: Boolean? = null, execution: String? = "exec") =
            SessionSubagent("child", childSessionId = "child", status = status,
                acpActivity = AcpSubagentActivity(execution, state, cancel))
        val running = emptyList<SessionSubagent>().upsertCanonicalSubagent(row("running", "running", true))
        assertTrue(running.single().canCancel)
        val metadata = running.upsertCanonicalSubagent(row("unknown", null).copy(role = "updated"))
        assertEquals("running", metadata.single().status)
        assertTrue(metadata.single().canCancel)
        val unowned = metadata.upsertCanonicalSubagent(row("completed", "idle", false, null))
        assertEquals("running", unowned.single().status)
        val unknown = unowned.upsertCanonicalSubagent(row("unknown", "unknown", false))
        assertEquals(ExecutionState.UNKNOWN, unknown.single().toExecutionState())
        assertFalse(unknown.single().canCancel)
        val revived = unknown.upsertCanonicalSubagent(row("running", "running", true, "new-owner"))
        assertEquals("new-owner", revived.single().acpActivity?.executionId)
        assertEquals(ExecutionState.RUNNING, revived.single().toExecutionState())
        assertEquals(ExecutionState.UNKNOWN, revived.invalidateAcpChildReceipts("other").single().toExecutionState())
        assertEquals(revived, revived.invalidateAcpChildReceipts("new-owner"))
    }

    @Test fun actualSessionReducerClearsOnlyTheReplacedAcpExecution() {
        val key = SessionKey("default", ProviderId.ACP, "parent")
        val child = SessionRuntimeJson.decodeFromString(SessionSubagent.serializer(),
            """{"subagentId":"child","status":"running","acpActivity":{"executionId":"old","state":"running"}}""")
        val snap = SessionSnapshot(key = key, bridgeEpoch = 4, revision = 1,
            nativeExt = buildJsonObject { put("executionId","old") }, subagents = listOf(child))
        val next = snap.applyEnvelope(SessionEventEnvelope(key, bridgeEpoch = 4, revision = 2, tsMs = 10,
            delta = SessionDelta.NativeExtPatched(buildJsonObject { put("executionId","new") })))
        assertEquals("unknown", next.subagents.single().status)
        assertEquals(null, next.subagents.single().acpActivity)
        val codex = snap.copy(key = key.copy(provider = ProviderId.CODEX))
        val unrelated = codex.applyEnvelope(SessionEventEnvelope(codex.key, bridgeEpoch = 4, revision = 2, tsMs = 10,
            delta = SessionDelta.NativeExtPatched(buildJsonObject { put("executionId","new") })))
        assertEquals(child, unrelated.subagents.single())
    }
}
