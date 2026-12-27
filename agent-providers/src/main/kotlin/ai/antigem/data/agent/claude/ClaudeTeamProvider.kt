package ai.antigem.data.agent.claude

import ai.antigem.data.agent.AgentPreferences
import ai.antigem.data.agent.acp.AcpPreferences
import ai.antigem.data.agent.team.NativeTeamChild
import ai.antigem.data.agent.team.TeamNativeOwner
import ai.antigem.data.agent.team.NativeTeamOutcome
import ai.antigem.data.agent.team.NativeTeamProvider
import ai.antigem.data.agent.team.TeamChildSpawnRequest
import ai.antigem.data.agent.team.TeamDeliveryMode
import ai.antigem.data.agent.team.TeamMemberProfile
import ai.antigem.data.agent.team.TeamProviderCapabilities
import ai.antigem.data.agent.team.TeamRuntimeBinding
import ai.antigem.data.agent.team.TeamSessionStatus
import ai.antigem.data.agent.team.formatTeamPromptWithAttachments
import ai.antigem.data.agent.team.resolveValidatedTeamCwd
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.RustClaudeRuntime
import ai.antigem.data.local.RustLocalBridge
import ai.antigem.data.session.AgclioSessionClient
import ai.antigem.data.session.ProviderId
import ai.antigem.data.session.RunPhase
import ai.antigem.data.session.SessionKey
import ai.antigem.data.session.SessionSnapshot
import ai.antigem.data.session.TeamDispatchClient
import ai.antigem.data.session.toSessionAttachment
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatAttachment
import android.app.Application
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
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

    override suspend fun prepare(binding: TeamRuntimeBinding, request: TeamChildSpawnRequest): NativeTeamChild {
        check(binding.isLive() && enabled(AgentKind.CLAUDE) && RustClaudeRuntime.managesLocal()) {
            "Claude native provider or runtime is unavailable."
        }
        val cwd = resolveValidatedTeamCwd(binding, request.worktreePath)
        val childId = UUID.randomUUID().toString()
        if (request.isolatedDotBranch || request.dotImMode) {
            ai.antigem.data.agent.team.DotIsolatedSessionRegistry.get(app).register(childId)
        }
        val spawn = BridgeConfigFrame(
            cwd = cwd,
            model = request.profile.modelId.ifBlank { "default" },
            permission_mode = if (request.readOnly) "plan" else "acceptEdits",
            effort = request.reasoningEffort?.lowercase()?.takeIf { it in setOf("low", "medium", "high") } ?: "default",
            thinking = "on",
            mcp_config = if (request.dotImMode) null else request.teamMcpEndpoint?.let { buildTeamMcpConfig(it) },
            disallowed_tools = if (request.dotImMode) listOf("*") else null,
            disable_slash_commands = if (request.dotImMode) true else null,
            setting_sources = if (request.dotImMode) "user" else null,
        )
        val child = Child(childId, spawn, binding)
        child.prepareNative()
        return child
    }

    private inner class Child(
        override val id: String,
        private val spawn: BridgeConfigFrame,
        private val binding: TeamRuntimeBinding,
    ) : NativeTeamChild {
        @Volatile private var canceled = false
        private val cleanedUp = AtomicBoolean(false)
        private val key = SessionKey(binding.profile, ProviderId.CLAUDE, id)
        private var owner: ai.antigem.data.local.RustClaudeSessionBinding? = null
        override val nativeOwner: TeamNativeOwner?
            get() = owner?.takeIf { it.isCurrent() && binding.isLive() }?.let {
                TeamNativeOwner(key.profile, key.provider.wire, key.conversationId, binding.runtime.id, it.generation.toString())
            }
        private var session: AgclioSessionClient? = null
        private var dispatch: TeamDispatchClient? = null
        private var lastObserved: SessionSnapshot? = null
        private fun route(): Map<String, String> = mapOf("x-agclio-team-generation" to checkNotNull(owner).generation.toString())
        private fun runtimeHeaders(): Map<String, String> = mapOf(AgclioSessionClient.INSTANCE_ID_HEADER to binding.runtime.id)
        private fun liveOwner() = owner?.isCurrent() == true && binding.isLive()

        private fun belongs(snapshot: SessionSnapshot): Boolean {
            val currentOwner = owner ?: return false
            if (!currentOwner.isCurrent() || !binding.isLive() || snapshot.key != key) return false
            val claudeOwner = (snapshot.nativeExt as? JsonObject)?.get("claudeOwner") as? JsonObject ?: return false
            val runtimeId = (claudeOwner["runtimeId"] as? JsonPrimitive)?.contentOrNull
            val generation = (claudeOwner["generation"] as? JsonPrimitive)?.longOrNull
            return runtimeId == binding.runtime.id && generation == currentOwner.generation
        }

        private fun receiptOf(snapshot: SessionSnapshot): JsonObject? {
            val currentOwner = owner ?: return null
            val receipt = (snapshot.nativeExt as? JsonObject)?.get("teamTurnReceipt") as? JsonObject ?: return null
            val runtimeId = (receipt["runtimeId"] as? JsonPrimitive)?.contentOrNull
            val generation = (receipt["generation"] as? JsonPrimitive)?.contentOrNull
            return receipt.takeIf { runtimeId == binding.runtime.id && generation == currentOwner.generation.toString() }
        }

        private suspend fun sendNative(text: String, attachments: List<ChatAttachment>, mode: TeamDeliveryMode? = null): Result<kotlinx.serialization.json.JsonElement> {
            if (!liveOwner()) return Result.failure(IllegalStateException("Claude Team owner changed"))
            val imageItems = attachments.filter { it.isImage && !it.base64.isNullOrBlank() }.map { it.toSessionAttachment().copy(path = "", url = null, reference = false) }
            return checkNotNull(dispatch).dispatchSend(
                key, binding.runtime.id, JsonPrimitive(formatTeamPromptWithAttachments(text, attachments)), imageItems,
                params = buildJsonObject { mode?.let { put("teamDeliveryMode", it.name.lowercase()) } }, extraHeaders = route(),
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
                session = sessionClient
                lastObserved = opened
                dispatch = TeamDispatchClient({ host.baseUrl }, { mapOf(host.authHeaderName to "1") }, readTimeoutSeconds = 150)
                if (spawn.mcp_config != null) {
                    val observed = sessionClient.nativeAction(key, "mcp_status", buildJsonObject { put("live", true) }, runtimeId = binding.runtime.id).getOrThrow() as? JsonObject
                    val payload = observed?.get("response") as? JsonObject
                    val native = (observed?.get("subtype") as? JsonPrimitive)?.contentOrNull == "success" && (payload?.get("mcpServers") as? kotlinx.serialization.json.JsonArray)?.any { row ->
                        val item = row as? JsonObject
                        (item?.get("name") as? JsonPrimitive)?.contentOrNull == "agclio_team" && (item?.get("status") as? JsonPrimitive)?.contentOrNull == "connected"
                    } == true
                    check(native && exact.isCurrent()) { "Claude native Team MCP is not connected" }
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
        ): NativeTeamOutcome = coroutineScope {
            val sessionClient = session ?: return@coroutineScope NativeTeamOutcome(TeamSessionStatus.FAILED, "Claude session unavailable.")
            try {
                if (canceled) return@coroutineScope NativeTeamOutcome(TeamSessionStatus.CANCELLED)
                if (!liveOwner()) return@coroutineScope NativeTeamOutcome(TeamSessionStatus.FAILED, "Claude Team owner changed")
                val now = sessionClient.snapshot(key, extraHeaders = runtimeHeaders()).getOrThrow()
                val initial = if (enqueue == null) (lastObserved ?: now) else now
                if (!belongs(now) || initial.bridgeEpoch != now.bridgeEpoch) {
                    return@coroutineScope NativeTeamOutcome(TeamSessionStatus.FAILED, "Claude Team owner changed")
                }
                val before = initial.messages.associate { it.id to it.text }
                val baselineTurnId = (receiptOf(initial)?.get("turnId") as? JsonPrimitive)?.contentOrNull
                var pending = enqueue
                var result: NativeTeamOutcome? = null
                var lastAssistantText = ""
                repeat(2) {
                    if (result != null) return@repeat
                    sessionClient.openStream(key, extraHeaders = runtimeHeaders()).use { stream ->
                        val resync = MutableStateFlow(false)
                        val watch = launch(start = CoroutineStart.UNDISPATCHED) {
                            stream.resyncRequests.collect { resync.value = true }
                        }
                        try {
                            if (pending != null) {
                                val once = pending!!
                                pending = null
                                if (!once()) {
                                    result = NativeTeamOutcome(
                                        if (canceled) TeamSessionStatus.CANCELLED else TeamSessionStatus.FAILED,
                                        "Failed to send prompt to Claude child.",
                                    )
                                    return@use
                                }
                            }
                            combine(stream.snapshot, stream.disconnect, resync) { s, d, r -> Triple(s, d, r) }.first { (s, d, r) ->
                                if (canceled) {
                                    result = NativeTeamOutcome(TeamSessionStatus.CANCELLED, lastAssistantText)
                                    true
                                } else if (d != null) {
                                    result = NativeTeamOutcome(
                                        if (canceled) TeamSessionStatus.CANCELLED else TeamSessionStatus.FAILED,
                                        d.message?.takeIf { it.isNotBlank() } ?: lastAssistantText,
                                    )
                                    true
                                } else if (r) {
                                    true
                                } else if (s == null) {
                                    false
                                } else if (!belongs(s) || s.bridgeEpoch != initial.bridgeEpoch) {
                                    result = NativeTeamOutcome(
                                        if (canceled) TeamSessionStatus.CANCELLED else TeamSessionStatus.FAILED,
                                        lastAssistantText,
                                    )
                                    true
                                } else {
                                    val changedText = s.messages
                                        .filter { it.role == "assistant" && before[it.id] != it.text }
                                        .joinToString("\n") { it.text }
                                        .trim()
                                    if (changedText.isNotBlank() && changedText != lastAssistantText) {
                                        lastAssistantText = changedText
                                        onText(changedText)
                                    }
                                    when (s.runState.phase) {
                                        RunPhase.RUNNING -> update(TeamSessionStatus.RUNNING)
                                        RunPhase.WAITING_APPROVAL -> {
                                            val waitingInput = s.pendingApprovals.any {
                                                it.kind == "can_use_tool" && it.title == "AskUserQuestion"
                                            }
                                            update(if (waitingInput) TeamSessionStatus.WAITING_INPUT else TeamSessionStatus.WAITING_APPROVAL)
                                        }
                                        RunPhase.CANCELLING -> update(TeamSessionStatus.CANCEL_REQUESTED)
                                        else -> Unit
                                    }
                                    val receipt = receiptOf(s)
                                    val turnId = (receipt?.get("turnId") as? JsonPrimitive)?.contentOrNull
                                    if (receipt != null && !turnId.isNullOrBlank() && turnId != baselineTurnId) {
                                        lastObserved = s
                                        val receiptStatus = (receipt["status"] as? JsonPrimitive)?.contentOrNull
                                        val summary = (receipt["summary"] as? JsonPrimitive)?.contentOrNull
                                            ?.takeIf { it.isNotBlank() }
                                            ?: lastAssistantText.ifBlank { s.runState.error.orEmpty() }
                                        val status = when {
                                            canceled -> TeamSessionStatus.CANCELLED
                                            receiptStatus == "COMPLETED" -> TeamSessionStatus.COMPLETED
                                            receiptStatus == "CANCELLED" -> TeamSessionStatus.CANCELLED
                                            else -> TeamSessionStatus.FAILED
                                        }
                                        result = NativeTeamOutcome(status, summary)
                                        true
                                    } else {
                                        false
                                    }
                                }
                            }
                        } finally {
                            watch.cancel()
                        }
                    }
                }
                result ?: NativeTeamOutcome(
                    if (canceled) TeamSessionStatus.CANCELLED else TeamSessionStatus.FAILED,
                    lastAssistantText,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                NativeTeamOutcome(
                    if (canceled) TeamSessionStatus.CANCELLED else TeamSessionStatus.FAILED,
                    e.message ?: "Claude child stream failed.",
                )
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

private fun buildTeamMcpConfig(endpoint: ai.antigem.data.local.RustPublicServices.TeamMcpEndpoint): JsonObject = buildJsonObject {
    put("mcpServers", buildJsonObject {
        put("agclio_team", buildJsonObject {
            put("type", "http")
            put("url", endpoint.url)
            put("headers", buildJsonObject {
                endpoint.headers.forEach { (name, value) -> put(name, value) }
            })
        })
    })
}
