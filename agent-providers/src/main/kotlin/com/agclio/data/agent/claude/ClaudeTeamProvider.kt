package com.agclio.data.agent.claude

import com.agclio.data.agent.AgentPreferences
import com.agclio.data.agent.acp.AcpPreferences
import com.agclio.data.agent.team.DotTurnObserver
import com.agclio.data.agent.team.DotNativeAssistantUpdates
import com.agclio.data.agent.team.DotNativeAssistantObservations
import com.agclio.data.agent.team.claudePublicAssistantRows
import kotlinx.coroutines.currentCoroutineContext
import com.agclio.data.agent.team.NativeTeamChild
import com.agclio.data.agent.team.TeamNativeOwner
import com.agclio.data.agent.team.NativeTeamOutcome
import com.agclio.data.agent.team.NativeTeamProvider
import com.agclio.data.agent.team.NativeTeamRuntime
import com.agclio.data.agent.team.workflowMcpEntry
import com.agclio.data.agent.team.isTeamNativeMedia
import com.agclio.data.agent.team.teamNativeMediaInputs
import com.agclio.data.agent.team.retainTeamMediaResources
import com.agclio.data.agent.team.TeamChildSpawnRequest
import com.agclio.data.agent.team.TeamDeliveryMode
import com.agclio.data.agent.team.TeamMemberProfile
import com.agclio.data.agent.team.TeamProviderCapabilities
import com.agclio.data.agent.team.TeamRuntimeBinding
import com.agclio.data.agent.team.TeamSessionStatus
import com.agclio.data.agent.team.TeamTurnFeed
import com.agclio.data.agent.team.formatTeamPromptWithAttachments
import com.agclio.data.agent.team.nativeTeamReasoningEffort
import com.agclio.data.agent.team.resolveValidatedTeamCwd
import com.agclio.data.local.LocalServerManager
import com.agclio.data.local.RustClaudeRuntime
import com.agclio.data.local.RustLocalBridge
import com.agclio.data.session.AgclioSessionClient
import com.agclio.data.session.ProviderId
import com.agclio.data.session.RunPhase
import com.agclio.data.session.SessionKey
import com.agclio.data.session.SessionSnapshot
import com.agclio.data.session.TeamDispatchClient
import com.agclio.data.session.toSessionAttachment
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.ChatAttachment
import android.app.Application
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** Native Claude Code team member provider backed by AgclioSessionClient + RustClaudeRuntime. */
internal class ClaudeTeamProvider(private val app: Application, private val currentHost: () -> RustLocalBridge.Session?) : NativeTeamProvider {
    override val kinds: Set<AgentKind> = setOf(AgentKind.CLAUDE)
    override val capabilities = TeamProviderCapabilities(
        supportsReadOnly = true,
        supportsWorktree = true,
        supportsSteer = true,
        supportsQueue = true,
        supportsInterrupt = true,
        supportsMultiHop = true,
    )
    private val client by lazy { ClaudeBridgeClient(context = app) }

    override fun supports(profile: TeamMemberProfile): Boolean =
        profile.agentKind == AgentKind.CLAUDE &&
            profile.acpProviderId == null &&
            AcpPreferences.get(app).selection(AgentKind.CLAUDE) != "acp"

    private fun enabled(kind: AgentKind): Boolean =
        !AgentPreferences.hasChosenSync(app) || kind in AgentPreferences.enabledSync(app)

    override suspend fun profiles(binding: TeamRuntimeBinding, filter: AgentKind?): List<TeamMemberProfile> {
        if (!binding.isLive() || (filter != null && filter != AgentKind.CLAUDE)) return emptyList()
        if (!enabled(AgentKind.CLAUDE) || !RustClaudeRuntime.managesLocal()) return emptyList()
        if (AcpPreferences.get(app).selection(AgentKind.CLAUDE) == "acp") return emptyList()

        val models = runCatching {
            client.info(cwd = binding.cwd, targetRuntimeId = binding.runtime.id)
                .getOrNull()?.info?.models.orEmpty()
                .filter { !it.disabled && it.value.isNotBlank() }
                .distinctBy { it.value }
                .map { info ->
                    TeamMemberProfile(
                        id = "claude:${info.value}",
                        displayName = info.presentationName(),
                        agentKind = AgentKind.CLAUDE,
                        modelId = info.value,
                    )
                }
        }.getOrElse { e ->
            if (e is CancellationException) throw e
            emptyList()
        }

        val customModels = runCatching {
            client.providers()
                .getOrNull()
                ?.takeIf { it.success }
                ?.providers.orEmpty()
                .flatMap { provider ->
                    val providerLabel = provider.name.ifBlank { provider.id }
                    provider.models
                        .filter { it.id.isNotBlank() }
                        .map { model ->
                            val ref = "@${provider.id}/${model.id}"
                            val modelName = model.name?.takeIf { it.isNotBlank() } ?: model.id
                            TeamMemberProfile(
                                id = "claude:$ref",
                                displayName = "$modelName · $providerLabel",
                                agentKind = AgentKind.CLAUDE,
                                modelId = ref,
                                roleDescription = "Custom Anthropic-compatible provider ($providerLabel).",
                            )
                        }
                }
        }.getOrElse { e ->
            if (e is CancellationException) throw e
            emptyList()
        }

        val combined = (models + customModels).distinctBy { it.modelId }
        if (combined.isNotEmpty()) return combined
        return if (binding.isLive() && RustClaudeRuntime.managesLocal()) {
            listOf(
                TeamMemberProfile(
                    id = "claude",
                    displayName = "Claude Code",
                    agentKind = AgentKind.CLAUDE,
                    modelId = "",
                    roleDescription = "Use the Claude Code CLI's native default.",
                )
            )
        } else {
            emptyList()
        }
    }

    override suspend fun prepare(binding: TeamRuntimeBinding, request: TeamChildSpawnRequest): NativeTeamChild =
        prepare(binding, request, null, null)

    internal suspend fun prepareDotRoot(
        binding: TeamRuntimeBinding,
        request: TeamChildSpawnRequest,
        team: NativeTeamRuntime,
    ): NativeTeamChild {
        val host = LocalServerManager.ensureRustHost(app)
        val enrollment = team.enroll(host) ?: error("Claude native Team MCP is unavailable")
        var child: Child? = null
        try {
            val ready = prepare(binding, request, team, enrollment)
            child = ready
            team.registerRoot(
                ready.id, AgentKind.CLAUDE, request.profile.modelId, request.title,
                enrollment, binding, canDispatch = ready::canDispatchAsRoot,
                isIdleForRetirement = ready::isIdleForRetirement, nativeOwner = ready.nativeOwner,
                autonomousDotWork = request.autonomousDotWork,
                deliver = ready::message,
            )
            return ready
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                runCatching { child?.close() }
                if (child == null) team.revoke(enrollment)
            }
            throw failure
        }
    }

    private suspend fun prepare(
        binding: TeamRuntimeBinding,
        request: TeamChildSpawnRequest,
        rootTeam: NativeTeamRuntime?,
        enrollment: NativeTeamRuntime.Enrollment?,
    ): Child {
        check(binding.isLive() && enabled(AgentKind.CLAUDE) && RustClaudeRuntime.managesLocal()) {
            "Claude native provider or runtime is unavailable."
        }
        val cwd = resolveValidatedTeamCwd(binding, request.worktreePath)
        val childId = UUID.randomUUID().toString()
        if (request.isolatedDotBranch || request.dotImMode) {
            com.agclio.data.agent.team.DotIsolatedSessionRegistry.get(app).register(childId)
        }
        val workflow = if (request.dotImMode) null else workflowMcpEntry(app, AgentKind.CLAUDE, request.workSurface, lockedRole = request.profile.id)
        val teamEndpoint = enrollment?.endpoint ?: request.teamMcpEndpoint
        val mcpConfig = if (request.dotImMode || (workflow == null && teamEndpoint == null)) null
            else buildTeamMcpConfig(teamEndpoint, workflow)
        val spawn = BridgeConfigFrame(
            cwd = cwd,
            model = request.profile.modelId.ifBlank { "default" },
            permission_mode = when {
                request.readOnly -> "plan"
                request.autonomousDotWork -> "bypassPermissions"
                else -> "acceptEdits"
            },
            effort = nativeTeamReasoningEffort(request.reasoningEffort),
            thinking = "on",
            mcp_config = mcpConfig,
            disallowed_tools = if (request.dotImMode) listOf("*") else null,
            disable_slash_commands = if (request.dotImMode) true else null,
            setting_sources = if (request.dotImMode) "user" else null,
        )
        val child = Child(childId, spawn, binding, rootTeam, enrollment)
        child.prepareNative()
        return child
    }

    private inner class Child(
        override val id: String,
        private val spawn: BridgeConfigFrame,
        private val binding: TeamRuntimeBinding,
        private val rootTeam: NativeTeamRuntime?,
        private val rootEnrollment: NativeTeamRuntime.Enrollment?,
    ) : NativeTeamChild, DotTurnObserver {
        @Volatile private var canceled = false
        private val cleanedUp = AtomicBoolean(false)
        private val key = SessionKey(binding.profile, ProviderId.CLAUDE, id)
        private var owner: com.agclio.data.local.RustClaudeSessionBinding? = null
        override val nativeOwner: TeamNativeOwner?
            get() = owner?.takeIf { it.isCurrent() && binding.isLive() }?.let {
                TeamNativeOwner(key.profile, key.provider.wire, key.conversationId, binding.runtime.id, it.generation.toString())
            }
        override var turnFeed: TeamTurnFeed? = null
            private set
        private var dispatch: TeamDispatchClient? = null
        private var lastObserved: SessionSnapshot? = null
        @Volatile private var latestOwned: SessionSnapshot? = null
        private fun route(): Map<String, String> = mapOf("x-agclio-team-generation" to checkNotNull(owner).generation.toString())
        private fun runtimeHeaders(): Map<String, String> = mapOf(AgclioSessionClient.INSTANCE_ID_HEADER to binding.runtime.id)
        private fun liveOwner() = owner?.isCurrent() == true && binding.isLive()

        private fun belongs(snapshot: SessionSnapshot): Boolean {
            val currentOwner = owner ?: return false
            if (!currentOwner.isCurrent() || !binding.isLive() || snapshot.key != key) return false
            val meta = snapshot.canonicalMeta
            return meta.runtimeId == binding.runtime.id && meta.ownerGeneration == currentOwner.generation.toString()
        }

        private fun receiptOf(snapshot: SessionSnapshot) =
            snapshot.canonicalMeta.terminalReceipt?.takeIf { belongs(snapshot) }

        private suspend fun sendNative(text: String, attachments: List<ChatAttachment>, mode: TeamDeliveryMode? = null): Result<kotlinx.serialization.json.JsonElement> {
            if (!liveOwner()) return Result.failure(IllegalStateException("Claude Team owner changed"))
            val imageItems = attachments.filter { it.isImage && !it.isTeamNativeMedia() && !it.base64.isNullOrBlank() }.map { it.toSessionAttachment().copy(path = "", url = null, reference = false) }
            return checkNotNull(dispatch).dispatchSend(
                key, binding.runtime.id, JsonPrimitive(formatTeamPromptWithAttachments(text, attachments)), imageItems + attachments.teamNativeMediaInputs(),
                params = buildJsonObject { retainTeamMediaResources(app, attachments); mode?.let { if(it == TeamDeliveryMode.STEER) put("deliveryMode", "steer") else put("teamDeliveryMode", it.name.lowercase()) } }, extraHeaders = route(),
            )
        }

        suspend fun prepareNative() {
            try {
                RustClaudeRuntime.prepareSend(
                    id, JSONObject(ClaudeJson.encodeToString(spawn)), existing = false,
                    expectedProfile = binding.profile, expectedRuntimeId = binding.runtime.id,
                    trustedTeamMcpConfig = spawn.mcp_config?.let { JSONObject(it.toString()) },
                )
                val exact = checkNotNull(RustClaudeRuntime.chatBinding(id)) { "Claude host did not establish a live owner" }
                val host = checkNotNull(currentHost()) { "Team host unavailable" }
                check(exact.isCurrent() && host.isAlive && LocalServerManager.rustHostConnection().generation == host.generation)
                owner = exact
                val sessionClient = AgclioSessionClient({ host.baseUrl }, { mapOf(host.authHeaderName to "1") })
                val opened = sessionClient.resumeSession(key, extraHeaders = runtimeHeaders()).getOrThrow()
                check(opened.key == key && opened.canonicalMeta.runtimeId == binding.runtime.id && exact.isCurrent()) { "Claude Team owner changed" }
                // Claude publishes its receipt before projecting the rest of the same Rust event.
                turnFeed = TeamTurnFeed(sessionClient, key, ::liveOwner, runtimeHeaders(), reconcileTerminal = true)
                lastObserved = opened
                latestOwned = opened
                dispatch = TeamDispatchClient({ host.baseUrl }, { mapOf(host.authHeaderName to "1") }, readTimeoutSeconds = 150)
                if (spawn.mcp_config != null) {
                    val observed = sessionClient.nativeAction(key, "mcp_status", buildJsonObject { put("live", true) }, runtimeId = binding.runtime.id).getOrThrow() as? JsonObject
                    val payload = observed?.get("response") as? JsonObject
                    val expected = (spawn.mcp_config["mcpServers"] as? JsonObject)?.keys.orEmpty()
                    val connected = (payload?.get("mcpServers") as? kotlinx.serialization.json.JsonArray)
                        .orEmpty().mapNotNull { row ->
                            val item = row as? JsonObject
                            if ((item?.get("status") as? JsonPrimitive)?.contentOrNull == "connected")
                                (item?.get("name") as? JsonPrimitive)?.contentOrNull else null
                        }.toSet()
                    val native = (observed?.get("subtype") as? JsonPrimitive)?.contentOrNull == "success"
                    check(native && connected.containsAll(expected) && exact.isCurrent()) {
                        "Claude native MCP is not connected: ${(expected - connected).joinToString()}"
                    }
                }
            } catch (failure: Throwable) {
                withContext(NonCancellable) { runCatching { owner?.takeIf { it.isCurrent() }?.control("stop") } }
                cleanup()
                throw failure
            }
        }

        override suspend fun run(
            prompt: String,
            update: suspend (TeamSessionStatus) -> Unit,
            onText: suspend (String) -> Unit,
        ): NativeTeamOutcome = runWithAttachments(prompt, emptyList(), update, onText)

        override suspend fun runWithAttachments(
            prompt: String,
            attachments: List<ChatAttachment>,
            update: suspend (TeamSessionStatus) -> Unit,
            onText: suspend (String) -> Unit,
        ): NativeTeamOutcome {
            if (canceled) return NativeTeamOutcome(TeamSessionStatus.CANCELLED)
            if (!binding.isLive() || !RustClaudeRuntime.managesLocal()) {
                return NativeTeamOutcome(TeamSessionStatus.FAILED, "Claude runtime is unavailable.")
            }
            if (!liveOwner()) return NativeTeamOutcome(TeamSessionStatus.FAILED, "Claude Team owner changed")
            val outcome = observeTurn(update, onText) {
                val receipt = sendNative(prompt, attachments)
                receipt.exceptionOrNull()?.let { if (it is CancellationException) throw it }
                val written = (receipt.getOrNull() as? JsonObject)?.get("written") == JsonPrimitive(true)
                if (written) update(TeamSessionStatus.RUNNING)
                written
            }
            if (outcome.status != TeamSessionStatus.COMPLETED || canceled) {
                cleanup()
            }
            return outcome
        }

        override suspend fun queueAndObserveTurn(
            text: String,
            onText: suspend (String) -> Unit,
        ): NativeTeamOutcome? = queueAndObserveTurnWithAttachments(text, emptyList(), onText)

        override suspend fun queueAndObserveTurnWithAttachments(
            text: String,
            attachments: List<ChatAttachment>,
            onText: suspend (String) -> Unit,
        ): NativeTeamOutcome? {
            if (canceled) return NativeTeamOutcome(TeamSessionStatus.CANCELLED)
            if (!binding.isLive() || !RustClaudeRuntime.managesLocal()) {
                cleanup()
                return NativeTeamOutcome(TeamSessionStatus.FAILED, "Claude runtime is unavailable.")
            }
            if (!liveOwner() || cleanedUp.get()) {
                cleanup()
                return NativeTeamOutcome(TeamSessionStatus.FAILED, "Claude Team owner changed")
            }
            val outcome = observeTurn(update = {}, onText = onText) {
                val receipt = sendNative(text, attachments, TeamDeliveryMode.QUEUE)
                receipt.exceptionOrNull()?.let { throw it }
                (receipt.getOrNull() as? JsonObject)?.get("written") == JsonPrimitive(true)
            }
            if (outcome.status != TeamSessionStatus.COMPLETED || canceled) {
                cleanup()
            }
            return outcome
        }

        override suspend fun awaitNextTurn(
            update: suspend (TeamSessionStatus) -> Unit,
            onText: suspend (String) -> Unit,
        ): NativeTeamOutcome? {
            if (canceled || !liveOwner() || cleanedUp.get()) {
                cleanup()
                return null
            }
            val outcome = observeTurn(update, onText, enqueue = null)
            if (outcome.status != TeamSessionStatus.COMPLETED || canceled) {
                cleanup()
            }
            return outcome
        }

        private suspend fun observeTurn(
            update: suspend (TeamSessionStatus) -> Unit,
            onText: suspend (String) -> Unit,
            enqueue: (suspend () -> Boolean)?,
        ): NativeTeamOutcome {
            val feed = turnFeed ?: return NativeTeamOutcome(TeamSessionStatus.FAILED, "Claude session unavailable.")
            fun failure(text: String) = NativeTeamOutcome(
                if (canceled) TeamSessionStatus.CANCELLED else TeamSessionStatus.FAILED, text,
            )
            return try {
                if (canceled || !liveOwner()) return failure(if (canceled) "" else "Claude Team owner changed")
                val now = feed.initialSnapshot()
                val initial = if (enqueue == null) (lastObserved ?: now) else now
                if (!belongs(now) || initial.bridgeEpoch != now.bridgeEpoch) return failure("Claude Team owner changed")
                val before = initial.messages.associate { it.id to it.text }
                val baselineTurnId = receiptOf(initial)?.turnId
                var lastAssistantText = ""
                var lastFallback = ""
                val nativeUpdates = currentCoroutineContext()[DotNativeAssistantUpdates]
                val nativeObservations = DotNativeAssistantObservations()
                feed.observe(begin = enqueue?.let { once ->
                    suspend { if (once()) null else failure("Failed to send prompt to Claude child.") }
                }) consume@ { frame ->
                    if (canceled) return@consume TeamTurnFeed.Decision.Settled(failure(lastAssistantText))
                    frame.disconnected?.let {
                        return@consume TeamTurnFeed.Decision.Settled(failure(it.message?.takeIf(String::isNotBlank) ?: lastAssistantText))
                    }
                    if (frame.gap) return@consume TeamTurnFeed.Decision.Reconnect
                    val snapshot = frame.snapshot ?: return@consume TeamTurnFeed.Decision.Await
                    if (!belongs(snapshot) || snapshot.bridgeEpoch != initial.bridgeEpoch) {
                        return@consume TeamTurnFeed.Decision.Settled(failure(lastAssistantText))
                    }
                    latestOwned = snapshot
                    val receipt = receiptOf(snapshot)
                    val turnId = receipt?.turnId
                    val terminal = receipt != null && !turnId.isNullOrBlank() && turnId != baselineTurnId
                    frame.project(terminal)
                    if (nativeUpdates != null) {
                        val rows = claudePublicAssistantRows(snapshot, before)
                        val projected = nativeObservations.project(snapshot, rows, terminal, rows.joinToString("\n") { it.text })
                        projected.changes.forEach { nativeUpdates.publish(it) }
                        if (!nativeUpdates.observationOnly) {
                            projected.fallback?.let { if (it != lastFallback) { lastFallback = it; onText(it) } }
                            if (projected.summary.isNotBlank()) lastAssistantText = projected.summary
                        }
                    }
                    if (nativeUpdates == null || nativeUpdates.observationOnly) {
                        val changedText = snapshot.messages
                            .filter { it.role == "assistant" && before[it.id] != it.text }
                            .joinToString("\n") { it.text }
                            .trim()
                        if (changedText.isNotBlank() && changedText != lastAssistantText) {
                            lastAssistantText = changedText
                            onText(changedText)
                        }
                    }
                    when (snapshot.runState.phase) {
                        RunPhase.RUNNING -> update(TeamSessionStatus.RUNNING)
                        RunPhase.WAITING_APPROVAL -> {
                            val waitingInput = snapshot.pendingApprovals.any {
                                it.kind == "can_use_tool" && it.title == "AskUserQuestion"
                            }
                            update(if (waitingInput) TeamSessionStatus.WAITING_INPUT else TeamSessionStatus.WAITING_APPROVAL)
                        }
                        RunPhase.CANCELLING -> update(TeamSessionStatus.CANCEL_REQUESTED)
                        else -> Unit
                    }
                    if (terminal) {
                        lastObserved = snapshot
                        val receiptPhase = receipt.phase
                        val summary = lastAssistantText.takeIf { nativeUpdates != null && !nativeUpdates.observationOnly && it.isNotBlank() }
                            ?: receipt.summary?.takeIf { it.isNotBlank() }
                            ?: lastAssistantText.ifBlank { snapshot.runState.error.orEmpty() }
                        val status = when {
                            canceled -> TeamSessionStatus.CANCELLED
                            receiptPhase == "COMPLETED" -> TeamSessionStatus.COMPLETED
                            receiptPhase == "CANCELED" || receiptPhase == "CANCELLED" -> TeamSessionStatus.CANCELLED
                            else -> TeamSessionStatus.FAILED
                        }
                        TeamTurnFeed.Decision.Settled(NativeTeamOutcome(status, summary))
                    } else TeamTurnFeed.Decision.Await
                } ?: failure(lastAssistantText)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                failure(error.message ?: "Claude child stream failed.")
            }
        }

        fun canDispatchAsRoot(): Boolean {
            val snapshot = latestOwned ?: return false
            if (rootTeam == null || canceled || !liveOwner() || !belongs(snapshot)) return false
            val mode = (snapshot.configOptions.firstOrNull { it.id == "permission_mode" }?.value as? JsonPrimitive)?.contentOrNull
            // Match the actual native write-capable mode used for this root. Plan/read-only
            // roots cannot dispatch children merely because a launch requested write access.
            return mode == "acceptEdits"
        }

        suspend fun isIdleForRetirement(): Boolean {
            val feed = turnFeed ?: return false
            return try {
                val snapshot = feed.initialSnapshot()
                belongs(snapshot) && snapshot.runState.phase == RunPhase.IDLE
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
        }

        private fun cleanup() {
            cleanedUp.compareAndSet(false, true)
        }

        override suspend fun message(text: String, mode: TeamDeliveryMode): Boolean =
            messageWithAttachments(text, emptyList(), mode)

        override suspend fun messageWithAttachments(
            text: String,
            attachments: List<ChatAttachment>,
            mode: TeamDeliveryMode,
        ): Boolean {
            if (canceled || !binding.isLive()) return false
            val receipt = sendNative(text, attachments, mode)
            receipt.exceptionOrNull()?.let { if (it is CancellationException) throw it }
            return (receipt.getOrNull() as? JsonObject)?.get("written") == JsonPrimitive(true)
        }

        override suspend fun close() {
            if (!canceled) {
                canceled = true
                runCatching { owner?.takeIf { it.isCurrent() }?.control("stop") }
            }
            cleanup()
            val team = rootTeam
            val enrollment = rootEnrollment
            if (team != null && enrollment != null && !team.stopRoot(id, enrollment)) {
                team.revoke(enrollment)
            }
        }

        override suspend fun cancel(): Boolean {
            if (canceled) return false
            canceled = true
            val cancelled = if (liveOwner()) dispatch?.dispatchCancel(key, binding.runtime.id, route()) else null
            val stopped = runCatching { owner?.takeIf { it.isCurrent() }?.control("stop")?.let { JSONObject(it).optBoolean("success") } == true }
            cleanup()
            return cancelled?.isSuccess == true || stopped.getOrDefault(false)
        }
    }
}

private fun buildTeamMcpConfig(
    endpoint: com.agclio.data.local.RustPublicServices.TeamMcpEndpoint?,
    workflow: Pair<String, JsonObject>?,
): JsonObject = buildJsonObject {
    put("mcpServers", buildJsonObject {
        endpoint?.let { put("agclio_team", com.agclio.data.agent.extensions.teamMcpConfig(it, AgentKind.CLAUDE)) }
        workflow?.let { (name, config) -> put(name, config) }
    })
}
