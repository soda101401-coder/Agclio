package ai.antigem.data.agent.team

import ai.antigem.domain.model.AgentKind
import ai.antigem.data.local.TeamControlNode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONObject

/**
 * Android-side Team execution adapter. Rust owns admissions and the UI graph;
 * these local records guard delivery to the prepared platform callbacks.
 */
internal class TeamOrchestrator(
    private val directory: TeamProfileDirectory,
    private val driver: TeamSessionDriver,
    private val guardrails: TeamGuardrails = TeamGuardrails(),
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val controlPlane: TeamControlBridge,
) {
    private val registryMutex = Mutex()
    private val sessionLanes = ConcurrentHashMap<String, Mutex>()
    private val nodes = LinkedHashMap<String, TeamSessionNode>()
    // Slots include claims whose provider is still preparing outside the registry lock.
    private val preparing = HashMap<DelegationKey, Preparation>()
    private data class Preparation(val caller: TeamSessionNode, val attemptId: String)

    private data class DelegationKey(
        val caller: String,
        val profile: String,
        val prompt: String,
        val path: String?,
        val readOnly: Boolean,
        val idempotencyKey: String?,
        val roleInstructions: String?,
        val handoffContext: String? = null,
    )
    // Local platform callback registrations, not a second live graph Flow.
    internal suspend fun callbackBindings(): List<TeamSessionNode> = registryMutex.withLock {
        nodes.values.sortedBy { it.createdAtMs }
    }

    suspend fun hasActiveDescendants(sessionId: String): Boolean {
        val binding = registryMutex.withLock {
            val child = nodes[sessionId] ?: return@withLock null
            val root = nodes[child.rootSessionId]?.takeUnless { it.status.isTerminal } ?: return@withLock null
            root.rootSessionId to checkNotNull(root.bindingEpoch)
        } ?: return false
        val reply = controlPlane.admission(JSONObject().put("action", "status")
            .put("caller", binding.first).put("epoch", binding.second).put("target", sessionId))
        // An unavailable authority does not prove that a running native child can be retired.
        return reply?.takeIf { it.optString("rootSessionId") == binding.first }
            ?.opt("hasActiveDescendants") as? Boolean ?: true
    }

    suspend fun registerRootSession(
        sessionId: String,
        agentKind: AgentKind,
        modelId: String,
        title: String = "Main",
        receiptScope: String? = null,
        bindingEpoch: String? = null,
        nativeOwner: TeamNativeOwner? = null,
        ownerIsCurrent: () -> Boolean = { true },
    ): TeamSessionNode {
        require(sessionId.isNotBlank()) { "sessionId must not be blank" }
        val owner = checkNotNull(nativeOwner) { "Missing exact native Team root owner" }
        val epoch = checkNotNull(bindingEpoch) { "Missing native Team root binding" }
        val now = clockMs()
        // Admission enrolls a host callback. It does not start a native turn.
        val node = TeamSessionNode(
            sessionId = sessionId,
            parentSessionId = null,
            rootSessionId = sessionId,
            depth = 0,
            profileId = "root",
            agentKind = agentKind,
            modelId = modelId,
            title = title.ifBlank { "Main" },
            worktreePath = null,
            readOnly = false,
            status = TeamSessionStatus.IDLE,
            lastSummary = "",
            turnCount = 0,
            createdAtMs = now,
            updatedAtMs = now,
            receiptScope = checkNotNull(receiptScope),
            bindingEpoch = epoch,
            nativeOwner = owner,
        )
        val payload = JSONObject().put("action", "register_root").put("owner", owner.toNativeJson())
            .put("receipt_scope", receiptScope)
            .put("node", JSONObject(node.toJson().toString()).put("binding_epoch", epoch))
        val receipt = controlPlane.admission(payload)?.optJSONObject("node")
        check(receipt.matchesAdmission(sessionId, sessionId, parentId = null, epoch, owner, TeamSessionStatus.IDLE)) {
            "Rust Team root registration was not confirmed"
        }
        return registryMutex.withLock {
            val previous = nodes[sessionId]
            check(ownerIsCurrent() && (previous == null || previous.status.isTerminal && previous.bindingEpoch != epoch)) {
                "Team root owner changed during admission"
            }
            nodes[sessionId] = node
            node
        }
    }

    private fun JSONObject?.matchesAdmission(
        sessionId: String,
        rootId: String,
        parentId: String?,
        epoch: String,
        owner: TeamNativeOwner,
        status: TeamSessionStatus,
    ): Boolean {
        val row = this ?: return false
        val native = row.optJSONObject("native_owner") ?: return false
        fun value(json: JSONObject, key: String) = if (json.isNull(key)) null else json.optString(key)
        return row.optString("session_id") == sessionId && row.optString("root_session_id") == rootId &&
            value(row, "parent_session_id") == parentId && row.optString("binding_epoch") == epoch &&
            row.optString("status") == status.name && value(native, "profile") == owner.profile &&
            value(native, "provider") == owner.provider && value(native, "conversationId") == owner.conversationId &&
            value(native, "runtimeId") == owner.runtimeId && value(native, "generation") == owner.generation &&
            value(native, "executionId") == owner.executionId
    }

    suspend fun markChildRunning(id: String, attemptId: String? = null) =
        markChildPhase(id, TeamSessionStatus.RUNNING, attemptId)

    suspend fun markChildPhase(id: String, phase: TeamSessionStatus, attemptId: String? = null) {
        if (phase.isTerminal) return
        val owner = currentChild(id, attemptId) ?: return
        if (owner.status == phase && owner.unconfirmedReceipt == null) return
        val receipt = controlPlane.observeNodePhase(id, phase) ?: return
        applyNativeObservation(owner, receipt)
    }

    suspend fun markChildNotStarted(id: String, attemptId: String?) {
        val owner = currentChild(id, attemptId) ?: return
        // No accepted native turn was observed; Rust retains an uncertain receipt.
        val receipt = controlPlane.observeNodePhase(id, TeamSessionStatus.UNCONFIRMED) ?: return
        applyNativeObservation(owner, receipt)
    }

    private suspend fun currentChild(id: String, attemptId: String?): TeamSessionNode? =
        registryMutex.withLock {
            nodes[id]?.takeIf {
                it.parentSessionId != null && (attemptId == null || it.attempt?.attemptId == attemptId)
            }
        }

    /** The local map binds native callbacks. A business phase enters it only after Rust confirms it. */
    private suspend fun applyNativeObservation(owner: TeamSessionNode, receipt: TeamControlNode): TeamSessionStatus? =
        registryMutex.withLock {
            val current = nodes[owner.sessionId] ?: return@withLock null
            val native = receipt.nativeOwner ?: return@withLock null
            val expected = current.nativeOwner ?: return@withLock null
            if (current.bindingEpoch != owner.bindingEpoch || current.attempt?.attemptId != owner.attempt?.attemptId ||
                receipt.sessionId != current.sessionId || receipt.rootSessionId != current.rootSessionId ||
                receipt.parentSessionId != current.parentSessionId || receipt.bindingEpoch != current.bindingEpoch ||
                native.profile != expected.profile || native.provider != expected.provider ||
                native.conversationId != expected.conversationId || native.runtimeId != expected.runtimeId ||
                native.generation != expected.generation || native.executionId != expected.executionId
            ) return@withLock null
            val phase = receipt.status.toSessionStatus()
            val observedAt = receipt.updatedAtMs.takeIf { it > 0 } ?: clockMs()
            // A late native receipt is useful, but cannot revive a retired platform callback.
            if (current.unconfirmedReceipt != null && current.status.isTerminal) {
                if (phase.isTerminal && current.endReceiptAfterClose == null) {
                    nodes[owner.sessionId] = current.copy(
                        endReceiptAfterClose = TeamStatusReceipt(phase, observedAt),
                    ).observeReceipt(phase, observedAt)
                }
                return@withLock phase
            }
            if (observedAt < current.updatedAtMs) return@withLock current.status
            nodes[owner.sessionId] = current.copy(
                status = phase,
                lastSummary = receipt.lastSummary,
                updatedAtMs = observedAt,
                turnCount = receipt.turnCount,
                unconfirmedReceipt = current.unconfirmedReceipt?.takeUnless { phase.isTerminal }?.let {
                    TeamStatusReceipt(phase, observedAt)
                },
            ).observeReceipt(phase, observedAt,
                if (phase.isTerminal) TeamResultDelivery.UNCONFIRMED else null)
            phase
        }

    suspend fun closeRoot(id: String, includeChildren: Boolean = true) {
        registryMutex.withLock {
            nodes[id]?.takeIf { it.parentSessionId == null } ?: return@withLock false
            nodes.replaceAll { _, node ->
                when {
                    node.status.isTerminal -> node
                    node.sessionId == id -> node.copy(status = TeamSessionStatus.FAILED, updatedAtMs = clockMs())
                    node.rootSessionId != id -> node
                    else -> {
                        // Retiring our binding does not confirm what happened inside the child runtime.
                        val receipt = node.unconfirmedReceipt ?: TeamStatusReceipt(node.status, node.updatedAtMs)
                        if (includeChildren) node.copy(
                            status = TeamSessionStatus.FAILED, updatedAtMs = clockMs(), unconfirmedReceipt = receipt,
                        ) else node.copy(unconfirmedReceipt = receipt)
                    }
                }
            }
            true
        }
        // NativeTeamRuntime closes the exact Rust root through its pinned host.
        // This method retires only local platform callbacks, including on host loss.
    }

    suspend fun handleMcpToolCall(
        callerSessionId: String,
        toolName: String,
        arguments: JsonObject,
        expectedBindingEpoch: String? = null,
    ): TeamToolResult {
        val caller = registryMutex.withLock {
            nodes[callerSessionId]?.takeIf { expectedBindingEpoch == null || it.bindingEpoch == expectedBindingEpoch }
        } ?: return TeamToolResult(ok = false, text = "Unknown caller session or binding")

        return when (toolName) {
            TOOL_LIST_PROFILES -> handleListProfiles(caller, arguments)
            TOOL_CREATE_CHILD_AGENT -> handleCreateChildAgent(caller, arguments)
            TOOL_SEND_TO_AGENT -> handleSendToAgent(caller, arguments)
            TOOL_GET_AGENT_STATUS -> handleGetAgentStatus(caller, arguments)
            TOOL_CANCEL_AGENT -> handleCancelAgent(caller, arguments)
            else -> TeamToolResult(ok = false, text = "Unknown team tool: $toolName")
        }
    }

    suspend fun onChildTurnFinished(
        sessionId: String,
        status: TeamSessionStatus,
        rawSummary: String,
        attemptId: String? = null,
    ) {
        if (!status.isTerminal) return
        laneFor(sessionId).withLock {
            val owner = currentChild(sessionId, attemptId) ?: return@withLock
            // Rust checks the native terminal receipt, decides IDLE vs terminal using its
            // dependency graph, and alone decides whether to notify the parent.
            val receipt = if (status == TeamSessionStatus.UNCONFIRMED) {
                controlPlane.observeNodePhase(sessionId, TeamSessionStatus.UNCONFIRMED)
            } else {
                controlPlane.observeTurnFinished(sessionId, status, clipSummary(rawSummary))
            } ?: return@withLock
            applyNativeObservation(owner, receipt)
        }
    }

    /** Delivers a claimed Rust batch to its native parent; only Rust acknowledges mailbox delivery. */
    suspend fun deliverCoalescedWakeup(
        recipientSessionId: String,
        body: String,
    ): Boolean {
        if (recipientSessionId.isBlank() || body.isBlank()) return false
        return laneFor(recipientSessionId).withLock {
            val parent = registryMutex.withLock {
                nodes[recipientSessionId]?.takeUnless { it.status.isTerminal }
            } ?: return@withLock false
            driver.deliverResult(recipientSessionId, body, parent.bindingEpoch)
        }
    }

    private suspend fun handleListProfiles(caller: TeamSessionNode, arguments: JsonObject): TeamToolResult {
        val rawProvider = arguments.stringArg("provider")
        val providerFilter = if (!rawProvider.isNullOrBlank()) {
            parseAgentKind(rawProvider)
                ?: return TeamToolResult(ok = false, text = "Unknown provider: $rawProvider")
        } else {
            null
        }
        val includeUnavailable = arguments.booleanArg("include_unavailable") ?: false
        val profiles = directory.forSession(caller.sessionId, providerFilter)
            .filter { includeUnavailable || it.available }
        val structured = buildJsonObject {
            put("profiles", JsonArray(profiles.map { it.toJson() }))
        }
        val text = if (profiles.isEmpty()) {
            "No matching team member profiles found."
        } else {
            profiles.joinToString("\n") { p ->
                val caps = p.capabilities.summaryTags().joinToString(", ")
                val capSuffix = if (caps.isNotBlank()) " [capabilities: $caps]" else ""
                "- ${p.id} (${p.displayName}, ${p.agentKind.name}/${p.modelId})$capSuffix${if (p.roleDescription.isNotBlank()) ": ${p.roleDescription}" else ""}"
            }
        }
        return TeamToolResult(ok = true, text = text, structured = structured)
    }

    private suspend fun handleCreateChildAgent(
        callerSnapshot: TeamSessionNode,
        arguments: JsonObject,
    ): TeamToolResult {
        val profileId = arguments.stringArg("profile_id")?.trim().orEmpty()
        if (profileId.isBlank()) {
            return TeamToolResult(ok = false, text = "Missing required argument: profile_id")
        }
        val rawPrompt = (arguments.stringArg("prompt") ?: arguments.stringArg("task"))?.trim().orEmpty()
        if (rawPrompt.isBlank()) {
            return TeamToolResult(ok = false, text = "Missing required argument: prompt")
        }
        val requestedTitle = (arguments.stringArg("title") ?: arguments.stringArg("name"))?.trim().orEmpty()
        val worktreePath = (arguments.stringArg("worktree_path") ?: arguments.stringArg("workspace"))?.trim()?.takeIf { it.isNotBlank() }
        val readOnly = arguments.booleanArg("read_only") ?: false

        val requestKey = (arguments["idempotency_key"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        if ("idempotency_key" in arguments && (requestKey == null || !DISPATCH_KEY.matches(requestKey))) {
            return TeamToolResult(false, "Invalid idempotency_key: use 1–128 letters, digits, dots, dashes or underscores.")
        }
        val scope = callerSnapshot.receiptScope
        val requestedRole = arguments.stringArg("role_instructions")?.trim()
        val handoffSection = formatHandoffContext(arguments["handoff_context"])
        val key = DelegationKey(
            callerSnapshot.sessionId,
            profileId,
            rawPrompt,
            worktreePath,
            readOnly,
            requestKey,
            requestedRole,
            handoffSection,
        )

        val profile = directory.forSession(callerSnapshot.sessionId, null).firstOrNull { it.id == profileId }
            ?: return TeamToolResult(false, "Profile not found: $profileId")
        if (!profile.available) return TeamToolResult(false, "Profile is unavailable: $profileId")
        if (readOnly && !profile.capabilities.supportsReadOnly) {
            return TeamToolResult(
                ok = false,
                text = "Profile $profileId (${profile.agentKind.name}) does not support read_only mode. Inspect list_profiles capabilities to pick a read_only-capable profile.",
            )
        }
        val prepared = controlPlane.subagentSchedule(
            JSONObject()
                .put("action", "prepare_delegation")
                .put("profile_id", profile.id)
                .put("display_name", profile.displayName)
                .put("agent_kind", profile.agentKind.name)
                .put("profile_role_instructions", profile.roleInstructions)
                .put("requested_title", requestedTitle)
                .put("requested_role", requestedRole ?: JSONObject.NULL)
                .put("raw_prompt", rawPrompt)
                .put("handoff_context", arguments["handoff_context"]?.let { runCatching { org.json.JSONTokener(it.toString()).nextValue() }.getOrNull() } ?: JSONObject.NULL)
                .put("read_only", readOnly)
                .put("supports_read_only", profile.capabilities.supportsReadOnly)
                .put("idempotency_key", requestKey ?: JSONObject.NULL),
        )
        val title = prepared?.optString("title")?.takeIf { it.isNotBlank() } ?: requestedTitle.ifBlank { profile.displayName }
        val roleInstructions = prepared?.optString("roleInstructions") ?: (requestedRole ?: profile.roleInstructions.trim())
        val prompt = prepared?.optString("prompt")?.takeIf { it.isNotBlank() } ?: buildString {
            if (roleInstructions.isNotEmpty()) {
                append("[Role Instructions (${profile.displayName} / ${profile.id})]\n")
                append(roleInstructions)
                append("\n\n")
            }
            if (!handoffSection.isNullOrBlank()) {
                append("[Handoff Context]\n")
                append(handoffSection)
                append("\n\n")
            }
            if (roleInstructions.isNotEmpty() || !handoffSection.isNullOrBlank()) {
                append("[Delegated Task]\n")
            }
            append(rawPrompt)
            if (readOnly) append(READ_ONLY_PROMPT_SUFFIX)
        }
        val intent = TeamAttemptReceipt.begin(profile.agentKind, clockMs())

        val payload=JSONObject().put("action","reserve").put("caller",callerSnapshot.sessionId).put("epoch",checkNotNull(callerSnapshot.bindingEpoch)).put("attempt_id",intent.attemptId).put("task_id",intent.taskId).put("request_key",requestKey ?: JSONObject.NULL).put("request",JSONObject(arguments.toString())).put("profile_id",profile.id).put("agent_kind",profile.agentKind.name).put("model_id",profile.modelId).put("title",title).put("read_only",readOnly)
        val reply=controlPlane.admission(payload) ?: return TeamToolResult(false,"Rust Team admission was not confirmed; no native launch was issued")
        if(reply.optBoolean("replayed"))return TeamToolResult(true,"Existing Rust dispatch receipt; no new child started",Json.parseToJsonElement(reply.getJSONObject("attempt").toString()) as JsonObject)
        registryMutex.withLock{preparing[key]=Preparation(callerSnapshot,intent.attemptId)}

        // Preparation may need slow provider/runtime I/O. It does not own the registry or launch the turn.
        val spawned = try {
            driver.spawnChild(TeamChildSpawnRequest(
                parentSessionId = callerSnapshot.sessionId,
                rootSessionId = callerSnapshot.rootSessionId,
                depth = callerSnapshot.depth + 1,
                profile = profile,
                title = title,
                prompt = prompt,
                worktreePath = worktreePath,
                readOnly = readOnly,
                attemptId = intent.attemptId,
                bindingEpoch = callerSnapshot.bindingEpoch,
            ))
        } catch (e: CancellationException) {
            withContext(NonCancellable){controlPlane.admission(JSONObject().put("action","refuse").put("attempt_id",intent.attemptId).put("epoch",callerSnapshot.bindingEpoch).put("definitely_not_started",false))}
            releasePreparation(key, intent.attemptId)
            throw e
        } catch (e: TeamDispatchRefused) {
            controlPlane.admission(JSONObject().put("action","refuse").put("attempt_id",intent.attemptId).put("epoch",callerSnapshot.bindingEpoch).put("definitely_not_started",true))
            releasePreparation(key, intent.attemptId)
            return TeamToolResult(false, e.message.orEmpty())
        } catch (_: Exception) {
            controlPlane.admission(JSONObject().put("action","refuse").put("attempt_id",intent.attemptId).put("epoch",callerSnapshot.bindingEpoch).put("definitely_not_started",false))
            releasePreparation(key, intent.attemptId)
            return TeamToolResult(false, "Team dispatch could not be confirmed. Inspect the parent chat.")
        }

        // Once prepared, either register and start the exact reservation, or leave a durable no-retry receipt.
        var handedOff = false
        var admitted = false
        try {
            val owner=spawned.nativeOwner ?: return TeamToolResult(false,"Native child did not publish its exact owner")
            val payload=JSONObject().put("action","commit").put("attempt_id",intent.attemptId).put("epoch",callerSnapshot.bindingEpoch).put("owner",owner.toNativeJson()).put("capabilities",(spawned.capabilities ?: profile.capabilities).toControlCapabilities().toJson()).put("worktree_path",spawned.worktreePath ?: worktreePath ?: JSONObject.NULL)
            val receipt=controlPlane.admission(payload) ?: return TeamToolResult(false,"Rust did not commit the prepared child; no first turn was issued")
            val attempt = receipt.optJSONObject("attempt")
            val epoch = checkNotNull(callerSnapshot.bindingEpoch)
            admitted = receipt.optJSONObject("node").matchesAdmission(
                spawned.sessionId, callerSnapshot.rootSessionId, callerSnapshot.sessionId, epoch, owner, TeamSessionStatus.PENDING,
            ) && attempt != null && attempt.optString("attemptId") == intent.attemptId && attempt.optString("state") == "prepared"
            if (!admitted) return TeamToolResult(false, "Rust Team child owner was not confirmed; no first turn was issued")
            val createdNode = registryMutex.withLock {
                val reservation = removePreparationLocked(key, intent.attemptId)
                val current = nodes[callerSnapshot.sessionId]
                if (reservation == null || current == null || current.status.isTerminal ||
                    current.bindingEpoch != callerSnapshot.bindingEpoch || spawned.sessionId.isBlank() ||
                    spawned.sessionId in nodes) {
                    return@withLock null
                }
                val now = receipt.optJSONObject("node")?.optLong("updated_at_ms", 0)?.takeIf { it > 0 } ?: clockMs()
                val node = TeamSessionNode(
                    sessionId = spawned.sessionId,
                    parentSessionId = current.sessionId,
                    rootSessionId = current.rootSessionId,
                    depth = current.depth + 1,
                    profileId = profile.id,
                    agentKind = profile.agentKind,
                    modelId = profile.modelId,
                    title = title,
                    worktreePath = spawned.worktreePath ?: worktreePath,
                    readOnly = readOnly,
                    status = TeamSessionStatus.PENDING,
                    lastSummary = "",
                    turnCount = receipt.optJSONObject("node")?.optInt("turn_count", 0) ?: 0,
                    createdAtMs = now,
                    updatedAtMs = now,
                    attempt = intent.copy(sessionId = spawned.sessionId),
                    receiptScope = scope,
                    bindingEpoch = current.bindingEpoch,
                    hasKeyedReceipt = requestKey != null,
                    roleInstructions = roleInstructions,
                    capabilities = spawned.capabilities ?: profile.capabilities,
                    nativeOwner = spawned.nativeOwner,
                ).observeReceipt(TeamSessionStatus.PENDING, now)
                nodes[node.sessionId] = node
                node
            } ?: return TeamToolResult(false, "No child start was issued. Check the original attempt before retrying.")
            spawned.start?.invoke()
            handedOff = true
            return TeamToolResult(
                ok = true,
                text = "Created child agent ${createdNode.sessionId} (${createdNode.title}) using ${profile.agentKind.name}/${profile.modelId}. $CREATE_CHILD_GUIDANCE",
                structured = JsonObject(createdNode.toJson() + ("guidance" to JsonPrimitive(CREATE_CHILD_GUIDANCE))),
            )
        } finally {
            try {
                if (!handedOff) withContext(NonCancellable) {
                    // Prepared is not running, and without a native turn receipt cannot be marked failed.
                    if (admitted) controlPlane.observeNodePhase(spawned.sessionId, TeamSessionStatus.UNCONFIRMED)
                    spawned.abandon?.invoke()
                }
            } finally {
                releasePreparation(key, intent.attemptId)
            }
        }
    }

    private fun removePreparationLocked(key: DelegationKey, attemptId: String): Preparation? =
        preparing[key]?.takeIf { it.attemptId == attemptId }?.also { preparing.remove(key) }

    private suspend fun releasePreparation(key: DelegationKey, attemptId: String) {
        withContext(NonCancellable) { registryMutex.withLock { removePreparationLocked(key, attemptId) } }
    }

    private suspend fun handleSendToAgent(
        caller: TeamSessionNode,
        arguments: JsonObject,
    ): TeamToolResult {
        val targetId = arguments.targetSessionId()
            ?: return TeamToolResult(ok = false, text = "Missing required argument: target_session_id")
        val message = arguments.stringArg("message")?.trim().orEmpty()
        val roleInstructions = arguments.stringArg("role_instructions")?.trim()
        if (message.isBlank() && roleInstructions == null) {
            return TeamToolResult(ok = false, text = "Missing required argument: message")
        }
        val formatted = controlPlane.subagentSchedule(
            JSONObject()
                .put("action", "format_follow_up")
                .put("message", message)
                .put("role_instructions", roleInstructions ?: JSONObject.NULL)
                .put("mode", arguments.stringArg("mode") ?: JSONObject.NULL),
        )
        val mode = parseDeliveryMode(formatted?.optString("mode")?.takeIf { it.isNotBlank() } ?: arguments.stringArg("mode") ?: if (roleInstructions != null) "steer" else null)
            ?: return TeamToolResult(ok = false, text = "Invalid delivery mode: ${arguments.stringArg("mode")}")

        val outgoing = formatted?.optString("outgoing")?.takeIf { it.isNotBlank() }
            ?: if (roleInstructions == null) message else "[Updated Role Instructions]\n" + roleInstructions + if (message.isBlank()) "" else "\n\n[Follow-up Task]\n$message"
        val body=JSONObject().put("action","enqueue_send").put("caller",caller.sessionId).put("target",targetId).put("epoch",caller.bindingEpoch).put("mode",mode.name).put("body",outgoing)
        val reply=controlPlane.admission(body) ?: return TeamToolResult(false,"Rust Team delivery admission was not confirmed")
        return TeamToolResult(true,"Queued by Rust TeamControl; native delivery is not yet confirmed",Json.parseToJsonElement(reply.toString()) as JsonObject)
    }

    private suspend fun handleGetAgentStatus(
        caller: TeamSessionNode,
        arguments: JsonObject,
    ): TeamToolResult {
        val targetIdArg = arguments.targetSessionId()
        val rendered = controlPlane.subagentSchedule(
            JSONObject()
                .put("action", "render_status")
                .put("caller", caller.sessionId)
                .put("epoch", caller.bindingEpoch)
                .put("target", targetIdArg ?: JSONObject.NULL),
        )
        if (rendered != null && rendered.optString("rootSessionId") == caller.rootSessionId) {
            val text = rendered.optString("text")
            val structuredObj = rendered.optJSONObject("structured")
            if (text.isNotBlank() && structuredObj != null) {
                return TeamToolResult(
                    ok = true,
                    text = text,
                    structured = Json.parseToJsonElement(structuredObj.toString()) as JsonObject,
                )
            }
        }
        val reply = controlPlane.admission(
            JSONObject().put("action", "status").put("caller", caller.sessionId).put("epoch", caller.bindingEpoch),
        ) ?: return TeamToolResult(false, "Rust Team status is unavailable for this binding")
        val rootId = reply.optString("rootSessionId")
        if (rootId != caller.rootSessionId) return TeamToolResult(false, "Rust Team status returned a different root")
        val rows = reply.optJSONArray("nodes")
            ?: return TeamToolResult(false, "Rust Team status did not return a graph")
        val tree = (0 until rows.length()).map { index ->
            val row = Json.parseToJsonElement(rows.getJSONObject(index).toString()) as JsonObject
            JsonObject(row - STATUS_INTERNAL_FIELDS)
        }.sortedBy { it.stringArg("created_at_ms")?.toLongOrNull() }
        val children = tree.filter { it.stringArg("parent_session_id") != null }
        val activeCount = children.count { it.stringArg("status") !in STATUS_TERMINAL }

        val targetId = arguments.targetSessionId()
        if (targetId != null) {
            val row = tree.firstOrNull { it.stringArg("session_id") == targetId }
                ?: return TeamToolResult(false, "Target session not found in caller's Team: $targetId")
            val active = if (targetId == rootId) activeCount > 0 else row.stringArg("status") !in STATUS_TERMINAL
            val text = buildString {
                append("$targetId (${row.stringArg("title")}): ${row.stringArg("status")}, turns=${row.stringArg("turn_count")}")
                row.stringArg("last_summary")?.takeIf(String::isNotBlank)?.let { append('\n').append(it) }
                if (active) append('\n').append(STATUS_ACTIVE_GUIDANCE)
            }
            val structured = if (active) JsonObject(row + ("guidance" to JsonPrimitive(STATUS_ACTIVE_GUIDANCE))) else row
            return TeamToolResult(true, text, structured)
        }
        val structured = buildJsonObject {
            put("root_session_id", rootId)
            put("active_children", activeCount)
            put("terminal_children", children.size - activeCount)
            if (activeCount > 0) put("guidance", STATUS_ACTIVE_GUIDANCE)
            put("sessions", JsonArray(tree))
        }
        val text = buildString {
            append(tree.joinToString("\n") { row ->
                "- ${row.stringArg("session_id")} (depth=${row.stringArg("depth")}, ${row.stringArg("title")}): " +
                    "${row.stringArg("status")}, turns=${row.stringArg("turn_count")}"
            })
            if (activeCount > 0) append('\n').append(STATUS_ACTIVE_GUIDANCE)
        }
        return TeamToolResult(true, text, structured)
    }

    private suspend fun handleCancelAgent(
        caller: TeamSessionNode,
        arguments: JsonObject,
    ): TeamToolResult {
        val targetId = arguments.targetSessionId()
            ?: return TeamToolResult(ok = false, text = "Missing required argument: target_session_id")
        val reason = arguments.stringArg("reason")?.trim()?.takeIf { it.isNotBlank() }

        val reply=controlPlane.admission(JSONObject().put("action","resolve_cancel").put("caller",caller.sessionId).put("target",targetId).put("epoch",caller.bindingEpoch)) ?: return TeamToolResult(false,"Rust Team cancellation admission refused")
        val toCancel = reply.getJSONArray("sessionIds").let{ids->(0 until ids.length()).map(ids::getString)}

        val cancelledIds = mutableListOf<String>()
        val unconfirmed = mutableListOf<String>()
        for (id in toCancel) {
            laneFor(id).withLock {
                val binding = registryMutex.withLock {
                    nodes[id]?.takeIf { it.bindingEpoch == caller.bindingEpoch && it.unconfirmedReceipt == null }
                } ?: return@withLock
                // Rust's resolve_cancel supplied the eligible descendant IDs. The host only
                // reports whether the actual provider accepted the cancellation.
                if (!driver.cancelSession(id, reason)) return@withLock
                if (registryMutex.withLock {
                        nodes[id]?.let { it.bindingEpoch == binding.bindingEpoch &&
                            it.attempt?.attemptId == binding.attempt?.attemptId && it.unconfirmedReceipt == null } != true
                    }) return@withLock
                cancelledIds.add(id)
                val receipt = controlPlane.observeNodePhase(
                    id, TeamSessionStatus.CANCEL_REQUESTED, reason?.let(::clipSummary), caller.sessionId,
                )
                if (receipt == null || applyNativeObservation(binding, receipt) == null) unconfirmed.add(id)
            }
        }

        val structured = buildJsonObject {
            put("target_session_id", targetId)
            put("cancellation_requested_session_ids", JsonArray(cancelledIds.map { JsonPrimitive(it) }))
            put("unconfirmed_control_receipts", JsonArray(unconfirmed.map { JsonPrimitive(it) }))
        }
        val text = if (cancelledIds.isEmpty()) {
            "Cancellation was not accepted by the native session."
        } else {
            "Cancellation requested for ${cancelledIds.size} session(s)." +
                if (unconfirmed.isNotEmpty()) " Rust control receipt is unconfirmed for ${unconfirmed.size}." else ""
        }
        return TeamToolResult(ok = cancelledIds.isNotEmpty(), text = text, structured = structured)
    }

    private fun TeamSessionNode.observeReceipt(
        phase: TeamSessionStatus,
        time: Long,
        delivery: TeamResultDelivery? = null,
    ): TeamSessionNode {
        val evidence = attempt?.copy(status = phase, observedAtMs = time, delivery = delivery ?: attempt.delivery)
            ?: return this
        return copy(attempt = evidence)
    }

    private fun laneFor(sessionId: String): Mutex =
        sessionLanes.computeIfAbsent(sessionId) { Mutex() }

    private fun clipSummary(raw: String): String {
        val trimmed = raw.trim()
        val limit = guardrails.summaryMaxChars.coerceAtLeast(1)
        if (trimmed.length <= limit) return trimmed
        if (limit <= 1) return trimmed.take(limit)
        return trimmed.take(limit - 1).trimEnd() + "…"
    }

    companion object {
        const val TOOL_LIST_PROFILES = "list_profiles"
        const val TOOL_CREATE_CHILD_AGENT = "create_child_agent"
        const val TOOL_SEND_TO_AGENT = "send_to_agent"
        const val TOOL_GET_AGENT_STATUS = "get_agent_status"
        const val TOOL_CANCEL_AGENT = "cancel_agent"

        private val DISPATCH_KEY = Regex("[A-Za-z0-9._-]{1,128}")
        private val STATUS_TERMINAL = setOf("COMPLETED", "FAILED", "CANCELLED", "INTERRUPTED")
        private val STATUS_INTERNAL_FIELDS = setOf("native_owner", "last_native_turn_id", "binding_epoch")

        internal const val READ_ONLY_PROMPT_SUFFIX =
            "\n\n[READ-ONLY MODE] Do not modify files, run mutating commands, or commit changes. Inspect and report findings only."

        internal const val CREATE_CHILD_GUIDANCE =
            "The child agent runs asynchronously and its final result will be delivered back automatically when it finishes. Do not poll get_agent_status in a tight loop; continue independent work or end your turn and wait."

        internal const val SEND_QUEUE_GUIDANCE =
            "The message is queued and will be processed automatically when the child agent is ready. Do not resend the same message or poll get_agent_status in a tight loop."

        internal const val SEND_ACTIVE_GUIDANCE =
            "The follow-up was delivered to the child agent. Its updated result will be delivered automatically when the turn finishes; do not poll get_agent_status in a tight loop."

        internal const val MAX_HANDOFF_CONTEXT_CHARS = 8_000

        internal const val STATUS_ACTIVE_GUIDANCE =
            "Active child agents are still running and will report back automatically when finished. Avoid tight status-polling loops."
    }
}
