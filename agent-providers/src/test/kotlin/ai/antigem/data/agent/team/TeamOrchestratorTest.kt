package ai.antigem.data.agent.team

import ai.antigem.domain.model.AgentKind
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class TeamOrchestratorTest {
    @get:Rule val temp = TemporaryFolder()
    private class FakeDirectory(
        private val profiles: List<TeamMemberProfile>,
    ) : TeamProfileDirectory {
        override suspend fun listProfiles(providerFilter: AgentKind?): List<TeamMemberProfile> =
            if (providerFilter == null) profiles else profiles.filter { it.agentKind == providerFilter }
    }

    private data class DeliveredMsg(
        val sessionId: String,
        val message: String,
        val mode: TeamDeliveryMode,
    )

    private data class CancelledCall(
        val sessionId: String,
        val reason: String?,
    )

    private class FakeDriver : TeamSessionDriver {
        private var counter = 0
        val spawnRequests = mutableListOf<TeamChildSpawnRequest>()
        val delivered = mutableListOf<DeliveredMsg>()
        val cancelled = mutableListOf<CancelledCall>()

        override suspend fun spawnChild(request: TeamChildSpawnRequest): TeamSpawnedSession {
            spawnRequests.add(request)
            counter += 1
            return TeamSpawnedSession(
                sessionId = "child-$counter",
                worktreePath = request.worktreePath,
                initialStatus = TeamSessionStatus.RUNNING,
            )
        }

        override suspend fun deliverMessage(
            sessionId: String,
            message: String,
            mode: TeamDeliveryMode,
        ): Boolean {
            delivered.add(DeliveredMsg(sessionId, message, mode))
            return true
        }

        override suspend fun cancelSession(sessionId: String, reason: String?): Boolean {
            cancelled.add(CancelledCall(sessionId, reason))
            return true
        }
    }

    @Test fun journalRecordsOnlyMatchingAttemptAndDoesNotRestoreRunningAuthority() = runBlocking {
        val root = "parent"
        val scope = teamReceiptScope("profile", "runtime", "/work", root)
        val dir = temp.newFolder()
        val journal = TeamAttemptJournal(dir)
        val driver = FakeDriver()
        val team = TeamOrchestrator(FakeDirectory(defaultProfiles), driver, journal = journal)
        team.registerRootSession(root, AgentKind.CODEX, "parent-model", receiptScope = scope, bindingEpoch = "owner")
        val args = buildJsonObject {
            put("profile_id", "codex-worker")
            put("prompt", "private prompt")
        }
        assertTrue(team.handleMcpToolCall(root, TeamOrchestrator.TOOL_CREATE_CHILD_AGENT, args).ok)
        val attempt = journal.read(scope).single()
        val childId = checkNotNull(attempt.sessionId)
        team.onChildTurnFinished(childId, TeamSessionStatus.COMPLETED, "stale", attemptId = "old")
        assertEquals(0, driver.delivered.size)
        assertTrue(team.handleMcpToolCall(root, TeamOrchestrator.TOOL_CREATE_CHILD_AGENT, args).ok)
        assertEquals(1, driver.spawnRequests.size)

        team.onChildTurnFinished(childId, TeamSessionStatus.COMPLETED, "private result", attempt.attemptId)
        team.onChildTurnFinished(childId, TeamSessionStatus.COMPLETED, "duplicate", attempt.attemptId)
        assertEquals(1, driver.delivered.size)
        val reopened = TeamAttemptJournal(dir)
        assertEquals(TeamResultDelivery.QUEUED, reopened.read(scope).single().delivery)
        assertFalse(dir.resolve("team-attempts.json").readText().contains("private"))
        val restartedDriver = FakeDriver()
        val restarted = TeamOrchestrator(FakeDirectory(defaultProfiles), restartedDriver, journal = reopened)
        assertTrue(restarted.subtreeForRoot(root).isEmpty())
        restarted.onChildTurnFinished(childId, TeamSessionStatus.COMPLETED, "replay", attempt.attemptId)
        assertEquals(0, restartedDriver.delivered.size)
        assertEquals(0, restartedDriver.spawnRequests.size)
    }

    private val defaultProfiles = listOf(
        TeamMemberProfile(
            id = "codex-worker",
            displayName = "Codex Worker",
            agentKind = AgentKind.CODEX,
            modelId = "gpt-5.3-codex",
            roleDescription = "Implements Kotlin/Rust modules",
            available = true,
        ),
        TeamMemberProfile(
            id = "claude-reviewer",
            displayName = "Claude Reviewer",
            agentKind = AgentKind.CLAUDE,
            modelId = "claude-sonnet-4-6",
            roleDescription = "Read-only code review",
            available = true,
        ),
        TeamMemberProfile(
            id = "offline-dsh",
            displayName = "Offline DSH",
            agentKind = AgentKind.DSH,
            modelId = "gemini-2.5-pro",
            available = false,
        ),
    )

    @Test
    fun endToEndFiveToolsWorkAndRespectReadOnlyPromptSuffix() = runBlocking {
        var now = 1_000L
        val driver = FakeDriver()
        val orchestrator = TeamOrchestrator(
            directory = FakeDirectory(defaultProfiles),
            driver = driver,
            clockMs = { now += 10; now },
        )

        orchestrator.registerRootSession("root-1", AgentKind.CLAUDE, "claude-opus-4-6", "Lead")

        // 1. list_profiles (filtered by provider)
        val listed = orchestrator.handleMcpToolCall(
            callerSessionId = "root-1",
            toolName = TeamOrchestrator.TOOL_LIST_PROFILES,
            arguments = buildJsonObject { put("provider", "codex") },
        )
        assertTrue(listed.ok)
        val profileArray = listed.structured!!["profiles"]!!.jsonArray
        assertEquals(1, profileArray.size)
        assertEquals("codex-worker", profileArray[0].jsonObject["id"]!!.jsonPrimitive.content)

        // 2. create_child_agent with read_only = true
        val created = orchestrator.handleMcpToolCall(
            callerSessionId = "root-1",
            toolName = TeamOrchestrator.TOOL_CREATE_CHILD_AGENT,
            arguments = buildJsonObject {
                put("profile_id", "claude-reviewer")
                put("title", "Audit PR")
                put("prompt", "Inspect TeamMcp.kt for bugs.")
                put("read_only", true)
            },
        )
        assertTrue(created.ok)
        val childId = created.structured!!["session_id"]!!.jsonPrimitive.content
        assertEquals("child-1", childId)
        assertTrue(driver.spawnRequests.single().readOnly)
        assertTrue(driver.spawnRequests.single().prompt.contains("[READ-ONLY MODE]"))

        // 3. send_to_agent
        val sent = orchestrator.handleMcpToolCall(
            callerSessionId = "root-1",
            toolName = TeamOrchestrator.TOOL_SEND_TO_AGENT,
            arguments = buildJsonObject {
                put("target_session_id", childId)
                put("message", "Also check loopback IPv6 handling.")
                put("mode", "steer")
            },
        )
        assertTrue(sent.ok)
        assertEquals(1, driver.delivered.size)
        assertEquals(TeamDeliveryMode.STEER, driver.delivered.single().mode)
        assertEquals(2, sent.structured!!["turn_count"]!!.jsonPrimitive.content.toInt())

        // 4. get_agent_status (single + full tree)
        val singleStatus = orchestrator.handleMcpToolCall(
            callerSessionId = "root-1",
            toolName = TeamOrchestrator.TOOL_GET_AGENT_STATUS,
            arguments = buildJsonObject { put("target_session_id", childId) },
        )
        assertTrue(singleStatus.ok)
        assertEquals("RUNNING", singleStatus.structured!!["status"]!!.jsonPrimitive.content)

        val treeStatus = orchestrator.handleMcpToolCall(
            callerSessionId = "root-1",
            toolName = TeamOrchestrator.TOOL_GET_AGENT_STATUS,
            arguments = buildJsonObject {},
        )
        assertTrue(treeStatus.ok)
        assertEquals(2, treeStatus.structured!!["sessions"]!!.jsonArray.size)
        assertEquals(listOf("root-1", "child-1"), orchestrator.subtreeForRoot("root-1").map { it.sessionId })

        // 5. cancel_agent
        val cancelled = orchestrator.handleMcpToolCall(
            callerSessionId = "root-1",
            toolName = TeamOrchestrator.TOOL_CANCEL_AGENT,
            arguments = buildJsonObject {
                put("target_session_id", childId)
                put("reason", "No longer needed")
            },
        )
        assertTrue(cancelled.ok)
        assertEquals(1, driver.cancelled.size)
        assertEquals(TeamSessionStatus.CANCEL_REQUESTED, orchestrator.subtreeForRoot("root-1").last().status)
    }

    @Test
    fun enforcesMaxDepthMaxChildrenPerParentAndMaxTotalActive() = runBlocking {
        var now = 100L
        val driver = FakeDriver()
        val orchestrator = TeamOrchestrator(
            directory = FakeDirectory(defaultProfiles),
            driver = driver,
            guardrails = TeamGuardrails(
                maxDepth = 2,
                maxChildrenPerParent = 2,
                maxTotalActive = 4, // root + 3 active descendants
            ),
            clockMs = { now += 1; now },
        )
        orchestrator.registerRootSession("root-1", AgentKind.CLAUDE, "claude-opus-4-6")

        // Spawn child-1 and child-2 under root-1 (depth 1)
        val c1 = orchestrator.handleMcpToolCall(
            "root-1",
            TeamOrchestrator.TOOL_CREATE_CHILD_AGENT,
            buildJsonObject {
                put("profile_id", "codex-worker")
                put("prompt", "Task 1")
            },
        )
        val c2 = orchestrator.handleMcpToolCall(
            "root-1",
            TeamOrchestrator.TOOL_CREATE_CHILD_AGENT,
            buildJsonObject {
                put("profile_id", "codex-worker")
                put("prompt", "Task 2")
            },
        )
        assertTrue(c1.ok && c2.ok)

        // 3rd direct child under root-1 rejected by maxChildrenPerParent=2
        val c3Rejected = orchestrator.handleMcpToolCall(
            "root-1",
            TeamOrchestrator.TOOL_CREATE_CHILD_AGENT,
            buildJsonObject {
                put("profile_id", "codex-worker")
                put("prompt", "Task 3")
            },
        )
        assertFalse(c3Rejected.ok)
        assertTrue(c3Rejected.text.contains("Max active children"))

        // child-1 spawns grandchild child-3 (depth 2, total active = 4)
        val g1 = orchestrator.handleMcpToolCall(
            "child-1",
            TeamOrchestrator.TOOL_CREATE_CHILD_AGENT,
            buildJsonObject {
                put("profile_id", "codex-worker")
                put("prompt", "Subtask 1")
            },
        )
        assertTrue(g1.ok)

        // grandchild (depth 2) cannot spawn depth 3
        val depthRejected = orchestrator.handleMcpToolCall(
            "child-3",
            TeamOrchestrator.TOOL_CREATE_CHILD_AGENT,
            buildJsonObject {
                put("profile_id", "codex-worker")
                put("prompt", "Too deep")
            },
        )
        assertFalse(depthRejected.ok)
        assertTrue(depthRejected.text.contains("Max delegation depth"))

        // child-2 cannot spawn because maxTotalActive=4 is reached
        val totalRejected = orchestrator.handleMcpToolCall(
            "child-2",
            TeamOrchestrator.TOOL_CREATE_CHILD_AGENT,
            buildJsonObject {
                put("profile_id", "codex-worker")
                put("prompt", "Exceeds total")
            },
        )
        assertFalse(totalRejected.ok)
        assertTrue(totalRejected.text.contains("Max total active"))
    }

    @Test
    fun rejectsUnauthorizedCrossTreeAndUpwardAccess() = runBlocking {
        val driver = FakeDriver()
        val orchestrator = TeamOrchestrator(FakeDirectory(defaultProfiles), driver)

        orchestrator.registerRootSession("root-A", AgentKind.CLAUDE, "claude-opus-4-6")
        orchestrator.registerRootSession("root-B", AgentKind.CODEX, "gpt-5.3-codex")

        val childA = orchestrator.handleMcpToolCall(
            "root-A",
            TeamOrchestrator.TOOL_CREATE_CHILD_AGENT,
            buildJsonObject {
                put("profile_id", "codex-worker")
                put("prompt", "Work for A")
            },
        )
        assertTrue(childA.ok)

        // root-B cannot inspect, send to, or cancel child-1 (belongs to root-A)
        assertFalse(
            orchestrator.handleMcpToolCall(
                "root-B",
                TeamOrchestrator.TOOL_GET_AGENT_STATUS,
                buildJsonObject { put("target_session_id", "child-1") },
            ).ok,
        )
        assertFalse(
            orchestrator.handleMcpToolCall(
                "root-B",
                TeamOrchestrator.TOOL_SEND_TO_AGENT,
                buildJsonObject {
                    put("target_session_id", "child-1")
                    put("message", "Hijack")
                },
            ).ok,
        )
        assertFalse(
            orchestrator.handleMcpToolCall(
                "root-B",
                TeamOrchestrator.TOOL_CANCEL_AGENT,
                buildJsonObject { put("target_session_id", "child-1") },
            ).ok,
        )

        // child-1 cannot send to or cancel its own parent root-A, though it can read own tree status
        assertTrue(
            orchestrator.handleMcpToolCall(
                "child-1",
                TeamOrchestrator.TOOL_GET_AGENT_STATUS,
                buildJsonObject { put("target_session_id", "root-A") },
            ).ok,
        )
        assertFalse(
            orchestrator.handleMcpToolCall(
                "child-1",
                TeamOrchestrator.TOOL_CANCEL_AGENT,
                buildJsonObject { put("target_session_id", "root-A") },
            ).ok,
        )
        assertTrue(driver.delivered.isEmpty())
        assertTrue(driver.cancelled.isEmpty())
    }

    @Test
    fun cancelAgentCascadesToAllActiveDescendants() = runBlocking {
        var now = 10L
        val driver = FakeDriver()
        val orchestrator = TeamOrchestrator(
            directory = FakeDirectory(defaultProfiles),
            driver = driver,
            clockMs = { now += 5; now },
        )

        orchestrator.registerRootSession("root-1", AgentKind.CLAUDE, "claude-opus-4-6")
        assertTrue(
            orchestrator.handleMcpToolCall(
                "root-1",
                TeamOrchestrator.TOOL_CREATE_CHILD_AGENT,
                buildJsonObject {
                    put("profile_id", "codex-worker")
                    put("prompt", "Level 1")
                },
            ).ok,
        )
        assertTrue(
            orchestrator.handleMcpToolCall(
                "child-1",
                TeamOrchestrator.TOOL_CREATE_CHILD_AGENT,
                buildJsonObject {
                    put("profile_id", "claude-reviewer")
                    put("prompt", "Level 2")
                },
            ).ok,
        )

        val res = orchestrator.handleMcpToolCall(
            "root-1",
            TeamOrchestrator.TOOL_CANCEL_AGENT,
            buildJsonObject {
                put("target_session_id", "child-1")
                put("reason", "Abort subtree")
            },
        )
        assertTrue(res.ok)
        val cancelledIds = res.structured!!["cancellation_requested_session_ids"]!!.jsonArray.map { it.jsonPrimitive.content }
        // Post-order cascade: grandchild cancelled first, then child
        assertEquals(listOf("child-2", "child-1"), cancelledIds)
        assertEquals(listOf("child-2", "child-1"), driver.cancelled.map { it.sessionId })

        val byId = orchestrator.subtreeForRoot("root-1").associateBy { it.sessionId }
        assertEquals(TeamSessionStatus.RUNNING, byId["root-1"]?.status)
        assertEquals(TeamSessionStatus.CANCEL_REQUESTED, byId["child-1"]?.status)
        assertEquals(TeamSessionStatus.CANCEL_REQUESTED, byId["child-2"]?.status)
    }

    @Test
    fun onChildTurnFinishedClipsSummaryAndWakesActiveParent() = runBlocking {
        val driver = FakeDriver()
        val orchestrator = TeamOrchestrator(
            directory = FakeDirectory(defaultProfiles),
            driver = driver,
            guardrails = TeamGuardrails(summaryMaxChars = 30),
        )

        orchestrator.registerRootSession("root-1", AgentKind.CLAUDE, "claude-opus-4-6")
        assertTrue(
            orchestrator.handleMcpToolCall(
                "root-1",
                TeamOrchestrator.TOOL_CREATE_CHILD_AGENT,
                buildJsonObject {
                    put("profile_id", "codex-worker")
                    put("title", "Builder")
                    put("prompt", "Build feature")
                },
            ).ok,
        )

        val verboseSummary = "A".repeat(120)
        orchestrator.onChildTurnFinished("child-1", TeamSessionStatus.COMPLETED, verboseSummary)
        orchestrator.onChildTurnFinished("child-1", TeamSessionStatus.COMPLETED, "duplicate native event")

        val child = orchestrator.subtreeForRoot("root-1").first { it.sessionId == "child-1" }
        assertEquals(TeamSessionStatus.COMPLETED, child.status)
        assertTrue(child.lastSummary.length <= 30)
        assertTrue(child.lastSummary.endsWith("…"))

        assertEquals(1, driver.delivered.size)
        val wake = driver.delivered.single()
        assertEquals("root-1", wake.sessionId)
        assertEquals(TeamDeliveryMode.QUEUE, wake.mode)
        assertTrue(wake.message.contains("child-1"))
        assertTrue(wake.message.contains("COMPLETED"))
        assertTrue(wake.message.contains(child.lastSummary))
    }
    @Test
    fun retiringRootPreservesLastConfirmedChildStatusWithoutChangingProtocolFailure() = runBlocking {
        var now = 1_000L
        val orchestrator = TeamOrchestrator(FakeDirectory(defaultProfiles), FakeDriver(), clockMs = { now })
        orchestrator.registerRootSession("root", AgentKind.CODEX, "codex")
        val child = orchestrator.handleMcpToolCall("root", TeamOrchestrator.TOOL_CREATE_CHILD_AGENT,
            buildJsonObject { put("profile_id", "codex-worker"); put("prompt", "Review the task") })
        val id = child.structured!!["session_id"]!!.jsonPrimitive.content
        now = 2_000
        orchestrator.markChildPhase(id, TeamSessionStatus.WAITING_INPUT)
        now = 3_000
        orchestrator.closeRoot("root")

        val closed = orchestrator.sessions.value.single { it.sessionId == id }
        assertEquals(TeamSessionStatus.FAILED, closed.status)
        assertEquals(TeamStatusReceipt(TeamSessionStatus.WAITING_INPUT, 2_000), closed.unconfirmedReceipt)
        // Terminal details from the old attempt cannot wake the closed parent.
        now = 4_000
        orchestrator.onChildTurnFinished(id, TeamSessionStatus.COMPLETED, "Old run finished")
        val ended = orchestrator.sessions.value.single { it.sessionId == id }
        assertEquals(TeamSessionStatus.FAILED, ended.status)
        assertEquals(TeamStatusReceipt(TeamSessionStatus.COMPLETED, 4_000), ended.endReceiptAfterClose)
    }

    @Test
    fun retiringRootWithoutConfirmedCancellationDoesNotClaimAChildExited() = runBlocking {
        val orchestrator = TeamOrchestrator(FakeDirectory(defaultProfiles), FakeDriver())
        orchestrator.registerRootSession("root", AgentKind.CODEX, "codex")
        val child = orchestrator.handleMcpToolCall("root", TeamOrchestrator.TOOL_CREATE_CHILD_AGENT,
            buildJsonObject { put("profile_id", "codex-worker"); put("prompt", "Review the task") })
        val id = child.structured!!["session_id"]!!.jsonPrimitive.content
        orchestrator.closeRoot("root", includeChildren = false)
        val snapshot = orchestrator.sessions.value.single { it.sessionId == id }
        assertEquals(TeamSessionStatus.RUNNING, snapshot.status)
        assertEquals(TeamSessionStatus.RUNNING, snapshot.unconfirmedReceipt?.status)
        assertEquals(null, snapshot.endReceiptAfterClose)
    }

    @Test
    fun verifiedLatePhaseRefreshesLastReceiptWithoutOverridingCancelOrWakingReplacementRoot() = runBlocking {
        var now = 1_000L
        val driver = FakeDriver()
        val orchestrator = TeamOrchestrator(FakeDirectory(defaultProfiles), driver, clockMs = { now })
        orchestrator.registerRootSession("root", AgentKind.CODEX, "codex")
        val child = orchestrator.handleMcpToolCall("root", TeamOrchestrator.TOOL_CREATE_CHILD_AGENT,
            buildJsonObject { put("profile_id", "codex-worker"); put("prompt", "Review the task") })
        val id = child.structured!!["session_id"]!!.jsonPrimitive.content
        orchestrator.handleMcpToolCall("root", TeamOrchestrator.TOOL_CANCEL_AGENT,
            buildJsonObject { put("target_session_id", id) })
        orchestrator.closeRoot("root", includeChildren = false)
        now = 2_000
        orchestrator.markChildPhase(id, TeamSessionStatus.WAITING_INPUT)
        val status = orchestrator.sessions.value.single { it.sessionId == id }
        assertEquals(TeamSessionStatus.CANCEL_REQUESTED, status.status)
        assertEquals(TeamStatusReceipt(TeamSessionStatus.WAITING_INPUT, 2_000), status.unconfirmedReceipt)

        orchestrator.registerRootSession("root", AgentKind.CODEX, "codex")
        now = 3_000
        orchestrator.onChildTurnFinished(id, TeamSessionStatus.CANCELLED, "Confirmed")
        assertEquals(TeamSessionStatus.CANCELLED, orchestrator.sessions.value.single { it.sessionId == id }.status)
        assertTrue(driver.delivered.isEmpty())
    }

}
