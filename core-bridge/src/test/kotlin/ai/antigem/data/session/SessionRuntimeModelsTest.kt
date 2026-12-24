package ai.antigem.data.session

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionRuntimeModelsTest {
    private val keyA = SessionKey(profile = "work", provider = ProviderId.CODEX, conversationId = "same-id")
    private val keyB = SessionKey(profile = "personal", provider = ProviderId.CODEX, conversationId = "same-id")

    @Test
    fun ownerProjectionAndNativeEventShareRevision() {
        val base = SessionSnapshot(key = keyA, revision = 5L)
        val canonical = SessionCanonicalMeta(runtimeId = "app:linux:debian", title = "Native title")
        val next = base.applyEnvelope(SessionEventEnvelope(
            key = keyA, revision = 6L, tsMs = 100L,
            delta = SessionDelta.NativeExtPatched(JsonObject(emptyMap())), canonicalMeta = canonical,
        ))
        assertEquals(canonical, next.canonicalMeta)
        assertEquals(6L, next.revision)
        val foreign = next.applyEnvelope(SessionEventEnvelope(
            key = keyB, revision = 7L, tsMs = 101L,
            delta = SessionDelta.NativeExtPatched(JsonObject(emptyMap())), canonicalMeta = SessionCanonicalMeta(),
        ))
        assertEquals(next, foreign)
        val cleared = next.applyEnvelope(SessionEventEnvelope(
            key = keyA, revision = 7L, tsMs = 102L,
            delta = SessionDelta.NativeExtPatched(JsonObject(emptyMap())), canonicalMeta = SessionCanonicalMeta(),
        ))
        assertEquals(null, cleared.canonicalMeta.runtimeId)
    }

    @Test
    fun dropsForeignKeyAndStaleRevisionEnvelopes() {
        val base = SessionSnapshot(key = keyA, revision = 5L)

        // Foreign profile with same conversationId must be ignored.
        val afterForeign = base.applyEnvelope(
            SessionEventEnvelope(
                key = keyB,
                revision = 6L,
                tsMs = 100L,
                delta = SessionDelta.MessageAppend("m1", "assistant", "t1", "leak"),
            )
        )
        assertEquals(base, afterForeign)

        // Stale or duplicate revision must be ignored.
        val afterStale = base.applyEnvelope(
            SessionEventEnvelope(
                key = keyA,
                revision = 5L,
                tsMs = 101L,
                delta = SessionDelta.MessageAppend("m1", "assistant", "t1", "late"),
            )
        )
        assertEquals(base, afterStale)
    }

    @Test
    fun reducesStreamingAppendFinishAndApprovalLifecycle() {
        var state = SessionSnapshot(key = keyA, revision = 0L)
        state = state.applyEnvelope(
            SessionEventEnvelope(
                key = keyA,
                revision = 1L,
                tsMs = 10L,
                delta = SessionDelta.RunStateChanged(RunState(phase = RunPhase.RUNNING, activeTurnId = "t1")),
            )
        )
        state = state.applyEnvelope(
            SessionEventEnvelope(
                key = keyA,
                revision = 2L,
                tsMs = 11L,
                delta = SessionDelta.MessageAppend("m1", "assistant", "t1", "Hello "),
            )
        )
        state = state.applyEnvelope(
            SessionEventEnvelope(
                key = keyA,
                revision = 3L,
                tsMs = 12L,
                delta = SessionDelta.MessageAppend("m1", "assistant", "t1", "Agclio"),
            )
        )
        assertEquals("Hello Agclio", state.messages.single().text)
        assertTrue(state.messages.single().streaming)

        state = state.applyEnvelope(
            SessionEventEnvelope(
                key = keyA,
                revision = 4L,
                tsMs = 13L,
                delta = SessionDelta.ApprovalAdded(
                    ApprovalItem("req-1", "exec", "Run command", buildJsonObject { put("cmd", JsonPrimitive("ls")) })
                ),
            )
        )
        assertEquals(RunPhase.WAITING_APPROVAL, state.runState.phase)
        assertEquals(1, state.pendingApprovals.size)

        state = state.applyEnvelope(
            SessionEventEnvelope(
                key = keyA,
                revision = 5L,
                tsMs = 14L,
                delta = SessionDelta.ApprovalResolved("req-1"),
            )
        )
        assertEquals(RunPhase.RUNNING, state.runState.phase)
        assertTrue(state.pendingApprovals.isEmpty())

        state = state.applyEnvelope(
            SessionEventEnvelope(
                key = keyA,
                revision = 6L,
                tsMs = 15L,
                delta = SessionDelta.MessageFinish("m1"),
            )
        )
        assertFalse(state.messages.single().streaming)
        assertEquals(6L, state.revision)
    }

    @Test
    fun acceptsLowerRevisionWhenBridgeEpochChangesAfterRestart() {
        val beforeRestart = SessionSnapshot(key = keyA, bridgeEpoch = 100L, revision = 42L)
        val afterRestart = beforeRestart.applyEnvelope(
            SessionEventEnvelope(
                key = keyA,
                bridgeEpoch = 200L,
                revision = 1L,
                tsMs = 500L,
                delta = SessionDelta.MessageAppend("m-new", "assistant", "t-new", "fresh"),
            )
        )
        assertEquals(200L, afterRestart.bridgeEpoch)
        assertEquals(1L, afterRestart.revision)
        assertEquals("fresh", afterRestart.messages.single().text)
    }

    @Test
    fun nativeExtPatchStripsNullKeysOnNonObjectAndNestedTargets() {
        val base = SessionSnapshot(key = keyA, revision = 1L, nativeExt = JsonNull)
        val patched = base.applyEnvelope(
            SessionEventEnvelope(
                key = keyA,
                revision = 2L,
                tsMs = 100L,
                delta = SessionDelta.NativeExtPatched(
                    patch = buildJsonObject {
                        put("cost", JsonNull)
                        put("mcpToolProgress", buildJsonObject {
                            put("stale", JsonNull)
                            put("live", buildJsonObject {
                                put("itemId", JsonPrimitive("live"))
                                put("message", JsonPrimitive("Indexing"))
                            })
                        })
                    }
                ),
            )
        )
        val obj = patched.nativeExt as JsonObject
        assertFalse(obj.containsKey("cost"))
        val progress = obj["mcpToolProgress"] as JsonObject
        assertFalse(progress.containsKey("stale"))
        assertTrue(progress.containsKey("live"))
    }
}
