package ai.antigem.data.agent.team

import ai.antigem.domain.model.AgentKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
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

    private class FakeDriver(
        private val acceptMessage: suspend () -> Boolean = { true },
        private val acceptCancellation: suspend () -> Boolean = { true },
    ) : TeamSessionDriver {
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
            return acceptMessage()
        }

        override suspend fun cancelSession(sessionId: String, reason: String?): Boolean {
            cancelled.add(CancelledCall(sessionId, reason))
            return acceptCancellation()
        }
    }

    @Test fun retiresPreparedNativeChildIfOwnerClosesBeforePublication() = runBlocking {
        val resumed = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var started = 0
        var abandoned = 0
        val driver = object : TeamSessionDriver {
            override suspend fun spawnChild(request: TeamChildSpawnRequest): TeamSpawnedSession {
                resumed.complete(Unit)
                release.await()
                return TeamSpawnedSession(
                    sessionId = "native-child",
                    start = { started++ },
                    abandon = { abandoned++ },
                )
            }
            override suspend fun deliverMessage(sessionId: String, message: String, mode: TeamDeliveryMode) = false
            override suspend fun cancelSession(sessionId: String, reason: String?) = false
        }
        val team = TeamOrchestrator(FakeDirectory(defaultProfiles), driver)
        team.registerRootSession("root", AgentKind.CODEX, "model")
        val dispatch = async {
            team.handleMcpToolCall("root", TeamOrchestrator.TOOL_CREATE_CHILD_AGENT,
                buildJsonObject { put("profile_id", "codex-worker"); put("prompt", "review") })
        }
        withTimeout(5_000) {
            resumed.await()
            team.closeRoot("root")
            release.complete(Unit)
            assertFalse(dispatch.await().ok)
        }
        assertEquals(0, started)
        assertEquals(1, abandoned)
        assertTrue(team.sessions.value.none { it.sessionId == "native-child" })
    }

    @Test fun followUpAdmissionNeitherSetsTheRunPhaseNorReopensRetiredChildren() = runBlocking {
        val sending = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var hold = false
        val team = TeamOrchestrator(FakeDirectory(defaultProfiles), FakeDriver(acceptMessage = {
            if (hold) { sending.complete(Unit); release.await() }
            true
        }))
        team.registerRootSession("root", AgentKind.CODEX, "root-model")
        val created = team.handleMcpToolCall("root", TeamOrchestrator.TOOL_CREATE_CHILD_AGENT,
            buildJsonObject { put("profile_id", "codex-worker"); put("prompt", "Review") })
        val id = created.structured!!["session_id"]!!.jsonPrimitive.content
        suspend fun send() = team.handleMcpToolCall("root", TeamOrchestrator.TOOL_SEND_TO_AGENT,
            buildJsonObject { put("target_session_id", id); put("message", "Next"); put("mode", "queue") })
        fun child() = team.sessions.value.single { it.sessionId == id }
        for (phase in listOf(TeamSessionStatus.WAITING_APPROVAL, TeamSessionStatus.WAITING_INPUT, TeamSessionStatus.IDLE)) {
            team.markChildPhase(id, phase)
            assertEquals(phase.name, send().structured!!["status"]!!.jsonPrimitive.content)
            team.markChildRunning(id)
            assertEquals(TeamSessionStatus.RUNNING, child().status)
        }
        withTimeout(5_000) {
            hold = true
            val result = async { send() }
            sending.await()
            team.closeRoot("root")
            val retired = child()
            release.complete(Unit)
            assertTrue(result.await().ok) // The original receiver already accepted the message.
            assertEquals(retired, child())
        }
    }

    @Test fun teamRoleIsScopedToTheChildAndUpdatesThroughItsExistingDeliveryLane() = runBlocking {
        val driver = FakeDriver()
        val profiles = defaultProfiles.map { it.copy(roleInstructions = "Saved role") }
        val team = TeamOrchestrator(FakeDirectory(profiles), driver)
        team.registerRootSession("parent", AgentKind.CODEX, "parent-model")
        fun create(role: String) = buildJsonObject {
            put("profile_id", "codex-worker")
            put("task", "Review the changes")
            put("role_instructions", role)
        }
        val first = team.handleMcpToolCall("parent", TeamOrchestrator.TOOL_CREATE_CHILD_AGENT, create("Check lifecycle"))
        assertTrue(first.ok)
        assertEquals("Check lifecycle", first.structured?.get("role_instructions")?.jsonPrimitive?.content)
        assertTrue(driver.spawnRequests.single().prompt.contains("Check lifecycle"))
        assertFalse(driver.spawnRequests.single().prompt.contains("Saved role"))

        val updated = team.handleMcpToolCall("parent", TeamOrchestrator.TOOL_SEND_TO_AGENT, buildJsonObject {
            put("agent_id", "child-1")
            put("role_instructions", "Check persistence")
        })
        assertTrue(updated.ok)
        assertEquals("Check persistence", updated.structured?.get("role_instructions")?.jsonPrimitive?.content)
        assertEquals(TeamDeliveryMode.STEER, driver.delivered.single().mode)
        assertTrue(driver.delivered.single().message.contains("Check persistence"))

        val second = team.handleMcpToolCall("parent", TeamOrchestrator.TOOL_CREATE_CHILD_AGENT, create("Check errors"))
        assertTrue(second.ok)
        assertEquals(2, driver.spawnRequests.size)
        assertEquals("Check errors", second.structured?.get("role_instructions")?.jsonPrimitive?.content)
        assertEquals("Check persistence", team.subtreeForRoot("parent").single { it.sessionId == "child-1" }.roleInstructions)
        val saved = team.handleMcpToolCall("parent", TeamOrchestrator.TOOL_CREATE_CHILD_AGENT, buildJsonObject {
            put("profile_id", "codex-worker")
            put("task", "Review with the saved role")
        })
        assertTrue(saved.ok)
        assertEquals("Saved role", saved.structured?.get("role_instructions")?.jsonPrimitive?.content)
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

    @Test fun explicitDispatchKeyNeverStartsAnotherTaskAfterRestart() = runBlocking {
        val root = "parent"
        val scope = teamReceiptScope("profile", "runtime", "/work", root)
        val dir = temp.newFolder()
        val first = FakeDriver()
        val team = TeamOrchestrator(FakeDirectory(defaultProfiles), first, journal = TeamAttemptJournal(dir))
        team.registerRootSession(root, AgentKind.CODEX, "parent-model", receiptScope = scope, bindingEpoch = "one")
        fun request(task: String) = buildJsonObject {
            put("profile_id", "codex-worker")
            put("task", task)
            put("idempotency_key", "operation-1")
        }
        val started = team.handleMcpToolCall(root, TeamOrchestrator.TOOL_CREATE_CHILD_AGENT, request("original"))
        assertTrue(started.ok)
        assertEquals(1, first.spawnRequests.size)
        val repeated = team.handleMcpToolCall(root, TeamOrchestrator.TOOL_CREATE_CHILD_AGENT, request("changed"))
        assertEquals(started.structured?.get("attempt_id"), repeated.structured?.get("attempt_id"))
        assertEquals(1, first.spawnRequests.size)

        val second = FakeDriver()
        val restored = TeamOrchestrator(FakeDirectory(emptyList()), second, journal = TeamAttemptJournal(dir))
        restored.registerRootSession(root, AgentKind.CODEX, "parent-model", receiptScope = scope, bindingEpoch = "two")
        val recovered = restored.handleMcpToolCall(root, TeamOrchestrator.TOOL_CREATE_CHILD_AGENT, request("changed again"))
        assertEquals(started.structured?.get("attempt_id"), recovered.structured?.get("attempt_id"))
        assertEquals(0, second.spawnRequests.size)
        assertEquals(1, restored.subtreeForRoot(root).size)
        assertFalse(dir.resolve("team-attempts.json").readText().contains("operation-1"))
    }

    @Test fun distinctTeamRootsAndParallelChildrenPrepareConcurrentlyWithSeparateReceipts() = runBlocking {
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val secondEntered = CompletableDeferred<Unit>()
        val finishWorkers = CompletableDeferred<Unit>()
        val firstRunning = CompletableDeferred<Unit>()
        val secondRunning = CompletableDeferred<Unit>()
        val firstDir = temp.newFolder("team-one")
        val secondDir = temp.newFolder("team-two")
        val testScope = this
        val released = FakeDriver()
        var childCounter = 0
        lateinit var team: TeamOrchestrator
        val driver = object : TeamSessionDriver by released {
            override suspend fun spawnChild(request: TeamChildSpawnRequest): TeamSpawnedSession {
                val child = if (request.rootSessionId == "first" && childCounter == 0) {
                    childCounter += 1
                    firstEntered.complete(Unit)
                    releaseFirst.await()
                    "child-first"
                } else if (request.rootSessionId == "second") {
                    secondEntered.complete(Unit)
                    "child-second"
                } else {
                    childCounter += 1
                    "child-${request.rootSessionId}-$childCounter"
                }
                return TeamSpawnedSession(child, initialStatus = TeamSessionStatus.PENDING, start = {
                    testScope.launch {
                        val (folder, running) = if (request.rootSessionId == "first") {
                            firstDir to if (child == "child-first") firstRunning else null
                        } else {
                            secondDir to secondRunning
                        }
                        team.markChildPhase(child, TeamSessionStatus.RUNNING, request.attemptId)
                        folder.resolve(child).writeText("owned fixture")
                        running?.complete(Unit)
                        finishWorkers.await()
                        team.onChildTurnFinished(child, TeamSessionStatus.COMPLETED, "done", request.attemptId)
                    }
                })
            }
        }
        val journal = TeamAttemptJournal(temp.newFolder())
        team = TeamOrchestrator(FakeDirectory(defaultProfiles), driver, journal = journal)
        val firstScope = teamReceiptScope("profile", "runtime", "/project/one", "first")
        val secondScope = teamReceiptScope("profile", "runtime", "/project/two", "second")
        team.registerRootSession("first", AgentKind.CODEX, "a", receiptScope = firstScope, bindingEpoch = "one")
        team.registerRootSession("second", AgentKind.CODEX, "b", receiptScope = secondScope, bindingEpoch = "two")
        suspend fun start(root: String, key: String) = team.handleMcpToolCall(
            root, TeamOrchestrator.TOOL_CREATE_CHILD_AGENT, buildJsonObject {
                put("profile_id", "codex-worker")
                put("task", "independent fixture task")
                put("idempotency_key", key)
            },
        )
        val first = async { start("first", "same-text") }
        withTimeout(2_000) { firstEntered.await() }
        val second = async { start("second", "same-text") }
        try {
            withTimeout(2_000) { secondEntered.await() }
            val inProgress = start("first", "same-text")
            assertTrue(inProgress.structured?.get("replayed")?.jsonPrimitive?.content == "true")
            // Distinct idempotency keys can dispatch concurrently within the same root scope.
            assertTrue(start("first", "different-key").ok)
            assertTrue(withTimeout(2_000) { second.await() }.ok)
            withTimeout(2_000) { secondRunning.await() }
            assertEquals(TeamSessionStatus.RUNNING, journal.read(secondScope).single().status)
            assertEquals(TeamSessionStatus.PENDING, journal.read(firstScope).first().status)
            releaseFirst.complete(Unit)
            assertTrue(withTimeout(2_000) { first.await() }.ok)
            withTimeout(2_000) { firstRunning.await() }
            assertTrue(start("first", "new-while-running").ok)
            assertEquals(3, journal.read(firstScope).size)
            assertEquals(1, journal.read(secondScope).size)
            assertEquals(listOf("child-second"), secondDir.list()?.toList())
            assertFalse(journal.read(firstScope).first().attemptId == journal.read(secondScope).single().attemptId)
        } finally {
            releaseFirst.complete(Unit)
            finishWorkers.complete(Unit)
        }
    }

    @Test fun nestedDelegationTransitionsParentToIdleUntilDescendantsComplete() = runBlocking {
        var now = 100L
        val scope = teamReceiptScope("profile", "runtime", "/work", "root-1")
        val journal = TeamAttemptJournal(temp.newFolder())
        val driver = FakeDriver()
        var dynamicMaxDepth = 2
        val orchestrator = TeamOrchestrator(
            directory = FakeDirectory(defaultProfiles),
            driver = driver,
            clockMs = { now += 10; now },
            journal = journal,
            maxDepthProvider = { dynamicMaxDepth },
        )
        orchestrator.registerRootSession("root-1", AgentKind.CLAUDE, "claude-opus-4-6", receiptScope = scope, bindingEpoch = "ep-1")
        val c1 = orchestrator.handleMcpToolCall("root-1", TeamOrchestrator.TOOL_CREATE_CHILD_AGENT, buildJsonObject {
            put("profile_id", "codex-worker")
            put("prompt", "Lead sub-task")
            put("idempotency_key", "root-child-1")
        })
        assertTrue(c1.ok)
        val childId = c1.structured!!["session_id"]!!.jsonPrimitive.content

        val grandchildRequest = buildJsonObject {
            put("profile_id", "claude-reviewer")
            put("prompt", "Grandchild work")
            put("idempotency_key", "nested-gc-1")
        }
        dynamicMaxDepth = 1
        val blocked = orchestrator.handleMcpToolCall(childId, TeamOrchestrator.TOOL_CREATE_CHILD_AGENT, grandchildRequest)
        assertFalse(blocked.ok)
        assertTrue(blocked.text.contains("Max delegation depth (1)"))
        dynamicMaxDepth = 2
        val gc1 = orchestrator.handleMcpToolCall(childId, TeamOrchestrator.TOOL_CREATE_CHILD_AGENT, grandchildRequest)
        assertTrue(gc1.ok)
        val grandchildId = gc1.structured!!["session_id"]!!.jsonPrimitive.content
        assertTrue(orchestrator.hasActiveDescendants(childId))

        // Depth-1 child finishes its turn while grandchild is active -> moves to IDLE and does NOT wake root-1.
        orchestrator.onChildTurnFinished(childId, TeamSessionStatus.COMPLETED, "Waiting on grandchild")
        val idleChild = orchestrator.subtreeForRoot("root-1").single { it.sessionId == childId }
        assertEquals(TeamSessionStatus.IDLE, idleChild.status)
        assertEquals("Waiting on grandchild", idleChild.lastSummary)
        assertEquals(1, idleChild.turnCount)
        assertTrue(driver.delivered.isEmpty())

        // Grandchild completes -> wakes IDLE depth-1 parent.
        orchestrator.onChildTurnFinished(grandchildId, TeamSessionStatus.COMPLETED, "Grandchild report")
        assertFalse(orchestrator.hasActiveDescendants(childId))
        assertEquals(1, driver.delivered.size)
        assertEquals(childId, driver.delivered.single().sessionId)
        assertTrue(driver.delivered.single().message.contains("Grandchild report"))

        // Depth-1 parent resumes and completes with no active descendants -> moves to COMPLETED and wakes root-1.
        orchestrator.markChildRunning(childId)
        assertEquals(TeamSessionStatus.RUNNING, orchestrator.subtreeForRoot("root-1").single { it.sessionId == childId }.status)
        orchestrator.onChildTurnFinished(childId, TeamSessionStatus.COMPLETED, "Final synthesized summary")
        assertEquals(TeamSessionStatus.COMPLETED, orchestrator.subtreeForRoot("root-1").single { it.sessionId == childId }.status)
        assertEquals(2, driver.delivered.size)
        assertEquals("root-1", driver.delivered.last().sessionId)
        assertTrue(driver.delivered.last().message.contains("Final synthesized summary"))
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
    fun cancellationReceivedAfterRootRetirementCannotResurrectTheChild() = runBlocking {
        val requested = CompletableDeferred<Unit>()
        val accepted = CompletableDeferred<Boolean>()
        val driver = FakeDriver {
            requested.complete(Unit)
            accepted.await()
        }
        val orchestrator = TeamOrchestrator(FakeDirectory(defaultProfiles), driver)
        orchestrator.registerRootSession("root", AgentKind.CODEX, "codex")
        val child = orchestrator.handleMcpToolCall("root", TeamOrchestrator.TOOL_CREATE_CHILD_AGENT,
            buildJsonObject { put("profile_id", "codex-worker"); put("prompt", "Review the task") })
        val id = child.structured!!["session_id"]!!.jsonPrimitive.content
        withTimeout(5_000) {
            val result = async {
                orchestrator.handleMcpToolCall("root", TeamOrchestrator.TOOL_CANCEL_AGENT,
                    buildJsonObject { put("target_session_id", id) })
            }
            requested.await()
            orchestrator.closeRoot("root", includeChildren = true)
            val retired = orchestrator.sessions.value.single { it.sessionId == id }
            assertEquals(TeamSessionStatus.FAILED, retired.status)
            assertEquals(TeamStatusReceipt(TeamSessionStatus.RUNNING, retired.unconfirmedReceipt?.observedAtMs ?: 0L), retired.unconfirmedReceipt)
            accepted.complete(true)
            assertFalse(result.await().ok)
            assertEquals(retired, orchestrator.sessions.value.single { it.sessionId == id })
            assertTrue(driver.delivered.isEmpty())
        }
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

    @Test
    fun createChildAndSendIncludeAntiPollingGuidance() = runBlocking {
        val orchestrator = TeamOrchestrator(FakeDirectory(defaultProfiles), FakeDriver())
        orchestrator.registerRootSession("root", AgentKind.CODEX, "codex")
        val created = orchestrator.handleMcpToolCall("root", TeamOrchestrator.TOOL_CREATE_CHILD_AGENT,
            buildJsonObject { put("profile_id", "codex-worker"); put("prompt", "Inspect code") })
        assertTrue(created.ok)
        assertEquals(
            TeamOrchestrator.CREATE_CHILD_GUIDANCE,
            created.structured?.get("guidance")?.jsonPrimitive?.content,
        )
        assertTrue(created.text.contains("Do not poll get_agent_status"))

        val childId = created.structured!!["session_id"]!!.jsonPrimitive.content
        val queued = orchestrator.handleMcpToolCall("root", TeamOrchestrator.TOOL_SEND_TO_AGENT,
            buildJsonObject {
                put("target_session_id", childId)
                put("message", "Also check tests")
                put("mode", "queue")
            })
        assertTrue(queued.ok)
        assertEquals(
            TeamOrchestrator.SEND_QUEUE_GUIDANCE,
            queued.structured?.get("guidance")?.jsonPrimitive?.content,
        )

        val steered = orchestrator.handleMcpToolCall("root", TeamOrchestrator.TOOL_SEND_TO_AGENT,
            buildJsonObject {
                put("target_session_id", childId)
                put("message", "Prioritize auth path")
                put("mode", "steer")
            })
        assertTrue(steered.ok)
        assertEquals(
            TeamOrchestrator.SEND_ACTIVE_GUIDANCE,
            steered.structured?.get("guidance")?.jsonPrimitive?.content,
        )
    }

    @Test
    fun normalizeUnixPathResolvesRelativeSegmentsSafely() {
        assertEquals("/root/projects/app/sub", normalizeUnixPath("/root/projects/app/./sub/"))
        assertEquals("/etc/passwd", normalizeUnixPath("/root/projects/app/../../../../etc/passwd"))
        assertEquals("/", normalizeUnixPath("/../../../"))
    }


    @Test
    fun listProfilesExposesProviderCapabilitiesInJsonAndText() = runBlocking {
        val profiles = listOf(
            TeamMemberProfile(
                id = "codex-cap",
                displayName = "Codex Worker",
                agentKind = AgentKind.CODEX,
                modelId = "gpt-5.3-codex",
                capabilities = TeamProviderCapabilities(
                    supportsReadOnly = true,
                    supportsWorktree = true,
                    supportsSteer = false,
                    supportsQueue = true,
                    supportsInterrupt = true,
                    supportsMultiHop = true,
                ),
            ),
            TeamMemberProfile(
                id = "agy-cap",
                displayName = "AGY Worker",
                agentKind = AgentKind.AGY,
                modelId = "gemini-3-pro",
                capabilities = TeamProviderCapabilities(
                    supportsReadOnly = false,
                    supportsWorktree = false,
                    supportsSteer = true,
                    supportsQueue = true,
                    supportsInterrupt = false,
                    supportsMultiHop = true,
                ),
            ),
        )
        val orchestrator = TeamOrchestrator(FakeDirectory(profiles), FakeDriver())
        orchestrator.registerRootSession("root", AgentKind.CLAUDE, "claude-opus-4-6")

        val listed = orchestrator.handleMcpToolCall(
            callerSessionId = "root",
            toolName = TeamOrchestrator.TOOL_LIST_PROFILES,
            arguments = buildJsonObject {},
        )
        assertTrue(listed.ok)
        val arr = listed.structured!!["profiles"]!!.jsonArray
        assertEquals(2, arr.size)
        val codexCaps = arr[0].jsonObject["capabilities"]!!.jsonObject
        assertEquals("true", codexCaps["read_only"]!!.jsonPrimitive.content)
        assertEquals("false", codexCaps["steer"]!!.jsonPrimitive.content)
        assertEquals("true", codexCaps["interrupt"]!!.jsonPrimitive.content)

        val agyCaps = arr[1].jsonObject["capabilities"]!!.jsonObject
        assertEquals("false", agyCaps["read_only"]!!.jsonPrimitive.content)
        assertEquals("false", agyCaps["worktree"]!!.jsonPrimitive.content)
        assertEquals("true", agyCaps["steer"]!!.jsonPrimitive.content)
        assertEquals("false", agyCaps["interrupt"]!!.jsonPrimitive.content)

        assertTrue(listed.text.contains("capabilities:"))
        assertTrue(listed.text.contains("read_only"))
    }

    @Test
    fun createChildRejectsReadOnlyWhenProfileDoesNotSupportIt() = runBlocking {
        val driver = FakeDriver()
        val profiles = listOf(
            TeamMemberProfile(
                id = "agy-worker",
                displayName = "AGY Worker",
                agentKind = AgentKind.AGY,
                modelId = "gemini-3-pro",
                capabilities = TeamProviderCapabilities(
                    supportsReadOnly = false,
                    supportsWorktree = false,
                    supportsSteer = true,
                    supportsQueue = true,
                    supportsInterrupt = false,
                    supportsMultiHop = true,
                ),
            ),
        )
        val orchestrator = TeamOrchestrator(FakeDirectory(profiles), driver)
        orchestrator.registerRootSession("root", AgentKind.CODEX, "gpt-5.3-codex")

        val rejected = orchestrator.handleMcpToolCall(
            callerSessionId = "root",
            toolName = TeamOrchestrator.TOOL_CREATE_CHILD_AGENT,
            arguments = buildJsonObject {
                put("profile_id", "agy-worker")
                put("task", "Audit files")
                put("read_only", true)
            },
        )
        assertFalse(rejected.ok)
        assertTrue(rejected.text.contains("does not support read_only"))
        assertTrue(driver.spawnRequests.isEmpty())
    }

    @Test
    fun createChildFormatsStructuredHandoffContextAndSeparatesDelegationKey() = runBlocking {
        val driver = FakeDriver()
        val orchestrator = TeamOrchestrator(FakeDirectory(defaultProfiles), driver)
        orchestrator.registerRootSession("root", AgentKind.CLAUDE, "claude-opus-4-6")

        val first = orchestrator.handleMcpToolCall(
            callerSessionId = "root",
            toolName = TeamOrchestrator.TOOL_CREATE_CHILD_AGENT,
            arguments = buildJsonObject {
                put("profile_id", "codex-worker")
                put("task", "Implement capability matrix")
                put("role_instructions", "Stay within team package")
                put("handoff_context", buildJsonObject {
                    put("summary", "Phase 1 pushed cleanly")
                    put("decisions", buildJsonArray { add("Default capabilities to true in data class") })
                    put("files", buildJsonArray { add("TeamOrchestrator.kt"); add("NativeTeamRuntime.kt") })
                    put("constraints", buildJsonArray { add("Do not break existing unit tests") })
                    put("open_questions", buildJsonArray { add("Should ACP advertise worktree?") })
                })
            },
        )
        assertTrue(first.ok)
        val prompt = driver.spawnRequests.single().prompt
        assertTrue(prompt.contains("[Role Instructions (Codex Worker / codex-worker)]"))
        assertTrue(prompt.contains("[Handoff Context]"))
        assertTrue(prompt.contains("Summary: Phase 1 pushed cleanly"))
        assertTrue(prompt.contains("Decisions:"))
        assertTrue(prompt.contains("Relevant Files:"))
        assertTrue(prompt.contains("TeamOrchestrator.kt"))
        assertTrue(prompt.contains("Constraints:"))
        assertTrue(prompt.contains("Open Questions:"))
        assertTrue(prompt.contains("[Delegated Task]"))
        assertTrue(prompt.indexOf("[Role Instructions (Codex Worker / codex-worker)]") < prompt.indexOf("[Handoff Context]"))
        assertTrue(prompt.indexOf("[Handoff Context]") < prompt.indexOf("[Delegated Task]"))

        // Same task with different handoff_context is treated as a distinct implicit delegation.
        val second = orchestrator.handleMcpToolCall(
            callerSessionId = "root",
            toolName = TeamOrchestrator.TOOL_CREATE_CHILD_AGENT,
            arguments = buildJsonObject {
                put("profile_id", "codex-worker")
                put("task", "Implement capability matrix")
                put("role_instructions", "Stay within team package")
                put("handoff_context", "Plain string handoff for second pass")
            },
        )
        assertTrue(second.ok)
        assertEquals(2, driver.spawnRequests.size)
        assertTrue(driver.spawnRequests[1].prompt.contains("Plain string handoff for second pass"))
    }

    @Test
    fun sendToAgentGracefullyFallsBackToQueueWhenDeliveryModeUnsupported() = runBlocking {
        val driver = FakeDriver()
        val profiles = listOf(
            TeamMemberProfile(
                id = "codex-no-steer",
                displayName = "Codex Worker",
                agentKind = AgentKind.CODEX,
                modelId = "gpt-5.3-codex",
                capabilities = TeamProviderCapabilities(
                    supportsReadOnly = true,
                    supportsWorktree = true,
                    supportsSteer = false,
                    supportsQueue = true,
                    supportsInterrupt = true,
                    supportsMultiHop = true,
                ),
            ),
            TeamMemberProfile(
                id = "opencode-no-interrupt",
                displayName = "OpenCode Worker",
                agentKind = AgentKind.OPENCODE,
                modelId = "gpt-5.3",
                capabilities = TeamProviderCapabilities(
                    supportsReadOnly = true,
                    supportsWorktree = true,
                    supportsSteer = true,
                    supportsQueue = true,
                    supportsInterrupt = false,
                    supportsMultiHop = true,
                ),
            ),
        )
        val orchestrator = TeamOrchestrator(FakeDirectory(profiles), driver)
        orchestrator.registerRootSession("root", AgentKind.CLAUDE, "claude-opus-4-6")

        val codexChild = orchestrator.handleMcpToolCall(
            callerSessionId = "root",
            toolName = TeamOrchestrator.TOOL_CREATE_CHILD_AGENT,
            arguments = buildJsonObject {
                put("profile_id", "codex-no-steer")
                put("task", "Build module")
            },
        ).structured!!["session_id"]!!.jsonPrimitive.content

        val steerResp = orchestrator.handleMcpToolCall(
            callerSessionId = "root",
            toolName = TeamOrchestrator.TOOL_SEND_TO_AGENT,
            arguments = buildJsonObject {
                put("agent_id", codexChild)
                put("message", "Focus on parser")
                put("mode", "steer")
            },
        )
        assertTrue(steerResp.ok)
        assertEquals(TeamDeliveryMode.QUEUE, driver.delivered.last().mode)
        assertEquals("STEER", steerResp.structured!!["requested_mode"]!!.jsonPrimitive.content)
        assertEquals("QUEUE", steerResp.structured!!["effective_mode"]!!.jsonPrimitive.content)
        assertTrue(steerResp.structured!!["guidance"]!!.jsonPrimitive.content.contains("fell back to queue"))

        val ocChild = orchestrator.handleMcpToolCall(
            callerSessionId = "root",
            toolName = TeamOrchestrator.TOOL_CREATE_CHILD_AGENT,
            arguments = buildJsonObject {
                put("profile_id", "opencode-no-interrupt")
                put("task", "Run analysis")
            },
        ).structured!!["session_id"]!!.jsonPrimitive.content

        val interruptResp = orchestrator.handleMcpToolCall(
            callerSessionId = "root",
            toolName = TeamOrchestrator.TOOL_SEND_TO_AGENT,
            arguments = buildJsonObject {
                put("agent_id", ocChild)
                put("message", "Stop and switch")
                put("mode", "interrupt")
            },
        )
        assertTrue(interruptResp.ok)
        assertEquals(TeamDeliveryMode.QUEUE, driver.delivered.last().mode)
        assertEquals("INTERRUPT", interruptResp.structured!!["requested_mode"]!!.jsonPrimitive.content)
        assertEquals("QUEUE", interruptResp.structured!!["effective_mode"]!!.jsonPrimitive.content)
        assertTrue(interruptResp.structured!!["guidance"]!!.jsonPrimitive.content.contains("does not support interrupt"))
    }

    @Test
    fun childCompletionWakeMessageAndTreeStatusExposeObservabilityMetadata() = runBlocking {
        val driver = FakeDriver()
        val orchestrator = TeamOrchestrator(FakeDirectory(defaultProfiles), driver)
        orchestrator.registerRootSession("root", AgentKind.CLAUDE, "claude-opus-4-6")

        val c1 = orchestrator.handleMcpToolCall(
            callerSessionId = "root",
            toolName = TeamOrchestrator.TOOL_CREATE_CHILD_AGENT,
            arguments = buildJsonObject {
                put("profile_id", "claude-reviewer")
                put("name", "Security Auditor")
                put("task", "Audit auth flow")
                put("read_only", true)
                put("workspace", "/repo/wt-auth")
            },
        ).structured!!["session_id"]!!.jsonPrimitive.content

        val c2 = orchestrator.handleMcpToolCall(
            callerSessionId = "root",
            toolName = TeamOrchestrator.TOOL_CREATE_CHILD_AGENT,
            arguments = buildJsonObject {
                put("profile_id", "codex-worker")
                put("name", "Test Writer")
                put("task", "Add unit tests")
            },
        ).structured!!["session_id"]!!.jsonPrimitive.content

        val activeTree = orchestrator.handleMcpToolCall(
            callerSessionId = "root",
            toolName = TeamOrchestrator.TOOL_GET_AGENT_STATUS,
            arguments = buildJsonObject {},
        )
        assertTrue(activeTree.ok)
        assertEquals(2, activeTree.structured!!["active_children"]!!.jsonPrimitive.content.toInt())
        assertEquals(0, activeTree.structured!!["terminal_children"]!!.jsonPrimitive.content.toInt())
        assertEquals(
            TeamOrchestrator.STATUS_ACTIVE_GUIDANCE,
            activeTree.structured!!["guidance"]!!.jsonPrimitive.content,
        )

        orchestrator.onChildTurnFinished(c1, TeamSessionStatus.COMPLETED, "No vulnerabilities found")
        val wakeMsg = driver.delivered.single().message
        assertTrue(wakeMsg.contains("[Team Child Update]"))
        assertTrue(wakeMsg.contains("title=Security Auditor"))
        assertTrue(wakeMsg.contains("agent=CLAUDE/claude-sonnet-4-6"))
        assertTrue(wakeMsg.contains("turns=1"))
        assertTrue(wakeMsg.contains("read_only=true"))
        assertTrue(wakeMsg.contains("worktree=/repo/wt-auth"))
        assertTrue(wakeMsg.contains("No vulnerabilities found"))

        val partialTree = orchestrator.handleMcpToolCall(
            callerSessionId = "root",
            toolName = TeamOrchestrator.TOOL_GET_AGENT_STATUS,
            arguments = buildJsonObject {},
        )
        assertEquals(1, partialTree.structured!!["active_children"]!!.jsonPrimitive.content.toInt())
        assertEquals(1, partialTree.structured!!["terminal_children"]!!.jsonPrimitive.content.toInt())

        orchestrator.onChildTurnFinished(c2, TeamSessionStatus.COMPLETED, "All tests pass")
        val doneTree = orchestrator.handleMcpToolCall(
            callerSessionId = "root",
            toolName = TeamOrchestrator.TOOL_GET_AGENT_STATUS,
            arguments = buildJsonObject {},
        )
        assertEquals(0, doneTree.structured!!["active_children"]!!.jsonPrimitive.content.toInt())
        assertEquals(2, doneTree.structured!!["terminal_children"]!!.jsonPrimitive.content.toInt())
        assertTrue(doneTree.structured!!["guidance"] == null)
    }
}
