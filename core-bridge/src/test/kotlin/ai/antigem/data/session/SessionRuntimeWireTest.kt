package ai.antigem.data.session

import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SessionRuntimeWireTest {
    private fun decode(delta: String): SessionDelta =
        (SessionRuntimeJson.decodeFromString(
            WsServerFrame.serializer(),
            """{"type":"delta","event":{"key":{"profile":"work","provider":"codex","conversationId":"fixture"},"bridgeEpoch":2,"revision":3,"tsMs":11,"delta":$delta}}"""
        ) as WsServerFrame.Delta).event.delta

    @Test fun decodesRustDeltaDiscriminatorAndPreservesNestedNames() {
        val changed = decode(
            """{"kind":"runStateChanged","run_state":{"phase":"running","activeTurnId":"t1"}}"""
        ) as SessionDelta.RunStateChanged
        assertEquals(RunPhase.RUNNING, changed.runState.phase)
        assertEquals("t1", changed.runState.activeTurnId)
        val added = decode(
            """{"kind":"approvalAdded","approval":{"requestId":"r1","kind":"item/tool/requestUserInput","title":"Choose","payload":{"native_key":"value"}}}"""
        ) as SessionDelta.ApprovalAdded
        assertEquals("value", added.approval.payload.jsonObject.getValue("native_key").jsonPrimitive.content)
        assertEquals(
            SessionDelta.ApprovalResolved("r1"),
            decode("""{"kind":"approvalResolved","request_id":"r1"}""")
        )
    }

    @Test fun decodesRustOptionalFieldsWithoutRequiringNulls() {
        assertEquals(
            SessionDelta.MessageAppend("m1", "assistant", null, "text"),
            decode("""{"kind":"messageAppend","message_id":"m1","role":"assistant","delta":"text"}""")
        )
        assertEquals(
            SessionDelta.MessageAppend("m1", "assistant", null, "text"),
            decode("""{"kind":"messageAppend","message_id":"m1","role":"assistant","turn_id":null,"delta":"text"}""")
        )
        assertNull((decode("""{"kind":"messageFinish","message_id":"m1"}""") as SessionDelta.MessageFinish).finalText)
    }

    @Test fun decodesRustPongTimestamp() {
        val pong = SessionRuntimeJson.decodeFromString(WsServerFrame.serializer(), """{"type":"pong","ts_ms":42}""")
        assertEquals(WsServerFrame.Pong(42), pong)
    }
}

