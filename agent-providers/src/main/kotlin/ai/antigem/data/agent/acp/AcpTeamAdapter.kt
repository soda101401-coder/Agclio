package ai.antigem.data.agent.acp

import ai.antigem.data.agent.AgentPreferences
import ai.antigem.data.agent.team.NativeTeamChild
import ai.antigem.data.agent.team.NativeTeamOutcome
import ai.antigem.data.agent.team.NativeTeamProvider
import ai.antigem.data.agent.team.TeamChildSpawnRequest
import ai.antigem.data.agent.team.TeamDeliveryMode
import ai.antigem.data.agent.team.TeamDispatchRefused
import ai.antigem.data.agent.team.TeamMemberProfile
import ai.antigem.data.agent.team.TeamProviderCapabilities
import ai.antigem.data.agent.team.TeamRuntimeBinding
import ai.antigem.data.agent.team.TeamSessionStatus
import ai.antigem.data.local.RuntimeEnvironment
import ai.antigem.data.local.RustPublicServices
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.MessageRole
import android.app.Application
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/** Only provider-specific launch/command/approval behavior lives in this adapter. */
internal class AcpTeamAdapter(private val app: Application) : NativeTeamProvider {
    override val kinds: Set<AgentKind> = setOf(
        AgentKind.AGY,
        AgentKind.OPENCODE,
        AgentKind.CLAUDE,
        AgentKind.CODEX,
        AgentKind.DSH,
    )
    override val capabilities = TeamProviderCapabilities(
        supportsReadOnly = false,
        supportsWorktree = false,
        supportsSteer = true,
        supportsQueue = true,
        supportsInterrupt = false,
        supportsMultiHop = true,
    )
    private val backend get() = AcpChatBackend.get(app)

    override fun supports(profile: TeamMemberProfile): Boolean {
        if (profile.acpProviderId != null) return true
        if (profile.id.endsWith("-acp") ||
            profile.id.contains("-acp:") ||
            profile.id.startsWith("acp:")
        ) return true
        return AcpPreferences.get(app).selection(profile.agentKind) == "acp"
    }

    override suspend fun profiles(binding: TeamRuntimeBinding, filter: AgentKind?): List<TeamMemberProfile> =
        buildList {
            if (!binding.isLive()) return@buildList
            val acpPrefs = AcpPreferences.get(app)

            if ((filter == null || filter == AgentKind.AGY) &&
                acpPrefs.selection(AgentKind.AGY) == "acp" &&
                enabled(AgentKind.AGY)
            ) {
                addAll(agyProfiles(binding))
            }

            if ((filter == null || filter == AgentKind.OPENCODE) &&
                acpPrefs.selection(AgentKind.OPENCODE) == "acp" &&
                enabled(AgentKind.OPENCODE)
            ) {
                addAll(openCodeProfiles(binding))
            }

            for (kind in listOf(AgentKind.CLAUDE, AgentKind.CODEX, AgentKind.DSH)) {
                if ((filter == null || filter == kind) &&
                    acpPrefs.selection(kind) == "acp" &&
                    enabled(kind)
                ) {
                    val builtIn = AcpPreferences.builtIn(kind) ?: continue
                    val models = liveModelsForProvider(binding.runtime.id, builtIn.id)
                    if (models.isEmpty()) {
                        add(
                            TeamMemberProfile(
                                id = "${builtIn.id}-acp",
                                displayName = "${builtIn.name} ACP",
                                agentKind = kind,
                                modelId = "",
                                roleDescription = "Use the ${builtIn.name} ACP native default.",
                            )
                        )
                    } else {
                        models.forEach { model ->
                            add(
                                TeamMemberProfile(
                                    id = "${builtIn.id}-acp:${model.id}",
                                    displayName = model.displayName,
                                    agentKind = kind,
                                    modelId = model.id,
                                )
                            )
                        }
                    }
                }
            }

            if (filter == null || filter == AgentKind.AGY) {
                acpPrefs.providers.value
                    .filter {
                        it.enabled && !it.usesManagedAgyAccount &&
                            (it.detectedRuntimeId == null || it.detectedRuntimeId == binding.runtime.id)
                    }
                    .forEach { provider ->
                        val models = liveModelsForProvider(binding.runtime.id, provider.id)
                        if (models.isEmpty()) {
                            add(
                                TeamMemberProfile(
                                    id = "acp:${provider.id}",
                                    displayName = provider.name,
                                    agentKind = AgentKind.AGY,
                                    modelId = "",
                                    acpProviderId = provider.id,
                                )
                            )
                        } else {
                            models.forEach { model ->
                                add(
                                    TeamMemberProfile(
                                        id = "acp:${provider.id}:${model.id}",
                                        displayName = "${provider.name} · ${model.displayName}",
                                        agentKind = AgentKind.AGY,
                                        modelId = model.id,
                                        acpProviderId = provider.id,
                                        )
                                )
                            }
                        }
                    }
            }
        }

    private fun liveModelsForProvider(runtimeId: String, providerId: String) =
        backend.sessions.value.values
            .filter {
                it.connected &&
                    it.transcript.runtimeId == runtimeId &&
                    it.transcript.provider.id == providerId
            }
            .flatMap { backend.controls(it.transcript.conversation.id)?.models.orEmpty() }
            .distinctBy { it.id }

    private suspend fun agyProfiles(binding: TeamRuntimeBinding): List<TeamMemberProfile> {
        val cached = backend.agyAcpAccount.value?.takeIf { it.runtimeId == binding.runtime.id && it.state == "authenticated" }
        val account = cached ?: withTimeoutOrNull(6_000) { backend.probeAgyAccount(binding.runtime.id) }
        if (!binding.isLive() || account?.state != "authenticated") return emptyList()
        val models = liveModelsForProvider(binding.runtime.id, "agy")
        return if (models.isEmpty()) listOf(
            TeamMemberProfile(
                id = "agy-acp",
                displayName = "AGY ACP",
                agentKind = AgentKind.AGY,
                modelId = "",
                roleDescription = "Use the AGY CLI's native default.",
                acpProviderId = null,
            )
        ) else models.map {
            TeamMemberProfile(
                id = "agy-acp:${it.id}",
                displayName = it.displayName,
                agentKind = AgentKind.AGY,
                modelId = it.id,
                acpProviderId = null,
            )
        }
    }

    private fun openCodeProfiles(binding: TeamRuntimeBinding): List<TeamMemberProfile> {
        val models = liveModelsForProvider(binding.runtime.id, "opencode")
        return if (models.isEmpty()) listOf(
            TeamMemberProfile(
                id = "opencode-acp",
                displayName = "OpenCode ACP",
                agentKind = AgentKind.OPENCODE,
                modelId = "",
                roleDescription = "Use the OpenCode ACP native default.",
            )
        ) else models.map {
            TeamMemberProfile(
                id = "opencode-acp:${it.id}",
                displayName = "OpenCode ACP · ${it.displayName}",
                agentKind = AgentKind.OPENCODE,
                modelId = it.id,
            )
        }
    }

    override suspend fun prepare(binding: TeamRuntimeBinding, request: TeamChildSpawnRequest): NativeTeamChild {
        val customProviderId = request.profile.acpProviderId?.takeIf { it.isNotBlank() }
        check(binding.isLive() && (customProviderId != null || enabled(request.profile.agentKind))) {
            "Native provider or runtime is unavailable."
        }
        if (request.readOnly) throw TeamDispatchRefused("This provider does not expose a verified read-only team mode.")
        if (request.worktreePath != null && request.worktreePath != binding.workspace && request.worktreePath != binding.cwd) {
            throw TeamDispatchRefused("Use the parent workspace; a separate worktree is not enabled.")
        }
        val acpPrefs = AcpPreferences.get(app)
        val provider = if (customProviderId != null) {
            acpPrefs.registered(customProviderId)
                ?: acpPrefs.providers.value.firstOrNull { it.id == customProviderId }
                ?: throw TeamDispatchRefused("ACP provider '$customProviderId' is unavailable.")
        } else {
            AcpPreferences.builtIn(request.profile.agentKind)
                ?: throw TeamDispatchRefused("Built-in ACP provider for ${request.profile.agentKind} is unavailable.")
        }
        val cwd = withContext(Dispatchers.IO) { backend.resolveDirectory(binding.workspace, binding.runtime) }
        check(cwd == binding.cwd && binding.isLive()) { "Child and parent workspace paths do not match." }
        val conversation = Conversation(
            agent = request.profile.agentKind,
            acpProvider = provider.id,
            acpProviderName = provider.name,
            parentConversationId = request.parentSessionId,
            workspaceUri = binding.workspace,
            sessionId = "",
            workingDirectory = binding.workspace,
            title = request.title,
        )
        return Child(provider, conversation, request.profile.modelId, binding, request.teamMcpEndpoint)
    }

    private fun enabled(kind: AgentKind) =
        !AgentPreferences.hasChosenSync(app) || kind in AgentPreferences.enabledSync(app)

    private inner class Child(
        private val provider: AcpProvider,
        private val conversation: Conversation,
        private val modelId: String,
        private val binding: TeamRuntimeBinding,
        teamMcpEndpoint: RustPublicServices.TeamMcpEndpoint?,
    ) : NativeTeamChild {
        override val id = conversation.id
        private val owner = AcpLocalTeamOwner(binding.runtime, binding.isLive, teamMcpEndpoint)
        private var started = false
        private var canceled = false

        override suspend fun run(
            prompt: String,
            update: suspend (TeamSessionStatus) -> Unit,
            onText: suspend (String) -> Unit,
        ): NativeTeamOutcome =
            withContext(Dispatchers.Main.immediate) {
                if (canceled) return@withContext NativeTeamOutcome(TeamSessionStatus.CANCELLED)
                check(binding.isLive()) { "The original runtime is unavailable." }
                started = true
                owner.permissionRejected = false
                owner.nativeStopReason = null
                localTeamOwners[id] = owner
                try {
                    backend.changeLocalTeamSessions(conversation, provider, binding.runtime.id)
                    if (modelId.isNotBlank() && !selectModel()) {
                        return@withContext if (canceled) NativeTeamOutcome(TeamSessionStatus.CANCELLED)
                        else NativeTeamOutcome(TeamSessionStatus.FAILED, "The selected native model is unavailable.")
                    }
                    if (canceled) return@withContext NativeTeamOutcome(TeamSessionStatus.CANCELLED)
                    check(binding.isLive() &&
                        backend.send(id, "Task delegated by the local team:\n\n$prompt", emptyList())) {
                        "ACP did not accept the team task in its original scope."
                    }
                    observeTurn(update, onText)
                } finally {
                    localTeamOwners.remove(id, owner)
                }
            }

        override suspend fun awaitNextTurn(
            update: suspend (TeamSessionStatus) -> Unit,
            onText: suspend (String) -> Unit,
        ): NativeTeamOutcome? =
            withContext(Dispatchers.Main.immediate) {
                if (!started || canceled || !binding.isLive()) return@withContext null
                owner.permissionRejected = false
                owner.nativeStopReason = null
                localTeamOwners[id] = owner
                try {
                    val becameActive = backend.sessions.map { it[id] }.map { state ->
                        when {
                            canceled || !binding.isLive() || state == null -> false
                            state.busy || state.runSnapshot().phase.isActive -> true
                            else -> null
                        }
                    }.first { it != null } ?: false
                    if (!becameActive || canceled || !binding.isLive()) return@withContext null
                    observeTurn(update, onText)
                } finally {
                    localTeamOwners.remove(id, owner)
                }
            }

        private suspend fun observeTurn(
            update: suspend (TeamSessionStatus) -> Unit,
            onText: suspend (String) -> Unit,
        ): NativeTeamOutcome {
            var lastEmitted = ""
            return backend.sessions.map { it[id] }.map { state ->
                if (state == null) return@map NativeTeamOutcome(TeamSessionStatus.FAILED)
                val phase = state.runSnapshot().phase
                when (phase) {
                    AgentRunPhase.WAITING_APPROVAL -> update(TeamSessionStatus.WAITING_APPROVAL)
                    AgentRunPhase.WAITING_INPUT -> update(TeamSessionStatus.WAITING_INPUT)
                    else -> if (state.busy || phase.isActive) update(TeamSessionStatus.RUNNING)
                }
                val msgs = state.transcript.messages
                val lastUserIdx = msgs.indexOfLast { it.role == MessageRole.USER }
                val lastAssistantIdx = msgs.indexOfLast { it.role == MessageRole.ASSISTANT }
                if (lastAssistantIdx > lastUserIdx) {
                    val partial = msgs[lastAssistantIdx].content
                    if (partial.isNotBlank() && partial != lastEmitted) {
                        lastEmitted = partial
                        onText(partial)
                    }
                }
                if (state.busy || phase.isActive) return@map null
                val status = when {
                    phase == AgentRunPhase.CANCELED -> TeamSessionStatus.CANCELLED
                    owner.permissionRejected -> TeamSessionStatus.REJECTED
                    phase == AgentRunPhase.COMPLETED -> TeamSessionStatus.COMPLETED
                    else -> TeamSessionStatus.FAILED
                }
                val summary = if (status == TeamSessionStatus.COMPLETED)
                    state.transcript.messages.lastOrNull { it.role == MessageRole.ASSISTANT && !it.isStreaming }?.content.orEmpty()
                else ""
                NativeTeamOutcome(status, summary)
            }.first { it != null }!!
        }

        private suspend fun selectModel(): Boolean {
            backend.connect(id)
            val state = withTimeoutOrNull(25_000) {
                backend.sessions.map { it[id] }.first { it != null && (it.connected && !it.busy || it.error != null) }
            } ?: return false
            val client = backend.executors[id]?.client?.takeIf { it.isOpen } ?: return false
            if (!binding.isLive() || canceled) return false
            val mapping = state.mapControls(state.connected)
            if (mapping.controls.models.none { it.id == modelId }) return false
            if (mapping.controls.modelId == modelId) return true
            val nativeId = state.transcript.conversation.sessionId.takeIf { it.isNotBlank() } ?: return false
            val option = mapping.modelOption
            if (option != null) {
                val chosen = mapping.values[option]?.get(modelId) ?: return false
                client.setConfigOption(nativeId, option, chosen)
            } else client.setModel(nativeId, modelId)
            return true
        }

        override suspend fun message(text: String, mode: TeamDeliveryMode): Boolean = withContext(Dispatchers.Main.immediate) {
            if (!started || canceled || !binding.isLive()) return@withContext false
            val state = backend.sessions.value[id] ?: return@withContext false
            when (mode) {
                TeamDeliveryMode.STEER -> backend.steer(id, text)
                TeamDeliveryMode.QUEUE -> {
                    if (!state.busy && !state.runSnapshot().phase.isActive) {
                        backend.send(id, text, emptyList())
                    } else if (state.canSteer && backend.steer(id, text)) {
                        true
                    } else {
                        backend.enqueueTeamDelivery(id, text)
                    }
                }
                TeamDeliveryMode.INTERRUPT -> false
            }
        }

        override suspend fun cancel(): Boolean = withContext(Dispatchers.Main.immediate) {
            if (canceled) return@withContext false
            if (!started) {
                canceled = true
                return@withContext true
            }
            val state = backend.sessions.value[id] ?: return@withContext false
            if (!state.busy && !state.runSnapshot().phase.isActive) return@withContext false
            canceled = true
            backend.cancel(id)
            true // Request accepted. The real ACP terminal event decides the final state.
        }
    }
}

internal class AcpLocalTeamOwner(
    val runtime: RuntimeEnvironment,
    val active: () -> Boolean,
    val teamMcpEndpoint: RustPublicServices.TeamMcpEndpoint? = null,
) {
    var permissionRejected = false
    var nativeStopReason: String? = null
}
private val localTeamOwners = ConcurrentHashMap<String, AcpLocalTeamOwner>()
internal fun localTeamOwner(id: String): AcpLocalTeamOwner? = localTeamOwners[id]
internal fun hasLocalTeamOwner(id: String): Boolean = localTeamOwners.containsKey(id)
