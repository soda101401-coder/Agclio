package ai.antigem.data.agent.dsh

import ai.antigem.data.agent.AgentPreferences
import ai.antigem.data.agent.acp.AcpPreferences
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
import ai.antigem.data.local.DshLocalRuntime
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.agent.team.formatTeamPromptWithAttachments
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.MessageRole
import ai.antigem.protocol.dsh.DshHostEvent
import ai.antigem.protocol.dsh.DshProtocol
import ai.antigem.protocol.dsh.DshPromptImage
import android.app.Application
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** Native DeepSeek Harness (DSH) provider for spawning and driving child team sessions. */
internal class DshTeamProvider(private val app: Application) : NativeTeamProvider {
    override val kinds: Set<AgentKind> = setOf(AgentKind.DSH)
    override val capabilities = TeamProviderCapabilities(
        supportsReadOnly = true,
        supportsWorktree = true,
        supportsSteer = true,
        supportsQueue = true,
        supportsInterrupt = false,
        supportsMultiHop = true,
    )

    override fun supports(profile: TeamMemberProfile): Boolean =
        profile.agentKind == AgentKind.DSH &&
            profile.acpProviderId == null &&
            AcpPreferences.get(app).selection(AgentKind.DSH) != "acp"

    override suspend fun profiles(
        binding: TeamRuntimeBinding,
        filter: AgentKind?,
    ): List<TeamMemberProfile> {
        if (filter != null && filter != AgentKind.DSH) return emptyList()
        if (!binding.isLive() || !enabled() ||
            AuthPreferences.isRemoteEndpoint() || DshLocalRuntime.usesRemoteEndpoint(app)
        ) {
            return emptyList()
        }
        if (AcpPreferences.get(app).selection(AgentKind.DSH) == "acp") return emptyList()

        val defaultProfile = listOf(
            TeamMemberProfile(
                id = "dsh",
                displayName = "DeepSeek Harness",
                agentKind = AgentKind.DSH,
                modelId = "",
                roleDescription = "Use the DeepSeek Harness native default.",
            )
        )
        val backend = DshChatBackend.activeInstance ?: return emptyList()
        val cached = backend.availableModels.value
        if (cached.isNotEmpty()) {
            return cached.map { model ->
                TeamMemberProfile(
                    id = "dsh:${model.id}",
                    displayName = model.displayName.ifBlank { model.id },
                    agentKind = AgentKind.DSH,
                    modelId = model.id,
                )
            }
        }
        val rpc = backend.service.rpc ?: backend.service.ensureLocalRpcReady(allowOnDemandWake = true) ?: return defaultProfile
        val catalog = runCatching { rpc.listModels() }
            .onFailure { if (it is CancellationException) throw it }
            .getOrNull() ?: return defaultProfile
        val listed = catalog.providers
            .filter { it.available }
            .flatMap { provider ->
                provider.models.map { model ->
                    TeamMemberProfile(
                        id = "dsh:${model.compositeId}",
                        displayName = model.displayName.ifBlank { model.compositeId },
                        agentKind = AgentKind.DSH,
                        modelId = model.compositeId,
                    )
                }
            }
        return listed.ifEmpty { defaultProfile }
    }

    override suspend fun prepare(
        binding: TeamRuntimeBinding,
        request: TeamChildSpawnRequest,
    ): NativeTeamChild {
        check(
            binding.isLive() &&
                enabled() &&
                !AuthPreferences.isRemoteEndpoint() &&
                !DshLocalRuntime.usesRemoteEndpoint(app)
        ) {
            "DSH native provider or runtime is unavailable."
        }
        check(supports(request.profile)) { "DSH native provider does not support ${request.profile.id}." }
        val backend = DshChatBackend.activeInstance
            ?: error("DSH backend is unavailable.")
        val rpc = backend.service.rpc ?: backend.service.ensureLocalRpcReady(allowOnDemandWake = true)
            ?: error("DSH RPC is unavailable.")

        val cwd = resolveValidatedTeamCwd(binding, request.worktreePath)
        val targetModel = request.profile.modelId.ifBlank { backend.selectedModelId.value }.takeIf { it.isNotBlank() }
        val dotMinimalPreset = if (request.dotImMode && backend.service.agentPresets.value.any { it.id == "minimal" }) "minimal" else null
        val childId = rpc.createSession(cwd = cwd, agentPreset = dotMinimalPreset).sessionId
        check(childId.isNotBlank()) { "DSH did not return a child session ID." }
        if (request.isolatedDotBranch || request.dotImMode) {
            ai.antigem.data.agent.team.DotIsolatedSessionRegistry.get(app).register(childId)
        }
        val permission = if (request.readOnly || request.dotImMode) "read-only" else "workspace-write"
        try {
            confirmDshTeamSelections(targetModel, permission,
                selectModel = { provider, model -> rpc.selectConfirmedModel(childId, provider, model) },
                selectPermission = { rpc.setTypedPermissionPreset(childId, permission) },
            )
            if (request.teamMcpEndpoint != null) {
                upsertDshTeamMcp(rpc, childId, request.teamMcpEndpoint)
            }
        } catch (failure: Exception) {
            withContext(NonCancellable) {
                runCatching { rpc.archiveSession(childId) }.exceptionOrNull()?.let(failure::addSuppressed)
            }
            throw failure
        }

        return Child(
            rpc = rpc,
            childId = childId,
            cwd = cwd,
            binding = binding,
            request = request,
        )
    }

    private fun enabled(): Boolean =
        !AgentPreferences.hasChosenSync(app) || AgentKind.DSH in AgentPreferences.enabledSync(app)

    private inner class Child(
        private val rpc: DshRpcClient,
        private val childId: String,
        private val cwd: String,
        private val binding: TeamRuntimeBinding,
        private val request: TeamChildSpawnRequest,
    ) : NativeTeamChild {
        override val id: String = childId

        @Volatile
        private var canceled = false

        private val replyBuffer = StringBuilder()
        private var terminalPhase: AgentRunPhase? = null

        private fun toDshImages(attachments: List<ChatAttachment>): List<DshPromptImage> =
            attachments.mapNotNull { att ->
                val b64 = att.base64?.takeIf { att.isImage && it.isNotBlank() } ?: return@mapNotNull null
                val mime = att.mimeType?.takeIf { it.isNotBlank() } ?: "image/jpeg"
                DshPromptImage(mediaType = mime, base64Data = b64, name = att.name)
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
            if (canceled) {
                cleanupTeamMcp()
                return NativeTeamOutcome(TeamSessionStatus.CANCELLED)
            }
            return observeTurn(waitForStart = false, update = update, onText = onText) {
                rpc.prompt(sessionId = childId, text = formatTeamPromptWithAttachments(prompt, attachments), mode = "queue", images = toDshImages(attachments))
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
            if (canceled || !binding.isLive()) return false
            val dshMode = if (mode == TeamDeliveryMode.STEER) "steer" else "queue"
            return runCatching {
                rpc.prompt(sessionId = childId, text = formatTeamPromptWithAttachments(text, attachments), mode = dshMode, images = toDshImages(attachments))
                true
            }.onFailure {
                if (it is CancellationException) throw it
            }.getOrDefault(false)
        }

        override suspend fun awaitNextTurn(
            update: suspend (TeamSessionStatus) -> Unit,
            onText: suspend (String) -> Unit,
        ): NativeTeamOutcome? {
            if (canceled || !binding.isLive()) return null
            request.teamMcpEndpoint?.let { endpoint ->
                runCatching { upsertDshTeamMcp(rpc, childId, endpoint) }
                    .onFailure { if (it is CancellationException) throw it }
            }
            return try {
                observeTurn(waitForStart = true, update = update, onText = onText)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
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
            if (canceled || !binding.isLive()) return null
            return observeTurn(waitForStart = true, update = {}, onText = onText) {
                rpc.prompt(sessionId = childId, text = formatTeamPromptWithAttachments(text, attachments), mode = "queue", images = toDshImages(attachments))
            }
        }

        override suspend fun close() {
            cleanupTeamMcp()
            runCatching { rpc.archiveSession(childId) }
                .onFailure { if (it is CancellationException) throw it }
        }

        override suspend fun cancel(): Boolean {
            if (canceled) return false
            canceled = true
            val ok = runCatching {
                rpc.cancelSession(childId)
                true
            }.onFailure {
                if (it is CancellationException) throw it
            }.getOrDefault(false)
            cleanupTeamMcp()
            return ok
        }

        private suspend fun observeTurn(
            waitForStart: Boolean,
            update: suspend (TeamSessionStatus) -> Unit,
            onText: suspend (String) -> Unit,
            beforeCollect: (suspend () -> Unit)? = null,
        ): NativeTeamOutcome {
            val handle = rpc.openSessionFollow(childId, assistantStream = true, activate = false)
            try {
                return coroutineScope {
                    val outcome = CompletableDeferred<NativeTeamOutcome>()
                    var turnSeen = !waitForStart
                    var lastEmitted = ""

                    val followJob = launch(start = CoroutineStart.UNDISPATCHED) {
                        try {
                            handle.asFlow().collect { frame ->
                                val obj = frame as? JsonObject ?: return@collect
                                if (obj.str("type") != "event") return@collect
                                val event = (obj["event"] as? JsonObject) ?: obj
                                val evType = event.str("type")
                                if (turnSeen && (evType == "content/delta" || evType == "text/delta" || evType == "message/delta")) {
                                    val delta = event.str("delta") ?: event.str("text") ?: ""
                                    if (delta.isNotEmpty()) {
                                        replyBuffer.append(delta)
                                        val partial = replyBuffer.toString()
                                        if (partial.isNotBlank() && partial != lastEmitted) {
                                            lastEmitted = partial
                                            onText(partial)
                                        }
                                    }
                                }
                                when (evType) {
                                    "turn/start" -> {
                                        turnSeen = true
                                        replyBuffer.clear()
                                        terminalPhase = null
                                        update(TeamSessionStatus.RUNNING)
                                    }
                                    "turn/end" -> if (turnSeen) {
                                        val status = (event.str("status") ?: event.str("reason")).orEmpty().lowercase()
                                        terminalPhase = when {
                                            status.contains("cancel") || status.contains("interrupt") -> AgentRunPhase.CANCELED
                                            status.contains("fail") || status.contains("error") -> AgentRunPhase.FAILED
                                            else -> AgentRunPhase.IDLE
                                        }
                                        val result = when (terminalPhase) {
                                            AgentRunPhase.CANCELED, AgentRunPhase.INTERRUPTED ->
                                                NativeTeamOutcome(TeamSessionStatus.CANCELLED)
                                            AgentRunPhase.FAILED ->
                                                NativeTeamOutcome(
                                                    TeamSessionStatus.FAILED,
                                                    event.dshFailure()?.message.orEmpty(),
                                                )
                                            else -> {
                                                val summary = replyBuffer.toString().ifBlank {
                                                    event.str("text") ?: event.str("content").orEmpty()
                                                }
                                                NativeTeamOutcome(TeamSessionStatus.COMPLETED, summary)
                                            }
                                        }
                                        outcome.complete(result)
                                    }
                                    "turn/error", "session/error" -> if (turnSeen) {
                                        outcome.complete(
                                            NativeTeamOutcome(
                                                TeamSessionStatus.FAILED,
                                                event.dshFailure()?.message.orEmpty(),
                                            )
                                        )
                                    }
                                }
                            }
                            if (!outcome.isCompleted) {
                                outcome.complete(
                                    NativeTeamOutcome(
                                        if (canceled) TeamSessionStatus.CANCELLED else TeamSessionStatus.FAILED
                                    )
                                )
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            if (!outcome.isCompleted) {
                                outcome.complete(
                                    NativeTeamOutcome(
                                        if (canceled) TeamSessionStatus.CANCELLED else TeamSessionStatus.FAILED,
                                        failure.message.orEmpty(),
                                    )
                                )
                            }
                        }
                    }

                    val waterfallJob = launch(start = CoroutineStart.UNDISPATCHED) {
                        rpc.mux.pendingWaterfalls.collect { map ->
                            var waitingApproval = false
                            var waitingInput = false
                            for ((eventId, wf) in map) {
                                val payload = wf.payload as? JsonObject ?: continue
                                when (wf.name) {
                                    "approval/request" -> {
                                        val req = DshProtocol.decodeApprovalRequest(eventId, wf.agentId, payload)
                                        if (req.sessionId == childId) waitingApproval = true
                                    }
                                    "user-questions/request" -> {
                                        val req = DshProtocol.decodeUserQuestionRequest(eventId, wf.agentId, payload)
                                        if (req.sessionId == childId) waitingInput = true
                                    }
                                }
                            }
                            when {
                                waitingApproval -> update(TeamSessionStatus.WAITING_APPROVAL)
                                waitingInput -> update(TeamSessionStatus.WAITING_INPUT)
                                turnSeen && !outcome.isCompleted -> update(TeamSessionStatus.RUNNING)
                            }
                        }
                    }

                    val hostEventJob = launch(start = CoroutineStart.UNDISPATCHED) {
                        rpc.mux.hostEvents.collect { ev ->
                            if (ev is DshHostEvent.Emit && ev.name == "api-session/error") {
                                val args = ev.payload as? JsonArray
                                val errSid = (args?.getOrNull(0) as? JsonPrimitive)?.contentOrNull
                                val errMsg = (args?.getOrNull(1) as? JsonPrimitive)?.contentOrNull
                                if (errSid == childId && !errMsg.isNullOrBlank()) {
                                    outcome.complete(NativeTeamOutcome(TeamSessionStatus.FAILED, errMsg))
                                }
                            }
                        }
                    }

                    try {
                        beforeCollect?.invoke()
                        outcome.await()
                    } finally {
                        followJob.cancel()
                        waterfallJob.cancel()
                        hostEventJob.cancel()
                    }
                }
            } finally {
                handle.cancel()
                cleanupTeamMcp()
            }
        }

        private suspend fun cleanupTeamMcp() {
            val endpoint = request.teamMcpEndpoint ?: return
            withContext(NonCancellable) {
                removeDshTeamMcp(rpc, childId, endpoint)
            }
        }
    }
}
