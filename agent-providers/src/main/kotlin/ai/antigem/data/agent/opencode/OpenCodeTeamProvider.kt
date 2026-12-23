package ai.antigem.data.agent.opencode

import ai.antigem.data.agent.AgentPreferences
import ai.antigem.data.agent.acp.AcpPreferences
import ai.antigem.data.agent.extensions.reconcileLocalTeamMcp
import ai.antigem.data.agent.extensions.scopedTeamMcpName
import ai.antigem.data.local.RustPublicServices
import android.content.Context
import android.util.Log
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ai.antigem.data.agent.team.NativeTeamChild
import ai.antigem.data.agent.team.NativeTeamOutcome
import ai.antigem.data.agent.team.NativeTeamProvider
import ai.antigem.data.agent.team.TeamChildSpawnRequest
import ai.antigem.data.agent.team.TeamDeliveryMode
import ai.antigem.data.agent.team.TeamMemberProfile
import ai.antigem.data.agent.team.TeamProviderCapabilities
import ai.antigem.data.agent.team.TeamRuntimeBinding
import ai.antigem.data.agent.team.TeamSessionStatus
import ai.antigem.data.agent.team.resolveValidatedTeamCwd
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.agent.team.formatTeamPromptWithAttachments
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.MessageRole
import android.app.Application
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.URLEncoder

/** Native OpenCode provider for spawning and driving child team sessions. */
internal class OpenCodeTeamProvider(private val app: Application) : NativeTeamProvider {
    override val kinds: Set<AgentKind> = setOf(AgentKind.OPENCODE)
    override val capabilities = TeamProviderCapabilities(
        supportsReadOnly = true,
        supportsWorktree = true,
        supportsSteer = true,
        supportsQueue = true,
        supportsInterrupt = false,
        supportsMultiHop = true,
    )

    override fun supports(profile: TeamMemberProfile): Boolean =
        profile.agentKind == AgentKind.OPENCODE &&
            profile.acpProviderId == null &&
            !profile.id.startsWith("opencode-acp") &&
            AcpPreferences.get(app).selection(AgentKind.OPENCODE) != "acp"

    override suspend fun profiles(
        binding: TeamRuntimeBinding,
        filter: AgentKind?,
    ): List<TeamMemberProfile> {
        if (filter != null && filter != AgentKind.OPENCODE) return emptyList()
        if (!binding.isLive() || !enabled() || AuthPreferences.isRemoteEndpoint()) return emptyList()
        if (AcpPreferences.get(app).selection(AgentKind.OPENCODE) == "acp") return emptyList()

        val backend = OpenCodeSessionFacade.activeInstance
        if (backend != null && backend.state.value == OpenCodeState.READY) {
            val models = backend.availableModels.value
            if (models.isNotEmpty()) {
                return models.map { model ->
                    TeamMemberProfile(
                        id = "opencode:${model.id}",
                        displayName = model.displayName.ifBlank { model.id },
                        agentKind = AgentKind.OPENCODE,
                        modelId = model.id,
                    )
                }
            }
        }
        if (backend != null && backend.state.value.isBlocking) return emptyList()
        return listOf(
            TeamMemberProfile(
                id = "opencode",
                displayName = "OpenCode",
                agentKind = AgentKind.OPENCODE,
                modelId = "",
                roleDescription = "OpenCode native default model.",
            )
        )
    }

    override suspend fun prepare(
        binding: TeamRuntimeBinding,
        request: TeamChildSpawnRequest,
    ): NativeTeamChild {
        check(binding.isLive() && enabled() && !AuthPreferences.isRemoteEndpoint()) {
            "OpenCode native provider or runtime is unavailable."
        }
        check(supports(request.profile)) { "OpenCode native provider does not support ${request.profile.id}." }
        val backend = OpenCodeSessionFacade.activeInstance
            ?: error("OpenCode backend is unavailable.")
        val dir = resolveValidatedTeamCwd(binding, request.worktreePath)
        val scope = backend.client.catalogLocation(expectedRuntimeId = binding.runtime.id)
        check(scope.native) { "OpenCode native runtime scope is unavailable." }
        val childId = OpenCodeSessionFacade.newId("ses", descending = true)
        if (request.isolatedDotBranch || request.dotImMode) {
            ai.antigem.data.agent.team.DotIsolatedSessionRegistry.get(app).register(childId)
        }
        return Child(
            backend = backend,
            childId = childId,
            cwd = dir,
            scope = scope,
            binding = binding,
            request = request,
        )
    }

    private fun enabled(): Boolean =
        !AgentPreferences.hasChosenSync(app) || AgentKind.OPENCODE in AgentPreferences.enabledSync(app)

    private inner class Child(
        private val backend: OpenCodeSessionFacade,
        private val childId: String,
        private val cwd: String,
        private val scope: OpenCodeBridgeClient.McpLocation,
        private val binding: TeamRuntimeBinding,
        private val request: TeamChildSpawnRequest,
    ) : NativeTeamChild {
        override val id: String = childId

        @Volatile
        private var sessionCreated = false

        @Volatile
        private var canceled = false

        @Volatile
        private var mcpServerName: String? = null

        private fun buildOpenCodePromptBody(msgId: String, text: String, attachments: List<ChatAttachment>) =
            buildJsonObject {
                put("id", msgId)
                put("text", formatTeamPromptWithAttachments(text, attachments))
                val imageFiles = attachments.mapNotNull { att ->
                    val b64 = att.base64?.takeIf { att.isImage && it.isNotBlank() } ?: return@mapNotNull null
                    val mime = att.mimeType?.takeIf { it.isNotBlank() } ?: "image/jpeg"
                    buildJsonObject {
                        put("uri", "data:$mime;base64,$b64")
                        put("name", att.name)
                        put("source", buildJsonObject { put("type", "inline") })
                    }
                }
                if (imageFiles.isNotEmpty()) {
                    put("files", kotlinx.serialization.json.JsonArray(imageFiles))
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
            check(binding.isLive()) { "The original OpenCode runtime is unavailable." }

            if (!request.dotImMode) request.teamMcpEndpoint?.let { endpoint ->
                if (mcpServerName == null) {
                    val plannedName = endpoint.headers["X-Agclio-Team-Session"]
                        ?.takeIf { it.isNotBlank() }
                        ?.let(::scopedTeamMcpName)
                    if (plannedName != null) {
                        mcpServerName = plannedName
                        runCatching {
                            upsertOpenCodeTeamMcp(app, backend.client, endpoint, scope)
                        }.onFailure { if (it is CancellationException) throw it }
                    }
                }
            }
            val modelId = request.profile.modelId.takeIf { it.isNotBlank() }
                ?: backend.selectedModelId.value
            val createBody = buildJsonObject {
                put("id", childId)
                if (request.title.isNotBlank()) put("title", request.title)
                if (cwd.isNotBlank()) put("location", buildJsonObject { put("directory", cwd) })
                backend.modelRefJson(modelId)?.let { put("model", it) }
                if (request.readOnly) put("agent", "plan")
                if (request.dotImMode) {
                    put("permissions", kotlinx.serialization.json.buildJsonArray {
                        add(buildJsonObject {
                            put("action", "*")
                            put("resource", "*")
                            put("effect", "deny")
                        })
                    })
                }
            }
            backend.client.post("/session", createBody, scope).getOrThrow()
            sessionCreated = true
            backend.client.rememberSessionRuntime(childId, scope.runtimeId)

            return observeTurn(waitForStart = false, update = update, onText = onText) {
                val msgId = OpenCodeSessionFacade.newId("msg", descending = false)
                val promptBody = buildOpenCodePromptBody(msgId, prompt, attachments)
                backend.client.post("/session/$childId/prompt", promptBody, scope).getOrThrow()
                update(TeamSessionStatus.RUNNING)
            }
        }

        override suspend fun message(text: String, mode: TeamDeliveryMode): Boolean =
            messageWithAttachments(text, emptyList(), mode)

        override suspend fun messageWithAttachments(
            text: String,
            attachments: List<ChatAttachment>,
            mode: TeamDeliveryMode,
        ): Boolean {
            if (!sessionCreated || canceled || !binding.isLive()) return false
            val msgId = OpenCodeSessionFacade.newId("msg", descending = false)
            val body = buildOpenCodePromptBody(msgId, text, attachments)
            val posted = backend.client.post("/session/$childId/prompt", body, scope)
            if (posted.isFailure) return false
            if (mode == TeamDeliveryMode.STEER) {
                val itemSegment = URLEncoder.encode(msgId, "UTF-8").replace("+", "%20")
                backend.client.api(
                    "PATCH",
                    "/session/$childId/inbox/$itemSegment",
                    buildJsonObject { put("delivery", "steer") },
                    scope,
                )
            }
            return true
        }

        override suspend fun awaitNextTurn(
            update: suspend (TeamSessionStatus) -> Unit,
            onText: suspend (String) -> Unit,
        ): NativeTeamOutcome? {
            if (!sessionCreated || canceled || !binding.isLive()) return null
            return try {
                observeTurn(waitForStart = true, update = update, onText = onText)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        }

        override suspend fun cancel(): Boolean {
            if (canceled) return false
            canceled = true
            if (!sessionCreated) return true
            return backend.interrupt(childId).isSuccess
        }

        override suspend fun close() {
            val serverName = mcpServerName ?: return
            mcpServerName = null
            withContext(NonCancellable) {
                removeOpenCodeTeamMcp(app, backend.client, serverName, scope)
            }
        }

        private suspend fun observeTurn(
            waitForStart: Boolean,
            update: suspend (TeamSessionStatus) -> Unit,
            onText: suspend (String) -> Unit,
            beforeCollect: (suspend () -> Unit)? = null,
        ): NativeTeamOutcome = coroutineScope {
            val events = Channel<OpenCodeTeamEvent>(Channel.UNLIMITED)
            val collector = launch(start = CoroutineStart.UNDISPATCHED) {
                backend.teamSessionEvents.collect { event ->
                    if (event.sessionId == childId) {
                        events.trySend(event)
                    }
                }
            }
            try {
                beforeCollect?.invoke()
                var sawStart = !waitForStart
                for (event in events) {
                    if (canceled) return@coroutineScope NativeTeamOutcome(TeamSessionStatus.CANCELLED)
                    when (event.type) {
                        "session.execution.started" -> {
                            sawStart = true
                            update(TeamSessionStatus.RUNNING)
                        }
                        "permission.asked" -> if (sawStart) {
                            update(TeamSessionStatus.WAITING_APPROVAL)
                        }
                        "form.created" -> if (sawStart) {
                            update(TeamSessionStatus.WAITING_INPUT)
                        }
                        "session.execution.succeeded" -> if (sawStart) {
                            val summary = fetchLastAssistantSummary()
                            if (summary.isNotBlank()) onText(summary)
                            return@coroutineScope NativeTeamOutcome(TeamSessionStatus.COMPLETED, summary)
                        }
                        "session.execution.failed" -> if (sawStart) {
                            val err = event.data.str("error").orEmpty()
                            return@coroutineScope NativeTeamOutcome(TeamSessionStatus.FAILED, err)
                        }
                        "session.execution.interrupted" -> if (sawStart) {
                            return@coroutineScope NativeTeamOutcome(TeamSessionStatus.CANCELLED)
                        }
                        "session.idle" -> if (sawStart) {
                            val status = if (canceled) TeamSessionStatus.CANCELLED else TeamSessionStatus.COMPLETED
                            val summary = if (status == TeamSessionStatus.COMPLETED) fetchLastAssistantSummary() else ""
                            if (summary.isNotBlank()) onText(summary)
                            return@coroutineScope NativeTeamOutcome(status, summary)
                        }
                    }
                }
                NativeTeamOutcome(if (canceled) TeamSessionStatus.CANCELLED else TeamSessionStatus.FAILED)
            } finally {
                collector.cancel()
                events.close()
            }
        }

        private suspend fun fetchLastAssistantSummary(): String =
            runCatching {
                backend.loadMessages(childId)
                    .lastOrNull { it.role == MessageRole.ASSISTANT }
                    ?.content
                    .orEmpty()
            }.getOrDefault("")
    }
}

private val openCodeTeamMcpMutex = Mutex()

internal suspend fun upsertOpenCodeTeamMcp(
    context: Context,
    client: OpenCodeBridgeClient,
    endpoint: RustPublicServices.TeamMcpEndpoint,
    scope: OpenCodeBridgeClient.McpLocation,
): String? = openCodeTeamMcpMutex.withLock {
    val actor = endpoint.headers["X-Agclio-Team-Session"]?.takeIf { it.isNotBlank() }
        ?: return@withLock null
    val callerToken = endpoint.headers["X-Agclio-Team-Token"]?.takeIf { it.isNotBlank() }
        ?: return@withLock null
    val serverName = scopedTeamMcpName(actor)
    val existing = client.mcpList(scope).getOrThrow()
        .firstOrNull { it.name == serverName }
    reconcileLocalTeamMcp(
        context = context,
        agent = AgentKind.OPENCODE,
        callerSessionId = actor,
        callerToken = callerToken,
        shouldAttach = true,
        existingPresent = existing != null,
        existingConfig = existing?.config,
        onRemove = {
            client.removeMcp(serverName, location = scope).getOrThrow()
        },
        onUpsert = { resolved, _ ->
            client.addRemoteMcp(
                serverName,
                resolved.url,
                resolved.headers,
                location = scope,
            ).getOrThrow()
        },
    )
    serverName
}

internal suspend fun removeOpenCodeTeamMcp(
    context: Context,
    client: OpenCodeBridgeClient,
    serverName: String,
    scope: OpenCodeBridgeClient.McpLocation,
) = openCodeTeamMcpMutex.withLock {
    if (AuthPreferences.isRemoteEndpoint() || !scope.native) return@withLock
    runCatching {
        val existing = client.mcpList(scope).getOrNull()
            ?.firstOrNull { it.name == serverName }
        reconcileLocalTeamMcp(
            context = context,
            agent = AgentKind.OPENCODE,
            callerSessionId = null,
            callerToken = null,
            shouldAttach = false,
            existingPresent = existing != null,
            existingConfig = existing?.config,
            onRemove = {
                client.removeMcp(serverName, location = scope).getOrThrow()
            },
            onUpsert = { _, _ -> },
        )
    }.onFailure {
        if (it is CancellationException) throw it
        Log.w("OpenCodeTeamProvider", "Unable to remove OpenCode local team MCP $serverName: ${it.message}")
    }
}
