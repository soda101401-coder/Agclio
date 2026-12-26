package ai.antigem.data.agent.team

import ai.antigem.domain.model.AgentKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
    private val controlPlane: TeamControlBridge? = null,
) {
    private val isControlPlaneActive: Boolean
        get() = controlPlane?.isActive() == true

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
    private val _sessions = MutableStateFlow<List<TeamSessionNode>>(emptyList())
    val sessions: StateFlow<List<TeamSessionNode>> = _sessions.asStateFlow()

    suspend fun hasActiveDescendants(sessionId: String): Boolean = registryMutex.withLock {
        hasActiveDescendantsLocked(sessionId)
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
        val receipt = controlPlane?.admission(payload)?.optJSONObject("node")
        check(receipt.matchesAdmission(sessionId, sessionId, parentId = null, epoch, owner, TeamSessionStatus.IDLE)) {
            "Rust Team root registration was not confirmed"
        }
        return registryMutex.withLock {
            val previous = nodes[sessionId]
            check(ownerIsCurrent() && (previous == null || previous.status.isTerminal && previous.bindingEpoch != epoch)) {
                "Team root owner changed during admission"
            }
            nodes[sessionId] = node
            publishSnapshotLocked()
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

    suspend fun markChildRunning(id: String, attemptId: String? = null) {
        val updated = registryMutex.withLock {
            val current = nodes[id] ?: return@withLock false
            if (attemptId != null && current.attempt?.attemptId != attemptId) return@withLock false
            if (current.parentSessionId == null || current.status.isTerminal) return@withLock false
            if (current.status == TeamSessionStatus.CANCEL_REQUESTED || current.status == TeamSessionStatus.RUNNING) {
                return@withLock false
            }
            val observedAt = clockMs()
            nodes[id] = current.copy(
                status = TeamSessionStatus.RUNNING,
                updatedAtMs = observedAt,
                unconfirmedReceipt = current.unconfirmedReceipt?.let { TeamStatusReceipt(TeamSessionStatus.RUNNING, observedAt) },
            ).observeReceipt(TeamSessionStatus.RUNNING, observedAt)
            publishSnapshotLocked()
            true
        }
        if (updated) {
            controlPlane?.mirrorNodePhase(id, TeamSessionStatus.RUNNING)
        }
    }

    suspend fun markChildPhase(id: String, phase: TeamSessionStatus, attemptId: String? = null) {
        val phaseChanged = registryMutex.withLock {
            val current = nodes[id] ?: return@withLock false
            if (attemptId != null && current.attempt?.attemptId != attemptId) return@withLock false
            if (current.parentSessionId == null || current.status.isTerminal || phase.isTerminal) return@withLock false
            val retiredReceipt = current.unconfirmedReceipt
            val changed = current.status != TeamSessionStatus.CANCEL_REQUESTED && current.status != phase
            val receiptChanged = retiredReceipt != null && retiredReceipt.status != phase
            if (!changed && !receiptChanged) return@withLock false
            val observedAt = clockMs()
            nodes[id] = current.copy(
                status = if (changed) phase else current.status,
                updatedAtMs = if (changed) observedAt else current.updatedAtMs,
                // A confirmed phase from this child can refresh the last known receipt, not its retired ownership.
                unconfirmedReceipt = retiredReceipt?.let { TeamStatusReceipt(phase, observedAt) },
            ).observeReceipt(phase, observedAt)
            publishSnapshotLocked()
            changed
        }
        if (phaseChanged) {
            controlPlane?.mirrorNodePhase(id, phase)
        }
    }

    suspend fun markChildNotStarted(id: String, attemptId: String?) {
        val updated = registryMutex.withLock {
            val current = nodes[id]?.takeIf { it.parentSessionId != null && it.attempt?.attemptId == attemptId }
                ?: return@withLock false
            if (current.status.isTerminal && current.unconfirmedReceipt == null) return@withLock false
            val time = clockMs()
            nodes[id] = current.copy(status = TeamSessionStatus.FAILED, updatedAtMs = time, unconfirmedReceipt = null)
                .observeReceipt(TeamSessionStatus.FAILED, time)
            publishSnapshotLocked()
            true
        }
        if (updated) {
            controlPlane?.mirrorNodePhase(id, TeamSessionStatus.UNCONFIRMED)
        }
    }

    suspend fun closeRoot(id: String, includeChildren: Boolean = true) {
        val closed = registryMutex.withLock {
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
            publishSnapshotLocked()
            true
        }
        if (closed && includeChildren) {
            controlPlane?.mirrorCloseRoot(id)
        }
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
        val clipped = clipSummary(rawSummary)
        var mirroredPhase: Pair<TeamSessionStatus, String>? = null
        var mirroredFinished: Pair<TeamSessionStatus, String>? = null
        val wakeTarget: Pair<String, TeamSessionNode>? = laneFor(sessionId).withLock {
            registryMutex.withLock {
                val existing = nodes[sessionId] ?: return@withLock null
                if (attemptId != null && existing.attempt?.attemptId != attemptId) return@withLock null
                if (existing.parentSessionId == null || !status.isTerminal) return@withLock null
                if (existing.status.isTerminal) {
                    // A late explicit end updates the row only. It never wakes a retired parent.
                    if (existing.unconfirmedReceipt != null && existing.endReceiptAfterClose == null &&
                        status != TeamSessionStatus.FAILED
                    ) {
                        val now = clockMs()
                        nodes[sessionId] = existing.copy(endReceiptAfterClose = TeamStatusReceipt(status, now))
                            .observeReceipt(status, now)
                        publishSnapshotLocked()
                        mirroredFinished = status to clipped
                    }
                    return@withLock null
                }
                if (status == TeamSessionStatus.COMPLETED && hasActiveDescendantsLocked(sessionId)) {
                    val now = clockMs()
                    val idleNode = existing.copy(
                        status = TeamSessionStatus.IDLE,
                        lastSummary = clipped.ifBlank { existing.lastSummary },
                        updatedAtMs = now,
                    ).observeReceipt(TeamSessionStatus.IDLE, now)
                    nodes[sessionId] = idleNode
                    publishSnapshotLocked()
                    mirroredPhase = TeamSessionStatus.IDLE to idleNode.lastSummary
                    return@withLock null
                }
                val updated = existing.copy(
                    status = status,
                    lastSummary = clipped,
                    updatedAtMs = clockMs(),
                    unconfirmedReceipt = existing.unconfirmedReceipt.takeIf { status == TeamSessionStatus.FAILED },
                )
                val recorded = if (existing.unconfirmedReceipt != null && status == TeamSessionStatus.FAILED) updated
                    else updated.observeReceipt(status, updated.updatedAtMs, TeamResultDelivery.UNCONFIRMED)
                nodes[sessionId] = recorded
                publishSnapshotLocked()
                mirroredFinished = status to clipped
                // A later binding may reuse the same parent chat ID but does not own the old attempt.
                if (existing.unconfirmedReceipt != null) return@withLock null
                val parentId = updated.parentSessionId ?: return@withLock null
                val parent = nodes[parentId] ?: return@withLock null
                if (parent.status.isTerminal || parent.bindingEpoch != existing.bindingEpoch) null else (parentId to recorded)
            }
        }
        mirroredPhase?.let { (phase, summary) ->
            controlPlane?.mirrorNodePhase(sessionId, phase, summary)
        }
        mirroredFinished?.let { (terminalStatus, summary) ->
            controlPlane?.mirrorTurnFinished(sessionId, terminalStatus, summary)
        }
        // When Rust team-control-v1 is active, Rust coalesces child completions (2s/10s) and
        // delivers via wakeup_batch_flushed -> claim -> deliverCoalescedWakeup -> ack.
        if (wakeTarget != null && !isControlPlaneActive) {
            val (parentId, child) = wakeTarget
            laneFor(parentId).withLock {
                val parentStillActive = registryMutex.withLock {
                    nodes[parentId]?.let { !it.status.isTerminal && it.bindingEpoch == child.bindingEpoch } == true
                }
                if (parentStillActive) {
                    val wakeMessage = buildString {
                        append("[Team Child Update] session=")
                        append(child.sessionId)
                        child.attempt?.let { append(" attempt=").append(it.attemptId) }
                        append(" title=")
                        append(child.title)
                        append(" agent=")
                        append(child.agentKind.name)
                        if (child.modelId.isNotBlank()) append("/").append(child.modelId)
                        append(" status=")
                        append(child.status.name)
                        append(" turns=")
                        append(child.turnCount)
                        if (child.readOnly) append(" read_only=true")
                        child.worktreePath?.takeIf { it.isNotBlank() }?.let { append(" worktree=").append(it) }
                        if (child.lastSummary.isNotBlank()) {
                            append("\n")
                            append(child.lastSummary)
                        }
                    }
                    if (driver.deliverResult(parentId, wakeMessage, child.bindingEpoch)) {
                        registryMutex.withLock {
                            val current = nodes[child.sessionId]
                            if (current != null && current.attempt?.attemptId == child.attempt?.attemptId) {
                                nodes[child.sessionId] = current.observeReceipt(current.status, current.updatedAtMs,
                                    TeamResultDelivery.QUEUED)
                                publishSnapshotLocked()
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * Delivers a Rust-coalesced wakeup batch to [recipientSessionId] under the recipient's lane lock
     * and marks any settled children's receipts as [TeamResultDelivery.QUEUED].
     */
    suspend fun deliverCoalescedWakeup(
        recipientSessionId: String,
        body: String,
    ): Boolean {
        if (recipientSessionId.isBlank() || body.isBlank()) return false
        return laneFor(recipientSessionId).withLock {
            val parent = registryMutex.withLock {
                nodes[recipientSessionId]?.takeUnless { it.status.isTerminal }
            } ?: return@withLock false
            val delivered = driver.deliverResult(recipientSessionId, body, parent.bindingEpoch)
            if (delivered) {
                registryMutex.withLock {
                    var changed = false
                    for ((id, node) in nodes.entries.toList()) {
                        if (node.parentSessionId == recipientSessionId &&
                            node.bindingEpoch == parent.bindingEpoch &&
                            node.status.isTerminal &&
                            node.attempt?.delivery == TeamResultDelivery.UNCONFIRMED
                        ) {
                            nodes[id] = node.observeReceipt(node.status, node.updatedAtMs, TeamResultDelivery.QUEUED)
                            changed = true
                        }
                    }
                    if (changed) publishSnapshotLocked()
                }
            }
            delivered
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
        val title = requestedTitle.ifBlank { profile.displayName }
        val roleInstructions = requestedRole ?: profile.roleInstructions.trim()
        val prompt = buildString {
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
        val reply=controlPlane?.admission(payload) ?: return TeamToolResult(false,"Rust Team admission was not confirmed; no native launch was issued")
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
            withContext(NonCancellable){controlPlane?.admission(JSONObject().put("action","refuse").put("attempt_id",intent.attemptId).put("epoch",callerSnapshot.bindingEpoch).put("definitely_not_started",false))}
            releasePreparation(key, intent.attemptId)
            throw e
        } catch (e: TeamDispatchRefused) {
            controlPlane?.admission(JSONObject().put("action","refuse").put("attempt_id",intent.attemptId).put("epoch",callerSnapshot.bindingEpoch).put("definitely_not_started",true))
            releasePreparation(key, intent.attemptId)
            return TeamToolResult(false, e.message.orEmpty())
        } catch (_: Exception) {
            controlPlane?.admission(JSONObject().put("action","refuse").put("attempt_id",intent.attemptId).put("epoch",callerSnapshot.bindingEpoch).put("definitely_not_started",false))
            releasePreparation(key, intent.attemptId)
            return TeamToolResult(false, "Team dispatch could not be confirmed. Inspect the parent chat.")
        }

        // Once prepared, either register and start the exact reservation, or leave a durable no-retry receipt.
        var handedOff = false
        var admitted = false
        try {
            val owner=spawned.nativeOwner ?: return TeamToolResult(false,"Native child did not publish its exact owner")
            val payload=JSONObject().put("action","commit").put("attempt_id",intent.attemptId).put("epoch",callerSnapshot.bindingEpoch).put("owner",owner.toNativeJson()).put("capabilities",(spawned.capabilities ?: profile.capabilities).toControlCapabilities().toJson()).put("worktree_path",spawned.worktreePath ?: worktreePath ?: JSONObject.NULL)
            val receipt=controlPlane?.admission(payload) ?: return TeamToolResult(false,"Rust did not commit the prepared child; no first turn was issued")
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
                val now = clockMs()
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
                    status = spawned.initialStatus,
                    lastSummary = "",
                    turnCount = 1,
                    createdAtMs = now,
                    updatedAtMs = now,
                    attempt = intent.copy(sessionId = spawned.sessionId),
                    receiptScope = scope,
                    bindingEpoch = current.bindingEpoch,
                    hasKeyedReceipt = requestKey != null,
                    roleInstructions = roleInstructions,
                    capabilities = spawned.capabilities ?: profile.capabilities,
                    nativeOwner = spawned.nativeOwner,
                ).observeReceipt(spawned.initialStatus, now)
                nodes[node.sessionId] = node
                publishSnapshotLocked()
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
                    if (admitted) controlPlane?.mirrorNodePhase(spawned.sessionId, TeamSessionStatus.UNCONFIRMED)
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
        val mode = parseDeliveryMode(arguments.stringArg("mode") ?: if (roleInstructions != null) "steer" else null)
            ?: return TeamToolResult(ok = false, text = "Invalid delivery mode: ${arguments.stringArg("mode")}")

        val outgoing=if(roleInstructions==null)message else "[Updated Role Instructions]\n"+roleInstructions+if(message.isBlank())"" else "\n\n[Follow-up Task]\n$message"
        val body=JSONObject().put("action","enqueue_send").put("caller",caller.sessionId).put("target",targetId).put("epoch",caller.bindingEpoch).put("mode",mode.name).put("body",outgoing)
        val reply=controlPlane?.admission(body) ?: return TeamToolResult(false,"Rust Team delivery admission was not confirmed")
        return TeamToolResult(true,"Queued by Rust TeamControl; native delivery is not yet confirmed",Json.parseToJsonElement(reply.toString()) as JsonObject)
    }

    private suspend fun handleGetAgentStatus(
        caller: TeamSessionNode,
        arguments: JsonObject,
    ): TeamToolResult {
        val targetId = arguments.targetSessionId()
        return registryMutex.withLock {
            if (targetId != null) {
                val target = nodes[targetId]
                    ?: return@withLock TeamToolResult(ok = false, text = "Target session not found: $targetId")
                if (target.rootSessionId != caller.rootSessionId || target.bindingEpoch != caller.bindingEpoch) {
                    return@withLock TeamToolResult(
                        ok = false,
                        text = "Access denied: session $targetId is outside caller's team tree",
                    )
                }
                val hasActiveWork = if (target.parentSessionId != null) {
                    !target.status.isTerminal
                } else {
                    nodes.values.any {
                        it.rootSessionId == target.rootSessionId &&
                            it.bindingEpoch == target.bindingEpoch &&
                            it.parentSessionId != null &&
                            !it.status.isTerminal
                    }
                }
                val activeGuidance = if (hasActiveWork) STATUS_ACTIVE_GUIDANCE else null
                val text = buildString {
                    append("${target.sessionId} (${target.title}): ${target.status.name}, turns=${target.turnCount}")
                    if (target.lastSummary.isNotBlank()) {
                        append("\n")
                        append(target.lastSummary)
                    }
                    if (activeGuidance != null) {
                        append("\n")
                        append(activeGuidance)
                    }
                }
                val structured = if (activeGuidance != null) {
                    JsonObject(target.toJson() + ("guidance" to JsonPrimitive(activeGuidance)))
                } else {
                    target.toJson()
                }
                TeamToolResult(ok = true, text = text, structured = structured)
            } else {
                val tree = nodes.values
                    .filter { it.rootSessionId == caller.rootSessionId && it.bindingEpoch == caller.bindingEpoch }
                    .sortedBy { it.createdAtMs }
                val activeCount = tree.count { it.parentSessionId != null && !it.status.isTerminal }
                val terminalCount = tree.count { it.parentSessionId != null && it.status.isTerminal }
                val structured = buildJsonObject {
                    put("root_session_id", caller.rootSessionId)
                    put("active_children", activeCount)
                    put("terminal_children", terminalCount)
                    if (activeCount > 0) put("guidance", STATUS_ACTIVE_GUIDANCE)
                    put("sessions", JsonArray(tree.map { it.toJson() }))
                }
                val text = buildString {
                    append(tree.joinToString("\n") { n ->
                        "- ${n.sessionId} (depth=${n.depth}, ${n.title}): ${n.status.name}, turns=${n.turnCount}"
                    })
                    if (activeCount > 0) {
                        append("\n")
                        append(STATUS_ACTIVE_GUIDANCE)
                    }
                }
                TeamToolResult(ok = true, text = text, structured = structured)
            }
        }
    }

    private suspend fun handleCancelAgent(
        caller: TeamSessionNode,
        arguments: JsonObject,
    ): TeamToolResult {
        val targetId = arguments.targetSessionId()
            ?: return TeamToolResult(ok = false, text = "Missing required argument: target_session_id")
        val reason = arguments.stringArg("reason")?.trim()?.takeIf { it.isNotBlank() }

        val reply=controlPlane?.admission(JSONObject().put("action","resolve_cancel").put("caller",caller.sessionId).put("target",targetId).put("epoch",caller.bindingEpoch)) ?: return TeamToolResult(false,"Rust Team cancellation admission refused")
        val toCancel = reply.getJSONArray("sessionIds").let{ids->(0 until ids.length()).map(ids::getString)}

        val cancelledIds = mutableListOf<String>()
        for (id in toCancel) {
            laneFor(id).withLock {
                val before = registryMutex.withLock {
                    nodes[id]?.takeIf {
                        !it.status.isTerminal && it.status != TeamSessionStatus.CANCEL_REQUESTED &&
                            it.bindingEpoch == caller.bindingEpoch && it.unconfirmedReceipt == null
                    }
                } ?: return@withLock
                if (!driver.cancelSession(id, reason)) return@withLock
                val committedSummary: String? = registryMutex.withLock commit@{
                    val current = nodes[id] ?: return@commit null
                    // Root retirement does not use the child lane and may win while native cancellation suspends.
                    if (current.status.isTerminal || current.unconfirmedReceipt != null ||
                        current.bindingEpoch != before.bindingEpoch ||
                        current.attempt?.attemptId != before.attempt?.attemptId) return@commit null
                    val summary = current.lastSummary.ifBlank {
                        reason?.let { clipSummary("Cancellation requested: $it") } ?: "Cancellation requested"
                    }
                    val now = clockMs()
                    nodes[id] = current.copy(
                        status = TeamSessionStatus.CANCEL_REQUESTED,
                        lastSummary = summary,
                        updatedAtMs = now,
                    ).observeReceipt(TeamSessionStatus.CANCEL_REQUESTED, now)
                    publishSnapshotLocked()
                    summary
                }
                if (committedSummary != null) {
                    controlPlane?.mirrorNodePhase(
                        sessionId = id,
                        status = TeamSessionStatus.CANCEL_REQUESTED,
                        summary = committedSummary,
                        triggeredBy = caller.sessionId,
                    )
                    cancelledIds.add(id)
                }
            }
        }

        val structured = buildJsonObject {
            put("target_session_id", targetId)
            put("cancellation_requested_session_ids", JsonArray(cancelledIds.map { JsonPrimitive(it) }))
        }
        val text = if (cancelledIds.isEmpty()) {
            "Cancellation was not accepted by the native session."
        } else {
            "Cancellation requested for ${cancelledIds.size} session(s)."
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

    private fun publishSnapshotLocked() {
        _sessions.value = nodes.values.sortedBy { it.createdAtMs }
    }

    private fun hasActiveDescendantsLocked(sessionId: String): Boolean =
        nodes.values.any { node ->
            !node.status.isTerminal && isStrictDescendantLocked(sessionId, node.sessionId)
        } || preparing.values.any { prep ->
            prep.caller.sessionId == sessionId || isStrictDescendantLocked(sessionId, prep.caller.sessionId)
        }

    private fun isStrictDescendantLocked(ancestorId: String, targetId: String): Boolean {
        var cursor = nodes[targetId]?.parentSessionId
        while (cursor != null) {
            if (cursor == ancestorId) return true
            cursor = nodes[cursor]?.parentSessionId
        }
        return false
    }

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
