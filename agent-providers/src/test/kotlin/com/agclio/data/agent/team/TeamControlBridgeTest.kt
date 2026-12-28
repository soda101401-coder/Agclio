package com.agclio.data.agent.team

import com.agclio.data.local.TeamControlDeliveryMode
import com.agclio.data.local.TeamControlNodeStatus
import com.agclio.domain.model.AgentKind
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TeamControlBridgeTest {

    private class RecordingControlBridge : TeamControlBridge {

        val events = mutableListOf<String>()
        var rejectObservations = false
        private val callers = mutableMapOf<String, String>()
        private val parents = mutableMapOf<String, String>()
        private val rows = mutableMapOf<String, org.json.JSONObject>()

        override suspend fun subagentSchedule(body: org.json.JSONObject) = schedulerReceipt(body)

        override suspend fun admission(body: org.json.JSONObject): org.json.JSONObject? {
            return when (body.getString("action")) {
                "register_root" -> {
                    val node = body.getJSONObject("node")
                    events += "register_root:${node.getString("session_id")}"
                    rows[node.getString("session_id")] = node.put("native_owner", body.getJSONObject("owner"))
                    org.json.JSONObject().put("ok", true).put("node", node)
                }
                "reserve" -> {
                    callers[body.getString("attempt_id")] = body.getString("caller")
                    events += "reserve:${body.getString("profile_id")}"
                    org.json.JSONObject().put("replayed", false)
                }
                "commit" -> {
                    val owner = body.getJSONObject("owner")
                    val sid = owner.getString("conversationId")
                    val attemptId = body.getString("attempt_id")
                    val caller = callers.getValue(attemptId)
                    parents[sid] = caller
                    val root = generateSequence(sid) { parents[it] }.last()
                    events += "commit:$sid"
                    val row = org.json.JSONObject().put("session_id", sid)
                        .put("root_session_id", root).put("parent_session_id", caller)
                        .put("binding_epoch", body.getString("epoch")).put("native_owner", owner)
                        .put("status", "PENDING")
                    rows[sid] = row
                    org.json.JSONObject().put("node", row)
                        .put("attempt", org.json.JSONObject().put("attemptId", attemptId).put("state", "prepared"))
                }
                "refuse" -> {
                    events += "refuse:${body.getString("attempt_id")}"
                    org.json.JSONObject().put("ok", true)
                }
                "enqueue_send" -> {
                    events += "msg:${body.getString("caller")}->${body.getString("target")}:${body.getString("mode")}"
                    org.json.JSONObject().put("ok", true)
                }
                "resolve_cancel" -> {
                    val target = body.getString("target")
                    events += "resolve_cancel:$target"
                    org.json.JSONObject().put("sessionIds", org.json.JSONArray().put(target))
                }
                else -> null
            }
        }

        override suspend fun observeNodePhase(
            sessionId: String,
            status: TeamSessionStatus,
            summary: String?,
            triggeredBy: String?,
        ): com.agclio.data.local.TeamControlNode? {
            if (rejectObservations) return null
            events += "phase:$sessionId:${status.toControlNodeStatus().name}"
            return rows[sessionId]?.let {
                com.agclio.data.local.TeamControlNode.fromJson(it.put("status", status.toControlNodeStatus().name).put("last_summary", summary))
            }
        }

        override suspend fun observeTurnFinished(
            sessionId: String,
            status: TeamSessionStatus,
            summary: String,
        ): com.agclio.data.local.TeamControlNode? {
            if (rejectObservations) return null
            events += "finished:$sessionId:${status.toControlNodeStatus().name}:$summary"
            return rows[sessionId]?.let {
                com.agclio.data.local.TeamControlNode.fromJson(it.put("status", status.toControlNodeStatus().name).put("last_summary", summary))
            }
        }
    }

    @Test
    fun statusAndCapabilityMappingRoundTripsCleanly() {
        assertEquals(TeamControlNodeStatus.INTERRUPTED, TeamSessionStatus.UNCONFIRMED.toControlNodeStatus())
        assertEquals(TeamControlNodeStatus.FAILED, TeamSessionStatus.REJECTED.toControlNodeStatus())
        assertEquals(TeamControlNodeStatus.RUNNING, TeamSessionStatus.RUNNING.toControlNodeStatus())
        assertEquals(TeamControlNodeStatus.CANCEL_REQUESTED, TeamSessionStatus.CANCEL_REQUESTED.toControlNodeStatus())

        assertEquals(TeamSessionStatus.UNCONFIRMED, TeamControlNodeStatus.INTERRUPTED.toSessionStatus())
        assertEquals(TeamSessionStatus.COMPLETED, TeamControlNodeStatus.COMPLETED.toSessionStatus())
        assertEquals(TeamSessionStatus.WAITING_APPROVAL, TeamControlNodeStatus.WAITING_APPROVAL.toSessionStatus())
        assertEquals(TeamControlDeliveryMode.STEER, TeamDeliveryMode.STEER.toControlDeliveryMode())
        assertEquals(TeamControlDeliveryMode.INTERRUPT, TeamDeliveryMode.INTERRUPT.toControlDeliveryMode())

        val caps = TeamProviderCapabilities(
            supportsReadOnly = true,
            supportsWorktree = false,
            supportsSteer = true,
            supportsQueue = true,
            supportsInterrupt = false,
            supportsMultiHop = true,
        ).toControlCapabilities()
        assertTrue(caps.readOnly)
        assertFalse(caps.worktree)
        assertTrue(caps.steer)
        assertFalse(caps.interrupt)
        assertTrue(caps.multiHop)
    }

    @Test
    fun orchestratorReceivesAuthoritativeLifecycleInOrder() = runBlocking {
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
        val childOwner = TeamNativeOwner("profile", "claude", "child-1", "rt-1")
        val driver = object : TeamSessionDriver {
            override suspend fun spawnChild(request: TeamChildSpawnRequest): TeamSpawnedSession =
                TeamSpawnedSession(
                    sessionId = "child-1",
                    initialStatus = TeamSessionStatus.PENDING,
                    nativeOwner = childOwner,
                )

            override suspend fun deliverMessage(sessionId: String, message: String, mode: TeamDeliveryMode): Boolean = true
            override suspend fun cancelSession(sessionId: String, reason: String?): Boolean = true
        }
        val orchestrator = TeamOrchestrator(
            directory = directory,
            driver = driver,
            controlPlane = bridge,
        )

        orchestrator.registerRootSession(
            sessionId = "root-1",
            agentKind = AgentKind.CODEX,
            modelId = "gpt-5",
            title = "Main",
            receiptScope = "scope-1",
            bindingEpoch = "ep-1",
            nativeOwner = TeamNativeOwner("profile", "codex", "root-1", "rt-1"),
        )
        val createResult = orchestrator.handleMcpToolCall(
            callerSessionId = "root-1",
            toolName = TeamOrchestrator.TOOL_CREATE_CHILD_AGENT,
            arguments = buildJsonObject {
                put("profile_id", profile.id)
                put("prompt", "Audit auth flow")
            },
        )
        assertTrue(createResult.ok)

        bridge.rejectObservations = true
        orchestrator.markChildRunning("child-1")
        assertEquals(TeamSessionStatus.PENDING, orchestrator.callbackBindings().single { it.sessionId == "child-1" }.status)
        bridge.rejectObservations = false
        orchestrator.markChildRunning("child-1")
        assertEquals(TeamSessionStatus.RUNNING, orchestrator.callbackBindings().single { it.sessionId == "child-1" }.status)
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
                "register_root:root-1",
                "reserve:${profile.id}",
                "commit:child-1",
                "phase:child-1:RUNNING",
                "msg:root-1->child-1:STEER",
                "finished:child-1:COMPLETED:All checks passed",
            ),
            bridge.events,
        )
        assertFalse(orchestrator.hasActiveDescendants("root-1"))
    }

    @Test
    fun activeControlPlaneDelegatesWakeupCoalescing() = runBlocking {
        val bridge = RecordingControlBridge()
        val profile = TeamMemberProfile(
            id = "codex:gpt-5",
            displayName = "Codex",
            agentKind = AgentKind.CODEX,
            modelId = "gpt-5",
        )
        val deliveredResults = mutableListOf<Pair<String, String>>()
        val driver = object : TeamSessionDriver {
            override suspend fun spawnChild(request: TeamChildSpawnRequest): TeamSpawnedSession =
                TeamSpawnedSession(
                    sessionId = "child-1",
                    initialStatus = TeamSessionStatus.RUNNING,
                    nativeOwner = TeamNativeOwner("profile", "codex", "child-1", "rt-1"),
                )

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
            controlPlane = bridge,
        )

        orchestrator.registerRootSession(
            sessionId = "root-1",
            agentKind = AgentKind.CLAUDE,
            modelId = "sonnet",
            title = "Main",
            bindingEpoch = "ep-1",
            receiptScope = "scope-1",
            nativeOwner = TeamNativeOwner("profile", "claude", "root-1", "rt-1"),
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

        // Child finishes -> Rust receives turn_finished, Kotlin skips direct deliverResult.
        orchestrator.onChildTurnFinished("child-1", TeamSessionStatus.COMPLETED, "All green")
        assertTrue(deliveredResults.isEmpty())
        assertTrue(bridge.events.contains("finished:child-1:COMPLETED:All green"))

        // Only Rust owns mailbox acknowledgement; Android must not mark the child delivered.
        val delivered = orchestrator.deliverCoalescedWakeup("root-1", "[Coalesced] child-1 done")
        assertTrue(delivered)
        assertEquals(1, deliveredResults.size)
        assertEquals("root-1", deliveredResults.single().first)
        assertEquals("[Coalesced] child-1 done", deliveredResults.single().second)
        val childNode = orchestrator.callbackBindings().first { it.sessionId == "child-1" }
        assertEquals(TeamResultDelivery.UNCONFIRMED, childNode.attempt?.delivery)
    }
}
