package ai.antigem.data.session

import java.io.File
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Cross-language golden wire contract test.
 * Reads canonical Rust-validated JSON fixtures from native/local-bridge/fixtures/session_runtime_v2
 * and deserializes them with ignoreUnknownKeys = false so any field casing or discriminator drift
 * fails immediately in CI.
 */
class SessionRuntimeGoldenContractTest {
    @OptIn(ExperimentalSerializationApi::class)
    private val strictJson = Json {
        ignoreUnknownKeys = false
        explicitNulls = false
        encodeDefaults = true
        isLenient = false
    }

    private fun fixtureFile(name: String): File {
        val candidates = listOf(
            File("../native/local-bridge/fixtures/session_runtime_v2/$name"),
            File("native/local-bridge/fixtures/session_runtime_v2/$name"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Golden fixture not found: $name (checked ${candidates.map { it.absolutePath }})")
    }

    @Test
    fun decodesAllGoldenWsServerFramesStrictly() {
        val snapshotFrame = strictJson.decodeFromString(
            WsServerFrame.serializer(),
            fixtureFile("ws_snapshot.json").readText(),
        ) as WsServerFrame.Snapshot
        assertEquals(ProviderId.CODEX, snapshotFrame.snapshot.key.provider)
        assertEquals(1, snapshotFrame.snapshot.slashCommands.size)
        assertEquals("review", snapshotFrame.snapshot.slashCommands.first().name)
        assertEquals("file", snapshotFrame.snapshot.slashCommands.first().argumentHint)
        assertEquals(1, snapshotFrame.snapshot.plans.size)
        assertEquals("plan-1", snapshotFrame.snapshot.plans.first().planId)
        assertEquals(2, snapshotFrame.snapshot.plans.first().entries.size)
        assertEquals("in_progress", snapshotFrame.snapshot.plans.first().entries[1].status)
        val approval = snapshotFrame.snapshot.pendingApprovals.single()
        assertEquals("git status", approval.preview)
        assertEquals(listOf("accept", "acceptForSession", "decline"), approval.options.map { it.id })
        val mappedApproval = approval.toAgentApproval()
        assertEquals("git status", mappedApproval.preview)
        assertEquals("decline", mappedApproval.denyId)
        assertEquals(3, mappedApproval.choices.size)
        assertEquals(2, snapshotFrame.snapshot.configOptions.size)
        val fastOpt = snapshotFrame.snapshot.configOptions[1]
        assertEquals("boolean", fastOpt.controlType)
        assertEquals("Prioritize lower latency", fastOpt.description)
        val fastControl = fastOpt.toAgentControl()
        assertEquals(ai.antigem.data.agent.AgentControlType.TOGGLE, fastControl.type)
        assertEquals("true", fastControl.selectedId)
        assertEquals(listOf("false", "true"), fastControl.choices.map { it.id })

        val resyncFrame = strictJson.decodeFromString(
            WsServerFrame.serializer(),
            fixtureFile("ws_resync.json").readText(),
        ) as WsServerFrame.Resync
        assertEquals("lagged", resyncFrame.reason)

        val errorFrame = strictJson.decodeFromString(
            WsServerFrame.serializer(),
            fixtureFile("ws_error.json").readText(),
        ) as WsServerFrame.Error
        assertEquals("session closed", errorFrame.message)

        val pongFrame = strictJson.decodeFromString(
            WsServerFrame.serializer(),
            fixtureFile("ws_pong.json").readText(),
        ) as WsServerFrame.Pong
        assertEquals(1735000000999L, pongFrame.tsMs)
    }

    @Test
    fun decodesAll17GoldenSessionDeltaVariantsStrictly() {
        val frames = strictJson.decodeFromString(
            ListSerializer(WsServerFrame.serializer()),
            fixtureFile("ws_deltas.json").readText(),
        )
        assertEquals(18, frames.size)
        val deltas = frames.map { (it as WsServerFrame.Delta).event.delta }
        assertTrue(deltas.any { it is SessionDelta.MessageUpsert })
        assertTrue(deltas.any { it is SessionDelta.MessageAppend })
        assertTrue(deltas.any { it is SessionDelta.MessageFinish })
        assertTrue(deltas.any { it is SessionDelta.ThoughtAppend })
        assertTrue(deltas.any { it is SessionDelta.ToolRecordUpsert })
        assertTrue(deltas.any { it is SessionDelta.ToolOutputAppend })
        assertTrue(deltas.any { it is SessionDelta.RunStateChanged })
        assertTrue(deltas.any { it is SessionDelta.ApprovalAdded })
        assertTrue(deltas.any { it is SessionDelta.ApprovalResolved })
        assertTrue(deltas.any { it is SessionDelta.ContextUpdated })
        assertTrue(deltas.any { it is SessionDelta.UsageUpdated })
        assertTrue(deltas.any { it is SessionDelta.ConfigUpdated })
        assertTrue(deltas.any { it is SessionDelta.SlashCommandsUpdated })
        assertTrue(deltas.any { it is SessionDelta.PlanUpdated })
        assertTrue(deltas.any { it is SessionDelta.CanonicalMetaUpdated })
        assertTrue(deltas.any { it is SessionDelta.PlanRemoved })
        assertTrue(deltas.any { it is SessionDelta.NativeExtPatched })
        assertTrue(deltas.any { it is SessionDelta.SnapshotReplaced })

        var state = SessionSnapshot(key = SessionKey("work", ProviderId.CODEX, "conv-golden-1"))
        for (frame in frames) {
            state = state.applyEnvelope((frame as WsServerFrame.Delta).event)
        }
        assertEquals(17L, state.revision)
        assertEquals(1, state.slashCommands.size)
        assertEquals("review", state.slashCommands.first().name)
        assertEquals(1, state.plans.size)
        assertEquals("plan-1", state.plans.first().planId)
    }

    @Test
    fun decodesGoldenSessionSummaryStrictly() {
        val summary = strictJson.decodeFromString(
            SessionSummary.serializer(),
            fixtureFile("session_summary.json").readText(),
        )
        assertEquals("Golden Contract Session", summary.title)
        assertEquals("/repo", summary.cwd)
        assertEquals(RunPhase.IDLE, summary.phase)
    }

    @Test
    fun decodesGoldenProviderCapabilitiesStrictly() {
        val capabilities = strictJson.decodeFromString(
            ListSerializer(ProviderCapabilities.serializer()),
            fixtureFile("provider_capabilities.json").readText(),
        )
        assertEquals(3, capabilities.size)
        val codex = capabilities.first { it.provider == ProviderId.CODEX }
        assertEquals("app-server", codex.protocol)
        assertEquals("codex_sandbox_and_policy", codex.permissionModel)
        assertTrue(codex.supportsSteer)
        assertTrue(codex.supportsNativeAction("turn/steer"))
        val acp = capabilities.first { it.provider == ProviderId.ACP }
        assertEquals("acp_permission_options", acp.permissionModel)
        assertTrue(!acp.supportsCompact)
    }

    @Test
    fun unknownFutureDeltaDegradesCleanlyAndAdvancesRevision() {
        val raw = """
            {"type":"delta","event":{"key":{"profile":"work","provider":"codex","conversationId":"conv-future"},"bridgeEpoch":3,"revision":9,"tsMs":1735000001234,"delta":{"kind":"futureFeatureAdded","value":42}}}
        """.trimIndent()
        val frame = strictJson.decodeFromString(WsServerFrame.serializer(), raw) as WsServerFrame.Delta
        val unknown = frame.event.delta as SessionDelta.Unknown
        assertEquals("futureFeatureAdded", unknown.kind)

        val initial = SessionSnapshot(
            key = SessionKey("work", ProviderId.CODEX, "conv-future"),
            bridgeEpoch = 3L,
            revision = 8L,
        )
        val next = initial.applyEnvelope(frame.event)
        assertEquals(9L, next.revision)
    }

    @Test
    fun terminalRunStateClearsApprovalsSealsStreamingAndClearsCompacting() {
        val key = SessionKey("work", ProviderId.CODEX, "conv-term")
        val initial = SessionSnapshot(
            key = key,
            bridgeEpoch = 1L,
            revision = 4L,
            messages = listOf(
                SessionMessage(
                    id = "m1",
                    role = "assistant",
                    text = "partial",
                    streaming = true,
                )
            ),
            runState = RunState(phase = RunPhase.WAITING_APPROVAL, activeTurnId = "t1"),
            pendingApprovals = listOf(
                ApprovalItem(requestId = "req-1", kind = "exec", title = "Run")
            ),
            canonicalMeta = SessionCanonicalMeta(compacting = true),
        )
        val next = initial.applyEnvelope(
            SessionEventEnvelope(
                key = key,
                bridgeEpoch = 1L,
                revision = 5L,
                tsMs = 100L,
                delta = SessionDelta.RunStateChanged(
                    RunState(phase = RunPhase.ERROR, activeTurnId = null, error = "upstream closed")
                ),
            )
        )
        assertEquals(5L, next.revision)
        assertTrue(next.pendingApprovals.isEmpty())
        assertTrue(!next.messages.single().streaming)
        assertTrue(!next.canonicalMeta.compacting)
    }
}
