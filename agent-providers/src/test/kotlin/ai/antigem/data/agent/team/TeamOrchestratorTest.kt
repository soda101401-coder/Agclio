package ai.antigem.data.agent.team

import ai.antigem.domain.model.AgentKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TeamOrchestratorTest {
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

    private class FakeControlBridge : TeamControlBridge {
        var nativeObservationUnavailable = false
        var rootAdmission: suspend (JSONObject, JSONObject) -> JSONObject? = { _, receipt -> receipt }
        var childAdmission: (JSONObject) -> JSONObject = { it }
        val admissions = mutableListOf<JSONObject>()
        val finished = mutableListOf<Pair<String, String>>()
        var statusUnavailable = false
        private val statusRows = linkedMapOf<String, JSONObject>()
        private val nodes = linkedMapOf<String, String?>() // sessionId -> parentSessionId
        private val epochs = mutableMapOf<String, String>()
        private val pendingCallers = mutableMapOf<String, String>()

        private fun isStrictDescendant(ancestor: String, target: String): Boolean {
            var cur = nodes[target]
            while (cur != null) {
                if (cur == ancestor) return true
                cur = nodes[cur]
            }
            return false
        }

        private fun postOrder(rootId: String): List<String> {
            val out = mutableListOf<String>()
            fun dfs(id: String) {
                nodes.entries.filter { it.value == id }.forEach { dfs(it.key) }
                out += id
            }
            dfs(rootId)
            return out
        }

        override suspend fun admission(body: JSONObject): JSONObject? {
            admissions += body
            return when (body.getString("action")) {
                "register_root" -> {
                    val node = body.getJSONObject("node")
                    val id = node.getString("session_id")
                    nodes[id] = null
                    epochs[id] = node.optString("binding_epoch", "ep-1")
                    val receipt = JSONObject().put("ok", true).put("node", node.put("native_owner", body.getJSONObject("owner")))
                    statusRows[id] = node
                    rootAdmission(body, receipt)
                }
                "reserve" -> {
                    pendingCallers[body.getString("attempt_id")] = body.getString("caller")
                    JSONObject().put("replayed", false)
                }
                "commit" -> {
                    val attemptId = body.getString("attempt_id")
                    val sid = body.getJSONObject("owner").getString("conversationId")
                    val caller = pendingCallers.remove(attemptId)
                    nodes[sid] = caller
                    epochs[sid] = body.optString("epoch", "ep-1")
                    val root = generateSequence(sid) { nodes[it] }.last()
                    val row = JSONObject().put("session_id", sid)
                        .put("root_session_id", root).put("parent_session_id", caller)
                        .put("binding_epoch", body.getString("epoch")).put("native_owner", body.getJSONObject("owner"))
                        .put("status", "PENDING").put("turn_count", 0)
                    statusRows[sid] = JSONObject(row.toString())
                    childAdmission(JSONObject().put("node", row)
                        .put("attempt", JSONObject().put("attemptId", attemptId).put("state", "prepared")))
                }
                "refuse" -> {
                    pendingCallers.remove(body.getString("attempt_id"))
                    JSONObject().put("ok", true)
                }
                "enqueue_send" -> {
                    val caller = body.getString("caller")
                    val target = body.getString("target")
                    val epoch = body.optString("epoch")
                    if (epochs[caller] != epoch || epochs[target] != epoch || !isStrictDescendant(caller, target)) {
                        return null
                    }
                    JSONObject().put("ok", true).put("mode", body.getString("mode"))
                }
                "status" -> {
                    val caller = body.getString("caller")
                    val epoch = body.getString("epoch")
                    if (statusUnavailable || caller !in nodes || epochs[caller] != epoch) return null
                    val root = generateSequence(caller) { nodes[it] }.last()
                    val rows = JSONArray()
                    for ((id, value) in statusRows) {
                        if (value.optString("root_session_id") != root || epochs[id] != epoch) continue
                        val row = JSONObject(value.toString())
                        rows.put(row)
                    }
                    val target = body.optString("target", caller)
                    val active = nodes.keys.any { id ->
                        isStrictDescendant(target, id) && statusRows[id]?.optString("status") !in terminalStates
                    } || pendingCallers.values.any { it == target || isStrictDescendant(target, it) }
                    JSONObject().put("rootSessionId", root).put("nodes", rows).put("hasActiveDescendants", active)
                }
                "resolve_cancel" -> {
                    val caller = body.getString("caller")
                    val target = body.getString("target")
                    val epoch = body.optString("epoch")
                    if (target !in nodes || epochs[caller] != epoch || epochs[target] != epoch || !isStrictDescendant(caller, target)) {
                        return null
                    }
                    val ids = JSONArray()
                    postOrder(target).forEach { ids.put(it) }
                    JSONObject().put("sessionIds", ids)
                }
                else -> null
            }
        }

        private val terminalStates = setOf("COMPLETED", "FAILED", "CANCELLED", "INTERRUPTED")

        override suspend fun observeNodePhase(
            sessionId: String, status: TeamSessionStatus, summary: String?, triggeredBy: String?,
        ): ai.antigem.data.local.TeamControlNode? {
            if (nativeObservationUnavailable) return null
            val row = statusRows[sessionId] ?: return null
            val prior = row.optString("status")
            if (prior in terminalStates) return null
            if (prior != "CANCEL_REQUESTED" || status == TeamSessionStatus.UNCONFIRMED) {
                row.put("status", status.toControlNodeStatus().name)
                if (summary != null) row.put("last_summary", summary)
            }
            return ai.antigem.data.local.TeamControlNode.fromJson(row)
        }

        override suspend fun observeTurnFinished(
            sessionId: String, status: TeamSessionStatus, summary: String,
        ): ai.antigem.data.local.TeamControlNode? {
            if (nativeObservationUnavailable) return null
            val row = statusRows[sessionId] ?: return null
            if (row.optString("status") in terminalStates && row.optString("status") != "INTERRUPTED") return null
            val waiting = nodes.keys.any { id ->
                isStrictDescendant(sessionId, id) && statusRows[id]?.optString("status") !in terminalStates
            }
            val effective = if (status == TeamSessionStatus.COMPLETED && waiting) TeamSessionStatus.IDLE else status
            row.put("status", effective.toControlNodeStatus().name)
                .put("last_summary", summary).put("turn_count", row.optInt("turn_count") + 1)
            if (effective.isTerminal) finished += sessionId to summary
            return ai.antigem.data.local.TeamControlNode.fromJson(row)
        }
    }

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
            val id = "child-$counter"
            return TeamSpawnedSession(
                sessionId = id,
                worktreePath = request.worktreePath,
                initialStatus = TeamSessionStatus.RUNNING,
                nativeOwner = TeamNativeOwner("profile", request.profile.agentKind.name.lowercase(), id, "rt-1"),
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

    private suspend fun TeamOrchestrator.regRoot(
        id: String,
        kind: AgentKind = AgentKind.CODEX,
        model: String = "model",
        title: String = "Main",
        epoch: String = "ep-$id",
    ) = registerRootSession(
        sessionId = id,
        agentKind = kind,
        modelId = model,
        title = title,
        receiptScope = teamReceiptScope("profile", "runtime", "/work", id),
        bindingEpoch = epoch,
        nativeOwner = TeamNativeOwner("profile", kind.name.lowercase(), id, "rt-1"),
    )

    private suspend fun TeamOrchestrator.subtree(rootId: String): List<TeamSessionNode> =
        callbackBindings().filter { it.rootSessionId == rootId }.sortedBy { it.createdAtMs }
    @Test fun rootIsAbsentUntilExactRustAdmissionAndNeverStartsATurn() = runBlocking {
        val reachedRust = CompletableDeferred<Unit>()
        val releaseReceipt = CompletableDeferred<Unit>()
        val bridge = FakeControlBridge().apply {
            rootAdmission = { _, reply ->
                reachedRust.complete(Unit)
                releaseReceipt.await()
                reply
            }
        }
        val team = TeamOrchestrator(FakeDirectory(defaultProfiles), FakeDriver(), controlPlane = bridge)
        val enrollment = async { team.regRoot("root") }

        withTimeout(5_000) { reachedRust.await() }
        assertTrue(team.callbackBindings().isEmpty())
        assertFalse(team.handleMcpToolCall("root", "list_profiles", buildJsonObject {}).ok)

        releaseReceipt.complete(Unit)
        val enrolled = withTimeout(5_000) { enrollment.await() }
        assertEquals(TeamSessionStatus.IDLE, enrolled.status)
        assertEquals(listOf(enrolled), team.callbackBindings())
    }
    @Test fun rejectedMismatchedOrRetiredRootDoesNotPublishOrRetry() = runBlocking {
        val bridge = FakeControlBridge()
        val team = TeamOrchestrator(FakeDirectory(defaultProfiles), FakeDriver(), controlPlane = bridge)
        bridge.rootAdmission = { _, _ -> null }
        assertTrue(runCatching { team.regRoot("rejected") }.isFailure)
        bridge.rootAdmission = { _, reply ->
            reply.getJSONObject("node").getJSONObject("native_owner").put("runtimeId", "wrong")
            reply
        }
        assertTrue(runCatching { team.regRoot("other-owner") }.isFailure)
        var ownerLive = true
        bridge.rootAdmission = { _, receipt -> ownerLive = false; receipt }
        assertTrue(runCatching {
            team.registerRootSession("late", AgentKind.CODEX, "model", receiptScope = "scope", bindingEpoch = "epoch",
                nativeOwner = TeamNativeOwner("profile", "codex", "late", "rt-1"),
                ownerIsCurrent = { ownerLive })
        }.isFailure)
        assertTrue(team.callbackBindings().isEmpty())
        assertEquals(3, bridge.admissions.count { it.getString("action") == "register_root" })
    }
    @Test fun mismatchedRustChildReceiptAbandonsPreparationWithoutFirstTurn() = runBlocking {
        var firstTurns = 0
        var abandoned = 0
        val driver = object : TeamSessionDriver {
            override suspend fun spawnChild(request: TeamChildSpawnRequest) = TeamSpawnedSession(
                "child", initialStatus = TeamSessionStatus.PENDING,
                nativeOwner = TeamNativeOwner("profile", "codex", "child", "rt-1"),
                start = { firstTurns++ }, abandon = { abandoned++ },
            )
            override suspend fun deliverMessage(sessionId: String, message: String, mode: TeamDeliveryMode) = false
            override suspend fun cancelSession(sessionId: String, reason: String?) = false
        }
        val bridge = FakeControlBridge().apply {
            childAdmission = { receipt ->
                receipt.getJSONObject("node").put("binding_epoch", "another-epoch")
                receipt
            }
        }
        val team = TeamOrchestrator(FakeDirectory(defaultProfiles), driver, controlPlane = bridge)
        team.regRoot("root")
        val dispatch = team.handleMcpToolCall("root", TeamOrchestrator.TOOL_CREATE_CHILD_AGENT,
            buildJsonObject { put("profile_id", "codex-worker"); put("prompt", "Review") })
        assertFalse(dispatch.ok)
        assertEquals(0, firstTurns)
        assertEquals(1, abandoned)
        assertEquals(listOf("root"), team.callbackBindings().map { it.sessionId })
        assertEquals(1, bridge.admissions.count { it.getString("action") == "commit" })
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
                    nativeOwner = TeamNativeOwner("profile", "codex", "native-child", "rt-1"),
                )
            }
            override suspend fun deliverMessage(sessionId: String, message: String, mode: TeamDeliveryMode) = false
            override suspend fun cancelSession(sessionId: String, reason: String?) = false
        }
        val team = TeamOrchestrator(FakeDirectory(defaultProfiles), driver, controlPlane = FakeControlBridge())
        team.regRoot("root", AgentKind.CODEX, "model")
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
        assertTrue(team.callbackBindings().none { it.sessionId == "native-child" })
    }
    @Test fun nestedDelegationTransitionsParentToIdleUntilDescendantsComplete() = runBlocking {
        var now = 100L
        val driver = FakeDriver()
        val orchestrator = TeamOrchestrator(
            directory = FakeDirectory(defaultProfiles),
            driver = driver,
            clockMs = { now += 10; now },
            controlPlane = FakeControlBridge(),
        )
        orchestrator.regRoot("root-1", AgentKind.CLAUDE, "claude-opus-4-6")
        val c1 = orchestrator.handleMcpToolCall("root-1", TeamOrchestrator.TOOL_CREATE_CHILD_AGENT, buildJsonObject {
            put("profile_id", "codex-worker")
            put("prompt", "Lead sub-task")
            put("idempotency_key", "root-child-1")
        })
        assertTrue(c1.ok)
        val childId = c1.structured!!["session_id"]!!.jsonPrimitive.content

        val gc1 = orchestrator.handleMcpToolCall(childId, TeamOrchestrator.TOOL_CREATE_CHILD_AGENT, buildJsonObject {
            put("profile_id", "claude-reviewer")
            put("prompt", "Grandchild work")
            put("idempotency_key", "nested-gc-1")
        })
        assertTrue(gc1.ok)
        val grandchildId = gc1.structured!!["session_id"]!!.jsonPrimitive.content
        assertTrue(orchestrator.hasActiveDescendants(childId))

        // Depth-1 child finishes its turn while grandchild is active -> moves to IDLE and does NOT wake root-1.
        orchestrator.onChildTurnFinished(childId, TeamSessionStatus.COMPLETED, "Waiting on grandchild")
        val idleChild = orchestrator.subtree("root-1").single { it.sessionId == childId }
        assertEquals(TeamSessionStatus.IDLE, idleChild.status)
        assertEquals("Waiting on grandchild", idleChild.lastSummary)
        assertEquals(1, idleChild.turnCount)
        assertTrue(driver.delivered.isEmpty())

        // Grandchild completion publishes evidence; only a claimed Rust batch may wake its parent.
        orchestrator.onChildTurnFinished(grandchildId, TeamSessionStatus.COMPLETED, "Grandchild report")
        assertFalse(orchestrator.hasActiveDescendants(childId))
        assertTrue(driver.delivered.isEmpty())
        assertTrue(orchestrator.deliverCoalescedWakeup(childId, "Rust batch: Grandchild report"))
        assertEquals(childId, driver.delivered.single().sessionId)
        assertEquals("Rust batch: Grandchild report", driver.delivered.single().message)

        // Depth-1 parent resumes and completes with no active descendants -> moves to COMPLETED and wakes root-1.
        orchestrator.markChildRunning(childId)
        assertEquals(TeamSessionStatus.RUNNING, orchestrator.subtree("root-1").single { it.sessionId == childId }.status)
        orchestrator.onChildTurnFinished(childId, TeamSessionStatus.COMPLETED, "Final synthesized summary")
        assertEquals(TeamSessionStatus.COMPLETED, orchestrator.subtree("root-1").single { it.sessionId == childId }.status)
        assertEquals(1, driver.delivered.size)
        assertTrue(orchestrator.deliverCoalescedWakeup("root-1", "Rust batch: Final synthesized summary"))
        assertEquals("root-1", driver.delivered.last().sessionId)
        assertEquals("Rust batch: Final synthesized summary", driver.delivered.last().message)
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
        val bridge = FakeControlBridge()
        val orchestrator = TeamOrchestrator(
            directory = FakeDirectory(defaultProfiles),
            driver = driver,
            clockMs = { now += 10; now },
            controlPlane = bridge,
        )

        orchestrator.regRoot("root-1", AgentKind.CLAUDE, "claude-opus-4-6", "Lead")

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

        // 3. send_to_agent (queued via Rust admission)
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
        assertTrue(bridge.admissions.any { it.getString("action") == "enqueue_send" && it.getString("target") == childId })

        // 4. get_agent_status (single + full tree)
        val singleStatus = orchestrator.handleMcpToolCall(
            callerSessionId = "root-1",
            toolName = TeamOrchestrator.TOOL_GET_AGENT_STATUS,
            arguments = buildJsonObject { put("target_session_id", childId) },
        )
        assertTrue(singleStatus.ok)
        // Rust has only committed preparation; no native running receipt exists yet.
        assertEquals("PENDING", singleStatus.structured!!["status"]!!.jsonPrimitive.content)
        assertEquals("PENDING", orchestrator.subtree("root-1").last().status.name)
        assertFalse(singleStatus.structured!!.containsKey("native_owner"))
        assertFalse(singleStatus.structured!!.containsKey("binding_epoch"))
        bridge.statusUnavailable = true
        assertFalse(orchestrator.handleMcpToolCall("root-1", TeamOrchestrator.TOOL_GET_AGENT_STATUS, buildJsonObject {}).ok)
        bridge.statusUnavailable = false

        val treeStatus = orchestrator.handleMcpToolCall(
            callerSessionId = "root-1",
            toolName = TeamOrchestrator.TOOL_GET_AGENT_STATUS,
            arguments = buildJsonObject {},
        )
        assertTrue(treeStatus.ok)
        assertEquals(2, treeStatus.structured!!["sessions"]!!.jsonArray.size)
        assertEquals(listOf("root-1", "child-1"), orchestrator.subtree("root-1").map { it.sessionId })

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
        assertEquals(TeamSessionStatus.CANCEL_REQUESTED, orchestrator.subtree("root-1").last().status)
    }
    @Test
    fun rejectsUnauthorizedCrossTreeAndUpwardAccess() = runBlocking {
        val driver = FakeDriver()
        val orchestrator = TeamOrchestrator(FakeDirectory(defaultProfiles), driver, controlPlane = FakeControlBridge())

        orchestrator.regRoot("root-A", AgentKind.CLAUDE, "claude-opus-4-6")
        orchestrator.regRoot("root-B", AgentKind.CODEX, "gpt-5.3-codex")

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

        // child-1 cannot cancel its own parent root-A, though it can read own tree status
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
            controlPlane = FakeControlBridge(),
        )

        orchestrator.regRoot("root-1", AgentKind.CLAUDE, "claude-opus-4-6")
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

        val byId = orchestrator.subtree("root-1").associateBy { it.sessionId }
        assertEquals(TeamSessionStatus.IDLE, byId["root-1"]?.status)
        assertEquals(TeamSessionStatus.CANCEL_REQUESTED, byId["child-1"]?.status)
        assertEquals(TeamSessionStatus.CANCEL_REQUESTED, byId["child-2"]?.status)
    }
    @Test
    fun onChildTurnFinishedReportsOnceWithoutDirectWakeWhenBridgeIsUnavailable() = runBlocking {
        val driver = FakeDriver()
        val bridge = FakeControlBridge().apply { statusUnavailable = true }
        val orchestrator = TeamOrchestrator(
            directory = FakeDirectory(defaultProfiles),
            driver = driver,
            guardrails = TeamGuardrails(summaryMaxChars = 30),
            controlPlane = bridge,
        )

        orchestrator.regRoot("root-1", AgentKind.CLAUDE, "claude-opus-4-6")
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

        val child = orchestrator.subtree("root-1").first { it.sessionId == "child-1" }
        assertEquals(TeamSessionStatus.COMPLETED, child.status)
        assertTrue(child.lastSummary.length <= 30)
        assertTrue(child.lastSummary.endsWith("…"))

        assertTrue(driver.delivered.isEmpty())
        assertEquals(listOf("child-1" to child.lastSummary), bridge.finished)
        assertEquals(TeamResultDelivery.UNCONFIRMED, child.attempt?.delivery)
        assertTrue(orchestrator.deliverCoalescedWakeup("root-1", "Rust replay: ${child.lastSummary}"))
        assertEquals("Rust replay: ${child.lastSummary}", driver.delivered.single().message)
    }
    @Test
    fun retiringRootPreservesLastConfirmedChildStatusWithoutChangingProtocolFailure() = runBlocking {
        var now = 1_000L
        val orchestrator = TeamOrchestrator(FakeDirectory(defaultProfiles), FakeDriver(), clockMs = { now }, controlPlane = FakeControlBridge())
        orchestrator.regRoot("root", AgentKind.CODEX, "codex")
        val child = orchestrator.handleMcpToolCall("root", TeamOrchestrator.TOOL_CREATE_CHILD_AGENT,
            buildJsonObject { put("profile_id", "codex-worker"); put("prompt", "Review the task") })
        val id = child.structured!!["session_id"]!!.jsonPrimitive.content
        now = 2_000
        orchestrator.markChildPhase(id, TeamSessionStatus.WAITING_INPUT)
        now = 3_000
        orchestrator.closeRoot("root")

        val closed = orchestrator.callbackBindings().single { it.sessionId == id }
        assertEquals(TeamSessionStatus.FAILED, closed.status)
        assertEquals(TeamStatusReceipt(TeamSessionStatus.WAITING_INPUT, 2_000), closed.unconfirmedReceipt)
        // Terminal details from the old attempt cannot wake the closed parent.
        now = 4_000
        orchestrator.onChildTurnFinished(id, TeamSessionStatus.COMPLETED, "Old run finished")
        val ended = orchestrator.callbackBindings().single { it.sessionId == id }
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
        val orchestrator = TeamOrchestrator(FakeDirectory(defaultProfiles), driver, controlPlane = FakeControlBridge())
        orchestrator.regRoot("root", AgentKind.CODEX, "codex")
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
            val retired = orchestrator.callbackBindings().single { it.sessionId == id }
            assertEquals(TeamSessionStatus.FAILED, retired.status)
            assertEquals(TeamStatusReceipt(TeamSessionStatus.PENDING, retired.unconfirmedReceipt?.observedAtMs ?: 0L), retired.unconfirmedReceipt)
            accepted.complete(true)
            assertFalse(result.await().ok)
            assertEquals(retired, orchestrator.callbackBindings().single { it.sessionId == id })
            assertTrue(driver.delivered.isEmpty())
        }
    }

    @Test
    fun retiringRootWithoutConfirmedCancellationDoesNotClaimAChildExited() = runBlocking {
        val orchestrator = TeamOrchestrator(FakeDirectory(defaultProfiles), FakeDriver(), controlPlane = FakeControlBridge())
        orchestrator.regRoot("root", AgentKind.CODEX, "codex")
        val child = orchestrator.handleMcpToolCall("root", TeamOrchestrator.TOOL_CREATE_CHILD_AGENT,
            buildJsonObject { put("profile_id", "codex-worker"); put("prompt", "Review the task") })
        val id = child.structured!!["session_id"]!!.jsonPrimitive.content
        orchestrator.closeRoot("root", includeChildren = false)
        val snapshot = orchestrator.callbackBindings().single { it.sessionId == id }
        assertEquals(TeamSessionStatus.PENDING, snapshot.status)
        assertEquals(TeamSessionStatus.PENDING, snapshot.unconfirmedReceipt?.status)
        assertEquals(null, snapshot.endReceiptAfterClose)
    }

    @Test
    fun verifiedLatePhaseRefreshesLastReceiptWithoutOverridingCancelOrWakingReplacementRoot() = runBlocking {
        var now = 1_000L
        val driver = FakeDriver()
        val orchestrator = TeamOrchestrator(FakeDirectory(defaultProfiles), driver, clockMs = { now }, controlPlane = FakeControlBridge())
        orchestrator.regRoot("root", AgentKind.CODEX, "codex", epoch = "ep-old")
        val child = orchestrator.handleMcpToolCall("root", TeamOrchestrator.TOOL_CREATE_CHILD_AGENT,
            buildJsonObject { put("profile_id", "codex-worker"); put("prompt", "Review the task") })
        val id = child.structured!!["session_id"]!!.jsonPrimitive.content
        orchestrator.handleMcpToolCall("root", TeamOrchestrator.TOOL_CANCEL_AGENT,
            buildJsonObject { put("target_session_id", id) })
        orchestrator.closeRoot("root", includeChildren = false)
        now = 2_000
        orchestrator.markChildPhase(id, TeamSessionStatus.WAITING_INPUT)
        val status = orchestrator.callbackBindings().single { it.sessionId == id }
        assertEquals(TeamSessionStatus.CANCEL_REQUESTED, status.status)
        assertEquals(TeamStatusReceipt(TeamSessionStatus.CANCEL_REQUESTED, 2_000), status.unconfirmedReceipt)

        orchestrator.regRoot("root", AgentKind.CODEX, "codex", epoch = "ep-new")
        now = 3_000
        orchestrator.onChildTurnFinished(id, TeamSessionStatus.CANCELLED, "Confirmed")
        assertEquals(TeamSessionStatus.CANCELLED, orchestrator.callbackBindings().single { it.sessionId == id }.status)
        orchestrator.markChildRunning(id)
        orchestrator.markChildPhase(id, TeamSessionStatus.WAITING_INPUT)
        assertEquals(TeamSessionStatus.CANCELLED, orchestrator.callbackBindings().single { it.sessionId == id }.status)
        assertEquals("ep-new", orchestrator.callbackBindings().single { it.sessionId == "root" }.bindingEpoch)
        assertTrue(driver.delivered.isEmpty())
    }

    @Test
    fun createChildIncludesAntiPollingGuidance() = runBlocking {
        val orchestrator = TeamOrchestrator(FakeDirectory(defaultProfiles), FakeDriver(), controlPlane = FakeControlBridge())
        orchestrator.regRoot("root", AgentKind.CODEX, "codex")
        val created = orchestrator.handleMcpToolCall("root", TeamOrchestrator.TOOL_CREATE_CHILD_AGENT,
            buildJsonObject { put("profile_id", "codex-worker"); put("prompt", "Inspect code") })
        assertTrue(created.ok)
        assertEquals(
            TeamOrchestrator.CREATE_CHILD_GUIDANCE,
            created.structured?.get("guidance")?.jsonPrimitive?.content,
        )
        assertTrue(created.text.contains("Do not poll get_agent_status"))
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
        val orchestrator = TeamOrchestrator(FakeDirectory(profiles), FakeDriver(), controlPlane = FakeControlBridge())
        orchestrator.regRoot("root", AgentKind.CLAUDE, "claude-opus-4-6")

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
        val orchestrator = TeamOrchestrator(FakeDirectory(profiles), driver, controlPlane = FakeControlBridge())
        orchestrator.regRoot("root", AgentKind.CODEX, "gpt-5.3-codex")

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
        val orchestrator = TeamOrchestrator(FakeDirectory(defaultProfiles), driver, controlPlane = FakeControlBridge())
        orchestrator.regRoot("root", AgentKind.CLAUDE, "claude-opus-4-6")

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
    fun rustGraphStatusExposesSettledAndActiveCounts() = runBlocking {
        val driver = FakeDriver()
        val orchestrator = TeamOrchestrator(FakeDirectory(defaultProfiles), driver, controlPlane = FakeControlBridge())
        orchestrator.regRoot("root", AgentKind.CLAUDE, "claude-opus-4-6")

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
        assertTrue(driver.delivered.isEmpty())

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
