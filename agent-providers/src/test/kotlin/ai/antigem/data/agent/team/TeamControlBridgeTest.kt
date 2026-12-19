package ai.antigem.data.agent.team

import ai.antigem.domain.model.AgentKind
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TeamControlBridgeTest {

    private class RecordingControlBridge(private val active: Boolean = false) : TeamControlBridge {
        override fun isActive(): Boolean = active

        val events = mutableListOf<String>()

        override fun mirrorUpsertNode(node: TeamSessionNode) {
            events += "upsert:${node.sessionId}:${node.status.toControlPlaneStatus()}"
        }

        override fun mirrorNodePhase(
            sessionId: String,
            status: TeamSessionStatus,
            summary: String?,
            triggeredBy: String?,
        ) {
            events += "phase:$sessionId:${status.toControlPlaneStatus()}"
        }

        override fun mirrorTurnFinished(
            sessionId: String,
            status: TeamSessionStatus,
            summary: String,
        ) {
            events += "finished:$sessionId:${status.toControlPlaneStatus()}:$summary"
        }

        override fun mirrorCloseRoot(rootSessionId: String) {
            events += "close_root:$rootSessionId"
        }

        override fun mirrorDeliveredMessage(
            recipientSessionId: String,
            senderSessionId: String,
            mode: TeamDeliveryMode,
            body: String,
            sourceTurn: Int?,
        ) {
            events += "msg:$senderSessionId->$recipientSessionId:${mode.name}"
        }
    }

    @Test
    fun statusMappingRoundTripsAndPreservesLegacyEnums() {
        assertEquals("INTERRUPTED", TeamSessionStatus.UNCONFIRMED.toControlPlaneStatus())
        assertEquals("FAILED", TeamSessionStatus.REJECTED.toControlPlaneStatus())
        assertEquals("RUNNING", TeamSessionStatus.RUNNING.toControlPlaneStatus())
        assertEquals("CANCEL_REQUESTED", TeamSessionStatus.CANCEL_REQUESTED.toControlPlaneStatus())

        assertEquals(TeamSessionStatus.UNCONFIRMED, parseControlPlaneStatus("INTERRUPTED"))
        assertEquals(TeamSessionStatus.COMPLETED, parseControlPlaneStatus("COMPLETED"))
        assertEquals(TeamSessionStatus.WAITING_APPROVAL, parseControlPlaneStatus("WAITING_APPROVAL"))
        assertEquals(TeamSessionStatus.UNCONFIRMED, parseControlPlaneStatus("UNKNOWN_FUTURE_STATUS"))
    }

    @Test
    fun parseControlHealthPreservesPreviousCursorWhenBusy() {
        val initial = parseControlHealth(
            buildJsonObject {
                put(
                    "health",
                    buildJsonObject {
                        put("ready", true)
                        put("epoch", "tc-100-1")
                        put("seq", 14L)
                        put("total_nodes", 3)
                        put("active_nodes", 2)
                        put("queued_messages", 1)
                        put("held_messages", 0)
                        put("recovery", buildJsonObject { put("recovered_nodes", 1) })
                    },
                )
            },
        )
        assertNotNull(initial)
        assertEquals("tc-100-1", initial!!.epoch)
        assertEquals(14L, initial.seq)
        assertEquals(2, initial.activeNodes)
        assertEquals(1, initial.recovery.recoveredNodes)

        val busy = parseControlHealth(
            buildJsonObject {
                put(
                    "health",
                    buildJsonObject {
                        put("ready", true)
                        put("busy", true)
                    },
                )
            },
            previous = initial,
        )
        assertNotNull(busy)
        assertTrue(busy!!.busy)
        assertEquals("tc-100-1", busy.epoch)
        assertEquals(14L, busy.seq)
        assertEquals(2, busy.activeNodes)
    }

    @Test
    fun parseControlSnapshotExtractsInterruptedChildNodes() {
        val payload = buildJsonObject {
            put("ok", true)
            put("epoch", "tc-200-2")
            put("seq", 9L)
            put(
                "nodes",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("session_id", "child-99")
                            put("root_session_id", "root-1")
                            put("parent_session_id", "root-1")
                            put("depth", 1)
                            put("profile_id", "claude:sonnet")
                            put("agent_kind", "CLAUDE")
                            put("model_id", "sonnet")
                            put("title", "Auditor")
                            put("status", "INTERRUPTED")
                            put("turn_count", 2)
                            put("read_only", true)
                            put("binding_epoch", "b-1")
                            put("last_summary", "Interrupted by bridge restart")
                            put("created_at_ms", 1000L)
                            put("updated_at_ms", 2000L)
                        },
                    )
                },
            )
            put("recovery", buildJsonObject { put("recovered_nodes", 1) })
        }

        val snap = parseControlSnapshot(payload)
        assertNotNull(snap)
        assertEquals("tc-200-2", snap!!.epoch)
        assertEquals(9L, snap.seq)
        assertEquals(1, snap.nodes.size)
        val node = snap.nodes.single()
        assertEquals("child-99", node.sessionId)
        assertEquals(AgentKind.CLAUDE, node.agentKind)
        assertEquals(TeamSessionStatus.UNCONFIRMED, node.status)
        assertTrue(node.isInterrupted)
        assertEquals(1, snap.recovery.recoveredNodes)
    }

    @Test
    fun orchestratorMirrorsLifecycleInOrderToControlPlane() = runBlocking {
        val bridge = RecordingControlBridge()
        val profile = TeamMemberProfile(
            id = "claude:@openrouter/gemma-4",
            displayName = "Gemma 4 · OpenRouter",
            agentKind = AgentKind.CLAUDE,
            modelId = "@openrouter/gemma-4",
        )
        val directory = object : TeamProfileDirectory {
            override suspend fun listProfiles(providerFilter: AgentKind?): List<TeamMemberProfile> = listOf(profile)
        }
        val driver = object : TeamSessionDriver {
            override suspend fun spawnChild(request: TeamChildSpawnRequest): TeamSpawnedSession =
                TeamSpawnedSession(sessionId = "child-1", initialStatus = TeamSessionStatus.PENDING)

            override suspend fun deliverMessage(sessionId: String, message: String, mode: TeamDeliveryMode): Boolean = true
            override suspend fun cancelSession(sessionId: String, reason: String?): Boolean = true
        }
        val orchestrator = TeamOrchestrator(
            directory = directory,
            driver = driver,
            controlPlane = bridge,
        )

        orchestrator.registerRootSession("root-1", AgentKind.CODEX, "gpt-5", title = "Main")
        val createResult = orchestrator.handleMcpToolCall(
            callerSessionId = "root-1",
            toolName = TeamOrchestrator.TOOL_CREATE_CHILD_AGENT,
            arguments = buildJsonObject {
                put("profile_id", profile.id)
                put("prompt", "Audit auth flow")
            },
        )
        assertTrue(createResult.ok)

        orchestrator.markChildRunning("child-1")
        val sendResult = orchestrator.handleMcpToolCall(
            callerSessionId = "root-1",
            toolName = TeamOrchestrator.TOOL_SEND_TO_AGENT,
            arguments = buildJsonObject {
                put("target_session_id", "child-1")
                put("message", "Also check refresh tokens")
                put("mode", "steer")
            },
        )
        assertTrue(sendResult.ok)

        orchestrator.onChildTurnFinished("child-1", TeamSessionStatus.COMPLETED, "All checks passed")
        orchestrator.closeRoot("root-1", includeChildren = true)

        assertEquals(
            listOf(
                "upsert:root-1:RUNNING",
                "upsert:child-1:PENDING",
                "phase:child-1:RUNNING",
                "msg:root-1->child-1:STEER",
                "finished:child-1:COMPLETED:All checks passed",
                "close_root:root-1",
            ),
            bridge.events,
        )
        assertFalse(orchestrator.hasActiveDescendants("root-1"))
    }

    @Test
    fun parseControlMailboxMessageReadsSubscriptionWakeup() {
        val payload = buildJsonObject {
            put("ok", true)
            put(
                "message",
                buildJsonObject {
                    put("message_id", "msg-42")
                    put("recipient_session_id", "root-1")
                    put("sender_session_id", "team-control-batch")
                    put("effective_mode", "QUEUE")
                    put("body", "[Team Child Update] done")
                    put("from_subscription", true)
                },
            )
        }
        val msg = parseControlMailboxMessage(payload)
        assertNotNull(msg)
        assertEquals("msg-42", msg!!.messageId)
        assertEquals("root-1", msg.recipientSessionId)
        assertEquals(TeamDeliveryMode.QUEUE, msg.effectiveMode)
        assertTrue(msg.fromSubscription)
        assertEquals("[Team Child Update] done", msg.body)
    }

    @Test
    fun activeControlPlaneDelegatesWakeupAndSkipsUnkeyedJournalWrite() = runBlocking {
        val tempDir = java.nio.file.Files.createTempDirectory("team-ssot-test").toFile()
        try {
            val journal = TeamAttemptJournal(tempDir)
            val bridge = RecordingControlBridge(active = true)
            val profile = TeamMemberProfile(
                id = "codex:gpt-5",
                displayName = "Codex",
                agentKind = AgentKind.CODEX,
                modelId = "gpt-5",
            )
            val deliveredResults = mutableListOf<Pair<String, String>>()
            val driver = object : TeamSessionDriver {
                override suspend fun spawnChild(request: TeamChildSpawnRequest): TeamSpawnedSession =
                    TeamSpawnedSession(sessionId = "child-1", initialStatus = TeamSessionStatus.RUNNING)

                override suspend fun deliverMessage(sessionId: String, message: String, mode: TeamDeliveryMode): Boolean = true
                override suspend fun deliverResult(sessionId: String, message: String, bindingEpoch: String?): Boolean {
                    deliveredResults += sessionId to message
                    return true
                }

                override suspend fun cancelSession(sessionId: String, reason: String?): Boolean = true
            }
            val orchestrator = TeamOrchestrator(
                directory = object : TeamProfileDirectory {
                    override suspend fun listProfiles(providerFilter: AgentKind?): List<TeamMemberProfile> = listOf(profile)
                },
                driver = driver,
                journal = journal,
                controlPlane = bridge,
            )

            orchestrator.registerRootSession(
                sessionId = "root-1",
                agentKind = AgentKind.CLAUDE,
                modelId = "sonnet",
                title = "Main",
                bindingEpoch = "ep-1",
                receiptScope = "scope-1",
            )
            val created = orchestrator.handleMcpToolCall(
                callerSessionId = "root-1",
                toolName = TeamOrchestrator.TOOL_CREATE_CHILD_AGENT,
                arguments = buildJsonObject {
                    put("profile_id", profile.id)
                    put("prompt", "Run tests")
                },
            )
            assertTrue(created.ok)
            // Unkeyed dispatch must not dual-write to team-attempts.json when Rust control plane is active.
            assertTrue(journal.read("scope-1").isEmpty())

            // Child finishes -> Rust receives turn_finished, Kotlin skips direct deliverResult.
            orchestrator.onChildTurnFinished("child-1", TeamSessionStatus.COMPLETED, "All green")
            assertTrue(deliveredResults.isEmpty())
            assertTrue(bridge.events.contains("finished:child-1:COMPLETED:All green"))

            // When Rust flushes wakeup_batch_flushed, deliverCoalescedWakeup delivers once and marks child QUEUED.
            val delivered = orchestrator.deliverCoalescedWakeup("root-1", "[Coalesced] child-1 done")
            assertTrue(delivered)
            assertEquals(1, deliveredResults.size)
            assertEquals("root-1", deliveredResults.single().first)
            val childNode = orchestrator.sessions.value.first { it.sessionId == "child-1" }
            assertEquals(TeamResultDelivery.QUEUED, childNode.attempt?.delivery)
            assertTrue(journal.read("scope-1").isEmpty())
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
