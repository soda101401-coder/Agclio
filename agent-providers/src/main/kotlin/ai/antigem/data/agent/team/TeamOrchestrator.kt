package ai.antigem.data.agent.team

import ai.antigem.data.local.RustPublicServices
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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap

/**
 * Native runtime capabilities advertised per provider/profile so caller models can select
 * compatible specialists and TeamOrchestrator can preflight or degrade delivery cleanly.
 */
data class TeamProviderCapabilities(
    val supportsReadOnly: Boolean = true,
    val supportsWorktree: Boolean = true,
    val supportsSteer: Boolean = true,
    val supportsQueue: Boolean = true,
    val supportsInterrupt: Boolean = true,
    val supportsMultiHop: Boolean = true,
) {
    fun supportsDelivery(mode: TeamDeliveryMode): Boolean = when (mode) {
        TeamDeliveryMode.STEER -> supportsSteer
        TeamDeliveryMode.QUEUE -> supportsQueue
        TeamDeliveryMode.INTERRUPT -> supportsInterrupt
    }

    fun summaryTags(): List<String> = buildList {
        if (supportsReadOnly) add("read_only")
        if (supportsWorktree) add("worktree")
        if (supportsSteer) add("steer")
        if (supportsQueue) add("queue")
        if (supportsInterrupt) add("interrupt")
        if (supportsMultiHop) add("multi_hop")
    }
}

data class TeamMemberProfile(
    val id: String,
    val displayName: String,
    val agentKind: AgentKind,
    val modelId: String,
    val roleDescription: String = "",
    val available: Boolean = true,
    val roleInstructions: String = "",
    val acpProviderId: String? = null,
    val capabilities: TeamProviderCapabilities = TeamProviderCapabilities(),
)

enum class TeamSessionStatus {
    PENDING,
    RUNNING,
    IDLE,
    WAITING_APPROVAL,
    WAITING_INPUT,
    CANCEL_REQUESTED,
    REJECTED,
    COMPLETED,
    FAILED,
    CANCELLED,
    UNCONFIRMED;

    val isTerminal: Boolean
        get() = this == COMPLETED || this == FAILED || this == CANCELLED || this == REJECTED || this == UNCONFIRMED
}

enum class TeamDeliveryMode {
    STEER,
    QUEUE,
    INTERRUPT,
}

/** A provider-observed phase, kept independently of the internal orchestration outcome. */
data class TeamStatusReceipt(val status: TeamSessionStatus, val observedAtMs: Long)

data class TeamSessionNode(
    val sessionId: String,
    val parentSessionId: String?,
    val rootSessionId: String,
    val depth: Int,
    val profileId: String,
    val agentKind: AgentKind,
    val modelId: String,
    val title: String,
    val worktreePath: String?,
    val readOnly: Boolean,
    val status: TeamSessionStatus,
    val lastSummary: String,
    val turnCount: Int,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val unconfirmedReceipt: TeamStatusReceipt? = null,
    val endReceiptAfterClose: TeamStatusReceipt? = null,
    val attempt: TeamAttemptReceipt? = null,
    internal val receiptScope: String? = null,
    internal val bindingEpoch: String? = null,
    internal val hasKeyedReceipt: Boolean = false,
    val roleInstructions: String = "",
    val capabilities: TeamProviderCapabilities = TeamProviderCapabilities(),
)

data class TeamGuardrails(
    val maxDepth: Int = 3,
    val maxChildrenPerParent: Int = 32,
    val maxTotalActive: Int = 64,
    val maxTurnsPerChild: Int = 16,
    val summaryMaxChars: Int = 2000,
)

data class TeamToolResult(
    val ok: Boolean,
    val text: String,
    val structured: JsonObject? = null,
)

data class TeamChildSpawnRequest(
    val parentSessionId: String,
    val rootSessionId: String,
    val depth: Int,
    val profile: TeamMemberProfile,
    val title: String,
    val prompt: String,
    val worktreePath: String? = null,
    val readOnly: Boolean = false,
    val dotImMode: Boolean = false,
    val isolatedDotBranch: Boolean = false,
    val reasoningEffort: String? = null,
    val attemptId: String? = null,
    internal val bindingEpoch: String? = null,
    internal val teamMcpEndpoint: RustPublicServices.TeamMcpEndpoint? = null,
)

/** A provider's preflight refused before it could create or start a child. */
internal class TeamDispatchRefused(message: String) : IllegalStateException(message)

data class TeamSpawnedSession(
    val sessionId: String,
    val worktreePath: String? = null,
    val initialStatus: TeamSessionStatus = TeamSessionStatus.RUNNING,
    val start: (() -> Unit)? = null,
)

interface TeamProfileDirectory {
    suspend fun listProfiles(providerFilter: AgentKind? = null): List<TeamMemberProfile>
    suspend fun forSession(sessionId: String, provider: AgentKind?): List<TeamMemberProfile> = listProfiles(provider)
}

interface TeamSessionDriver {
    suspend fun spawnChild(request: TeamChildSpawnRequest): TeamSpawnedSession
    suspend fun deliverMessage(sessionId: String, message: String, mode: TeamDeliveryMode): Boolean
    suspend fun cancelSession(sessionId: String, reason: String?): Boolean
    suspend fun deliverResult(sessionId: String, message: String, bindingEpoch: String?): Boolean =
        deliverMessage(sessionId, message, TeamDeliveryMode.QUEUE)
}

/**
 * Pure JVM native team orchestration engine.
 * Coordinates hierarchical agent delegation, guardrails, ownership checks,
 * cascade cancellation, and parent wake-up on child turn completion.
 */
internal class TeamOrchestrator(
    private val directory: TeamProfileDirectory,
    private val driver: TeamSessionDriver,
    private val guardrails: TeamGuardrails = TeamGuardrails(),
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val journal: TeamAttemptJournal? = null,
    private val maxDepthProvider: suspend (String) -> Int? = { guardrails.maxDepth },
    private val controlPlane: TeamControlBridge? = null,
) {
    private val isControlPlaneActive: Boolean
        get() = controlPlane?.isActive() == true

    private val registryMutex = Mutex()
    private val sessionLanes = ConcurrentHashMap<String, Mutex>()
    private val nodes = LinkedHashMap<String, TeamSessionNode>()
    private val requestedChildren = HashMap<DelegationKey, String>()
    private val unconfirmedDispatches = HashSet<DelegationKey>()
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
    ): TeamSessionNode {
        require(sessionId.isNotBlank()) { "sessionId must not be blank" }
        val node = registryMutex.withLock {
            val now = clockMs()
            val created = TeamSessionNode(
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
                status = TeamSessionStatus.RUNNING,
                lastSummary = "",
                turnCount = 0,
                createdAtMs = now,
                updatedAtMs = now,
                receiptScope = receiptScope,
                bindingEpoch = bindingEpoch,
            )
            nodes[sessionId] = created
            publishSnapshotLocked()
            created
        }
        controlPlane?.mirrorUpsertNode(node)
        return node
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
            controlPlane?.mirrorNodePhase(id, TeamSessionStatus.FAILED)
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
            requestedChildren.keys.removeIf { nodes[it.caller]?.rootSessionId == id }
            unconfirmedDispatches.removeIf { nodes[it.caller]?.rootSessionId == id }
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

    fun subtreeForRoot(rootSessionId: String): List<TeamSessionNode> =
        _sessions.value
            .filter { it.rootSessionId == rootSessionId }
            .sortedBy { it.createdAtMs }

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
        if (requestKey != null && (journal == null || scope == null)) {
            return TeamToolResult(false, "Durable keyed dispatch requires a registered team scope.")
        }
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

        // A replay remains inspectable even if a provider is now offline.
        registryMutex.withLock { priorDispatchLocked(callerSnapshot, key, requestKey) }?.let { return it }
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
        val effectiveMaxDepth = maxDepthProvider(callerSnapshot.sessionId)
            ?.coerceIn(TeamSettingsConfig.MIN_MAX_DEPTH, TeamSettingsConfig.MAX_MAX_DEPTH)
            ?: return TeamToolResult(false, "Team settings unavailable")
        val intent = TeamAttemptReceipt.begin(profile.agentKind, clockMs())

        registryMutex.withLock {
            priorDispatchLocked(callerSnapshot, key, requestKey)?.let { return it }
            val caller = nodes[callerSnapshot.sessionId] ?: return TeamToolResult(false, "Unknown team caller")
            if (caller.depth >= effectiveMaxDepth) {
                return TeamToolResult(false, "Max delegation depth ($effectiveMaxDepth) reached")
            }
            val activeChildren = nodes.values.count { it.parentSessionId == caller.sessionId && !it.status.isTerminal } +
                preparing.values.count { it.caller.sessionId == caller.sessionId }
            if (activeChildren >= guardrails.maxChildrenPerParent) {
                return TeamToolResult(false, "Max active children per parent (${guardrails.maxChildrenPerParent}) reached")
            }
            val rootActive = nodes.values.count { it.rootSessionId == caller.rootSessionId && !it.status.isTerminal } +
                preparing.values.count { it.caller.rootSessionId == caller.rootSessionId }
            if (rootActive >= guardrails.maxTotalActive) {
                return TeamToolResult(false, "Max total active team sessions (${guardrails.maxTotalActive}) reached")
            }
            if (requestKey != null) {
                val reserved = checkNotNull(journal).claim(checkNotNull(scope), requestKey, intent).getOrElse {
                    if (it is TeamDispatchClaimUnsettled) return TeamToolResult(
                        false, "This team's previous child outcome is not confirmed. Review its original receipt before starting another.",
                    )
                    return unsavedDispatch()
                }
                if (reserved.attemptId != intent.attemptId) return replayResult(reserved)
            } else if (!isControlPlaneActive && journal != null && (scope == null || !journal.save(scope, intent))) {
                return unsavedDispatch()
            }
            unconfirmedDispatches += key
            preparing[key] = Preparation(caller, intent.attemptId)
        }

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
            releasePreparation(key, intent.attemptId)
            throw e
        } catch (e: TeamDispatchRefused) {
            registryMutex.withLock {
                removePreparationLocked(key, intent.attemptId)
                unconfirmedDispatches -= key
                if (!isControlPlaneActive || requestKey != null) {
                    scope?.let { journal?.save(it, intent.copy(status = TeamSessionStatus.REJECTED, observedAtMs = clockMs())) }
                }
            }
            return TeamToolResult(false, e.message.orEmpty())
        } catch (_: Exception) {
            releasePreparation(key, intent.attemptId)
            return TeamToolResult(false, "Team dispatch could not be confirmed. Inspect the parent chat.")
        }

        // Once prepared, either register and start the exact reservation, or leave a durable no-retry receipt.
        try {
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
                    capabilities = profile.capabilities,
                ).observeReceipt(spawned.initialStatus, now)
                nodes[node.sessionId] = node
                requestedChildren[key] = node.sessionId
                unconfirmedDispatches -= key
                publishSnapshotLocked()
                node
            } ?: return TeamToolResult(false, "No child start was issued. Check the original attempt before retrying.")
            controlPlane?.mirrorUpsertNode(createdNode)
            spawned.start?.invoke()
            return TeamToolResult(
                ok = true,
                text = "Created child agent ${createdNode.sessionId} (${createdNode.title}) using ${profile.agentKind.name}/${profile.modelId}. $CREATE_CHILD_GUIDANCE",
                structured = JsonObject(createdNode.toJson() + ("guidance" to JsonPrimitive(CREATE_CHILD_GUIDANCE))),
            )
        } finally {
            releasePreparation(key, intent.attemptId)
        }
    }

    private fun removePreparationLocked(key: DelegationKey, attemptId: String): Preparation? =
        preparing[key]?.takeIf { it.attemptId == attemptId }?.also { preparing.remove(key) }

    private suspend fun releasePreparation(key: DelegationKey, attemptId: String) {
        withContext(NonCancellable) { registryMutex.withLock { removePreparationLocked(key, attemptId) } }
    }

    // Call with the registry lock. Durable replays do not grant any live session authority.
    private fun priorDispatchLocked(
        caller: TeamSessionNode,
        key: DelegationKey,
        requestKey: String?,
    ): TeamToolResult? {
        if (nodes[caller.sessionId]?.let { !it.status.isTerminal && it.bindingEpoch == caller.bindingEpoch } != true) {
            return TeamToolResult(false, "Caller session no longer owns its original team binding")
        }
        if (requestKey != null) {
            val replay = checkNotNull(journal).replay(checkNotNull(caller.receiptScope), requestKey)
            if (replay.isFailure) return unsavedDispatch()
            return replay.getOrNull()?.let(::replayResult)
        }
        val prior = requestedChildren[key]?.let(nodes::get)
        if (prior != null) return TeamToolResult(true, "Already delegated to ${prior.sessionId}.", prior.toJson())
        if (key in unconfirmedDispatches) {
            return TeamToolResult(false, "Previous dispatch could not be confirmed. Inspect the parent chat; do not resend.")
        }
        return null
    }

    private fun replayResult(receipt: TeamAttemptReceipt) = TeamToolResult(
        ok = true,
        text = "This key already has a dispatch receipt. No new child was started; inspect the original attempt.",
        structured = buildJsonObject {
            put("replayed", true)
            put("new_child_started", false)
            put("task_id", receipt.taskId)
            put("attempt_id", receipt.attemptId)
            put("status", receipt.status.name.lowercase())
            put("result_delivery", receipt.delivery.name.lowercase())
            receipt.sessionId?.let { put("session_id", it) }
        },
    )

    private fun unsavedDispatch() = TeamToolResult(
        false, "Team dispatch was not started because its receipt could not be saved.",
    )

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

        return laneFor(targetId).withLock {
            var targetCapabilities = TeamProviderCapabilities()
            val checkError = registryMutex.withLock {
                val target = nodes[targetId]
                    ?: return@withLock "Target session not found: $targetId"
                if (nodes[caller.sessionId]?.bindingEpoch != caller.bindingEpoch ||
                nodes[targetId]?.bindingEpoch != caller.bindingEpoch ||
                !isStrictDescendantLocked(caller.sessionId, targetId)) {
                    return@withLock "Access denied: session $targetId is not a descendant of ${caller.sessionId}"
                }
                if (target.status.isTerminal) {
                    return@withLock "Target session $targetId is already ${target.status.name}"
                }
                if (target.turnCount >= guardrails.maxTurnsPerChild) {
                    return@withLock "Target session $targetId reached max turns (${guardrails.maxTurnsPerChild})"
                }
                targetCapabilities = target.capabilities
                null
            }
            if (checkError != null) {
                return@withLock TeamToolResult(ok = false, text = checkError)
            }

            val effectiveMode = when {
                targetCapabilities.supportsDelivery(mode) -> mode
                targetCapabilities.supportsQueue -> TeamDeliveryMode.QUEUE
                else -> return@withLock TeamToolResult(
                    ok = false,
                    text = "Target session $targetId does not support ${mode.name.lowercase()} delivery.",
                )
            }
            val downgraded = effectiveMode != mode

            val outgoing = if (roleInstructions == null) message else buildString {
                append("[Updated Role Instructions]\n")
                append(roleInstructions.ifBlank { "The previous role instructions are withdrawn." })
                if (message.isNotBlank()) {
                    append("\n\n[Follow-up Task]\n")
                    append(message)
                }
            }
            val delivered = driver.deliverMessage(targetId, outgoing, effectiveMode)
            if (!delivered) {
                return@withLock TeamToolResult(ok = false, text = "Failed to deliver message to $targetId")
            }

            val updated = registryMutex.withLock {
                val current = nodes[targetId] ?: return@withLock null
                if (current.status.isTerminal || current.unconfirmedReceipt != null ||
                    current.bindingEpoch != caller.bindingEpoch) return@withLock null
                // Delivery acknowledges the message; only native activity changes the run phase.
                val next = current.copy(
                    turnCount = current.turnCount + 1,
                    updatedAtMs = clockMs(),
                    roleInstructions = roleInstructions ?: current.roleInstructions,
                )
                nodes[targetId] = next
                publishSnapshotLocked()
                next
            }
            controlPlane?.mirrorDeliveredMessage(
                recipientSessionId = targetId,
                senderSessionId = caller.sessionId,
                mode = effectiveMode,
                body = outgoing,
                sourceTurn = updated?.turnCount,
            )
            val guidance = when {
                downgraded -> "Provider does not support ${mode.name.lowercase()} delivery; fell back to ${effectiveMode.name.lowercase()}. $SEND_QUEUE_GUIDANCE"
                effectiveMode == TeamDeliveryMode.QUEUE -> SEND_QUEUE_GUIDANCE
                else -> SEND_ACTIVE_GUIDANCE
            }
            val structured = updated?.toJson()?.let { base ->
                JsonObject(
                    base + mapOf(
                        "requested_mode" to JsonPrimitive(mode.name),
                        "effective_mode" to JsonPrimitive(effectiveMode.name),
                        "guidance" to JsonPrimitive(guidance),
                    )
                )
            }
            val modeSummary = if (downgraded) {
                "${effectiveMode.name} (fallback from ${mode.name})"
            } else {
                effectiveMode.name
            }
            TeamToolResult(
                ok = true,
                text = "Delivered message to $targetId via $modeSummary. $guidance",
                structured = structured,
            )
        }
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

        val toCancel = registryMutex.withLock {
            if (targetId !in nodes) {
                return TeamToolResult(ok = false, text = "Target session not found: $targetId")
            }
            if (nodes[caller.sessionId]?.bindingEpoch != caller.bindingEpoch ||
                nodes[targetId]?.bindingEpoch != caller.bindingEpoch ||
                !isStrictDescendantLocked(caller.sessionId, targetId)) {
                return TeamToolResult(
                    ok = false,
                    text = "Access denied: session $targetId is not a descendant of ${caller.sessionId}",
                )
            }
            collectActiveSubtreePostOrderLocked(targetId)
        }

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
        if (!isControlPlaneActive || hasKeyedReceipt) {
            receiptScope?.let { journal?.save(it, evidence) } // If saving fails, recovery retains the last durable fact.
        }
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

    private fun collectActiveSubtreePostOrderLocked(rootId: String): List<String> {
        val result = mutableListOf<String>()
        fun dfs(id: String) {
            val children = nodes.values
                .filter { it.parentSessionId == id }
                .sortedBy { it.createdAtMs }
            for (child in children) {
                dfs(child.sessionId)
            }
            val node = nodes[id]
            if (node != null && !node.status.isTerminal) {
                result.add(id)
            }
        }
        dfs(rootId)
        return result
    }

    private fun clipSummary(raw: String): String {
        val trimmed = raw.trim()
        val limit = guardrails.summaryMaxChars.coerceAtLeast(1)
        if (trimmed.length <= limit) return trimmed
        if (limit <= 1) return trimmed.take(limit)
        return trimmed.take(limit - 1).trimEnd() + "…"
    }

    private fun parseAgentKind(raw: String): AgentKind? =
        AgentKind.entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) }

    private fun parseDeliveryMode(raw: String?): TeamDeliveryMode? {
        if (raw.isNullOrBlank()) return TeamDeliveryMode.QUEUE
        return TeamDeliveryMode.entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) }
    }

    private fun JsonObject.stringArg(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.booleanArg(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.booleanOrNull

    private fun JsonObject.targetSessionId(): String? =
        (stringArg("target_session_id") ?: stringArg("agent_id") ?: stringArg("session_id"))?.trim()?.takeIf { it.isNotBlank() }

    private fun TeamProviderCapabilities.toJson(): JsonObject = buildJsonObject {
        put("read_only", supportsReadOnly)
        put("worktree", supportsWorktree)
        put("steer", supportsSteer)
        put("queue", supportsQueue)
        put("interrupt", supportsInterrupt)
        put("multi_hop", supportsMultiHop)
    }

    private fun clipHandoffContext(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.length <= MAX_HANDOFF_CONTEXT_CHARS) return trimmed
        return trimmed.take(MAX_HANDOFF_CONTEXT_CHARS - 14).trimEnd() + " … [truncated]"
    }

    private fun formatHandoffContext(element: kotlinx.serialization.json.JsonElement?): String? {
        if (element == null) return null
        val formatted = when (element) {
            is JsonPrimitive -> element.takeIf { it.isString }?.contentOrNull?.trim()?.takeIf { it.isNotBlank() }
            is JsonObject -> buildString {
                fun appendField(label: String, key: String) {
                    val value = element[key] ?: return
                    when (value) {
                        is JsonPrimitive -> value.contentOrNull?.trim()?.takeIf { it.isNotBlank() }?.let {
                            if (isNotEmpty()) append("\n")
                            append("$label: $it")
                        }
                        is JsonArray -> {
                            val items = value.mapNotNull { item ->
                                (item as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotBlank)
                                    ?: item.toString().trim().takeIf { it.isNotBlank() && it != "null" }
                            }
                            if (items.isNotEmpty()) {
                                if (isNotEmpty()) append("\n")
                                append("$label:\n")
                                items.forEach { append("- $it\n") }
                                setLength(length - 1)
                            }
                        }
                        else -> value.toString().trim().takeIf { it.isNotBlank() && it != "null" }?.let {
                            if (isNotEmpty()) append("\n")
                            append("$label: $it")
                        }
                    }
                }
                appendField("Summary", "summary")
                appendField("Decisions", "decisions")
                appendField("Relevant Files", "files")
                appendField("Constraints", "constraints")
                appendField("Open Questions", "open_questions")
                val knownKeys = setOf("summary", "decisions", "files", "constraints", "open_questions")
                for ((k, v) in element) {
                    if (k !in knownKeys) {
                        val rendered = (v as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotBlank() }
                            ?: v.toString().trim().takeIf { it.isNotBlank() && it != "null" }
                        if (rendered != null) {
                            if (isNotEmpty()) append("\n")
                            append("$k: $rendered")
                        }
                    }
                }
            }.trim().takeIf { it.isNotBlank() }
            else -> null
        }
        return formatted?.let(::clipHandoffContext)
    }

    private fun TeamMemberProfile.toJson(): JsonObject = buildJsonObject {
        put("id", id)
        put("display_name", displayName)
        put("agent_kind", agentKind.name)
        put("model_id", modelId)
        put("role_description", roleDescription)
        put("available", available)
        put("capabilities", capabilities.toJson())
        if (roleInstructions.isNotBlank()) put("has_role_instructions", true)
        if (!acpProviderId.isNullOrBlank()) put("acp_provider_id", acpProviderId)
    }

    private fun TeamSessionNode.toJson(): JsonObject = buildJsonObject {
        put("session_id", sessionId)
        if (parentSessionId != null) put("parent_session_id", parentSessionId)
        put("root_session_id", rootSessionId)
        attempt?.let {
            put("task_id", it.taskId)
            put("attempt_id", it.attemptId)
            put("result_delivery", it.delivery.name)
        }
        put("depth", depth)
        put("profile_id", profileId)
        put("agent_kind", agentKind.name)
        put("model_id", modelId)
        put("title", title)
        if (parentSessionId != null) {
            put("role_instructions", roleInstructions)
            put("capabilities", capabilities.toJson())
        }
        if (worktreePath != null) put("worktree_path", worktreePath)
        put("read_only", readOnly)
        put("status", status.name)
        put("last_summary", lastSummary)
        put("turn_count", turnCount)
        put("created_at_ms", createdAtMs)
        put("updated_at_ms", updatedAtMs)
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
