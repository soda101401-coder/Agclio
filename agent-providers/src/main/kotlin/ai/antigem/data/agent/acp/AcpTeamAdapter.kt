package ai.antigem.data.agent.acp

import ai.antigem.data.agent.AgentPreferences
import ai.antigem.data.agent.opencode.OpenCodePreferences
import ai.antigem.data.agent.team.NativeTeamChild
import ai.antigem.data.agent.team.NativeTeamOutcome
import ai.antigem.data.agent.team.NativeTeamProvider
import ai.antigem.data.agent.team.TeamChildSpawnRequest
import ai.antigem.data.agent.team.TeamDeliveryMode
import ai.antigem.data.agent.team.TeamMemberProfile
import ai.antigem.data.agent.team.TeamRuntimeBinding
import ai.antigem.data.agent.team.TeamDispatchRefused
import ai.antigem.data.agent.team.TeamSessionStatus
import ai.antigem.data.local.RuntimeEnvironment
import ai.antigem.data.local.RuntimeEnvironments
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
    override val kinds: Set<AgentKind> = setOf(AgentKind.AGY, AgentKind.OPENCODE)
    private val backend get() = AcpChatBackend.get(app)

    override suspend fun profiles(binding: TeamRuntimeBinding, filter: AgentKind?): List<TeamMemberProfile> =
        buildList {
            if (!binding.isLive()) return@buildList
            if ((filter == null || filter == AgentKind.OPENCODE) && enabled(AgentKind.OPENCODE)) {
                openCodeEvidence(binding).distinctBy { it.modelId }.forEach { evidence ->
                    add(TeamMemberProfile("opencode-acp:${evidence.modelId}", "OpenCode ACP · ${evidence.modelId}",
                        AgentKind.OPENCODE, evidence.modelId,
                        roleDescription = "Verified native model in the same workspace."))
                }
            }
            if ((filter == null || filter == AgentKind.AGY) && enabled(AgentKind.AGY)) {
                addAll(agyProfiles(binding))
            }
        }

    private suspend fun agyProfiles(binding: TeamRuntimeBinding): List<TeamMemberProfile> {
        val cached = backend.agyAcpAccount.value?.takeIf { it.runtimeId == binding.runtime.id && it.state == "authenticated" }
        val account = cached ?: withTimeoutOrNull(6_000) { backend.probeAgyAccount(binding.runtime.id) }
        if (!binding.isLive() || account?.state != "authenticated") return emptyList()
        val scoped = backend.sessions.value.values.filter { it.connected &&
            it.transcript.runtimeId == binding.runtime.id && it.transcript.provider.id == "agy" }
        val models = scoped.flatMap { backend.controls(it.transcript.conversation.id)?.models.orEmpty() }.distinctBy { it.id }
        return if (models.isEmpty()) listOf(TeamMemberProfile("agy-acp", "AGY ACP", AgentKind.AGY, "",
            roleDescription = "Use the AGY CLI's native default."))
        else models.map { TeamMemberProfile("agy-acp:${it.id}", it.displayName, AgentKind.AGY, it.id) }
    }

    private fun openCodeOptedIn(): Boolean =
        AcpPreferences.get(app).selection(AgentKind.OPENCODE) == "acp" &&
            OpenCodePreferences(app).permissionMode.value == OpenCodePreferences.MODE_ASK &&
            enabled(AgentKind.OPENCODE)

    private suspend fun openCodeEvidence(binding: TeamRuntimeBinding): List<OpenCodeTeamEvidence> =
        withContext(Dispatchers.Main.immediate) {
            if (!openCodeOptedIn() || !binding.isLive()) return@withContext emptyList()
            val builtin = AcpPreferences.builtIn(AgentKind.OPENCODE)
            val workspace = RuntimeEnvironments.appWorkspacePath(app, binding.workspace)
            backend.sessions.value.values.mapNotNull { state ->
                val record = state.transcript
                val chat = record.conversation
                val executor = backend.executors[chat.id] ?: return@mapNotNull null
                if (record.provider != builtin || chat.agent != AgentKind.OPENCODE || chat.isCloud ||
                    chat.readOnly || chat.paseo || chat.parentConversationId != null ||
                    executor.runtime?.id != binding.runtime.id || executor.client?.isOpen != true ||
                    state.error != null || backend.executionUnavailable(chat.id) != null) return@mapNotNull null
                val selected = RuntimeEnvironments.appWorkspacePath(app, backend.selectedDirectory(chat))
                val model = state.mapControls(state.connected).controls.modelId.orEmpty()
                OpenCodeTeamEvidence(record.runtimeId, selected, chat.sessionId, model,
                    state.connected, state.turnPhase == AgentRunPhase.COMPLETED
                ).takeIf { it.matches(binding.runtime.id, workspace) }
            }
        }

    override suspend fun prepare(binding: TeamRuntimeBinding, request: TeamChildSpawnRequest): NativeTeamChild {
        check(binding.isLive() && enabled(request.profile.agentKind)) { "Native provider or runtime is unavailable." }
        if (request.readOnly) throw TeamDispatchRefused("This provider does not expose a verified read-only team mode.")
        if (request.worktreePath != null && request.worktreePath != binding.workspace && request.worktreePath != binding.cwd) {
            throw TeamDispatchRefused("Use the parent workspace; a separate worktree is not enabled.")
        }
        val openCode = if (request.profile.agentKind == AgentKind.OPENCODE) {
            openCodeEvidence(binding).firstOrNull { it.modelId == request.profile.modelId }
                ?: throw TeamDispatchRefused("OpenCode requires built-in ACP, Ask mode, and a successful local turn in this workspace.")
        } else null
        val provider = checkNotNull(AcpPreferences.builtIn(request.profile.agentKind))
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
        return Child(provider, conversation, request.profile.modelId, binding, openCode?.nativeSessionId)
    }

    private fun enabled(kind: AgentKind) =
        !AgentPreferences.hasChosenSync(app) || kind in AgentPreferences.enabledSync(app)

    private inner class Child(
        private val provider: AcpProvider,
        private val conversation: Conversation,
        private val modelId: String,
        private val binding: TeamRuntimeBinding,
        private val openCodeSourceId: String?,
    ) : NativeTeamChild {
        override val id = conversation.id
        private val owner = AcpLocalTeamOwner(binding.runtime, binding.isLive)
        private var started = false
        private var canceled = false

        override suspend fun run(prompt: String, update: suspend (TeamSessionStatus) -> Unit): NativeTeamOutcome =
            withContext(Dispatchers.Main.immediate) {
                if (canceled) return@withContext NativeTeamOutcome(TeamSessionStatus.CANCELLED)
                if (openCodeSourceId != null && !openCodeOptedIn()) {
                    return@withContext NativeTeamOutcome(TeamSessionStatus.REJECTED, "OpenCode ACP team eligibility changed before start.")
                }
                check(binding.isLive()) { "The original runtime is unavailable." }
                started = true
                localTeamOwners[id] = owner
                try {
                    backend.changeLocalTeamSessions(conversation, provider, binding.runtime.id)
                    if (modelId.isNotBlank() && !selectModel()) {
                        return@withContext if (canceled) NativeTeamOutcome(TeamSessionStatus.CANCELLED)
                        else NativeTeamOutcome(TeamSessionStatus.FAILED, "The selected native model is unavailable.")
                    }
                    if (canceled) return@withContext NativeTeamOutcome(TeamSessionStatus.CANCELLED)
                    check(binding.isLive() && (openCodeSourceId == null || openCodeOptedIn()) &&
                        backend.send(id, "Task delegated by the local team:\n\n$prompt", emptyList())) {
                        "ACP did not accept the team task in its original scope."
                    }
                    backend.sessions.map { it[id] }.map { state ->
                        if (state == null) return@map NativeTeamOutcome(TeamSessionStatus.FAILED)
                        val phase = state.runSnapshot().phase
                        when (phase) {
                            AgentRunPhase.WAITING_APPROVAL -> update(TeamSessionStatus.WAITING_APPROVAL)
                            AgentRunPhase.WAITING_INPUT -> update(TeamSessionStatus.WAITING_INPUT)
                            else -> if (state.busy || phase.isActive) update(TeamSessionStatus.RUNNING)
                        }
                        if (state.busy || phase.isActive) return@map null
                        val status = when {
                            phase == AgentRunPhase.CANCELED -> if (openCodeSourceId == null || owner.nativeStopReason == "cancelled")
                                TeamSessionStatus.CANCELLED else TeamSessionStatus.UNCONFIRMED
                            owner.permissionRejected -> TeamSessionStatus.REJECTED
                            phase == AgentRunPhase.COMPLETED -> TeamSessionStatus.COMPLETED
                            else -> TeamSessionStatus.FAILED
                        }
                        val summary = if (status == TeamSessionStatus.COMPLETED)
                            state.transcript.messages.lastOrNull { it.role == MessageRole.ASSISTANT && !it.isStreaming }?.content.orEmpty()
                        else ""
                        NativeTeamOutcome(status, summary)
                    }.first { it != null }!!
                } finally {
                    localTeamOwners.remove(id, owner)
                }
            }

        private suspend fun selectModel(): Boolean {
            backend.connect(id)
            val state = withTimeoutOrNull(25_000) {
                backend.sessions.map { it[id] }.first { it != null && (it.connected && !it.busy || it.error != null) }
            } ?: return false
            val client = backend.executors[id]?.client?.takeIf { it.isOpen } ?: return false
            if (!binding.isLive() || canceled) return false
            val mapping = state.mapControls(state.connected)
            if (openCodeSourceId != null) {
                val actual = state.transcript.conversation.sessionId
                return actual.isNotBlank() && actual != openCodeSourceId && mapping.controls.modelId == modelId &&
                    state.transcript.runtimeId == binding.runtime.id &&
                    backend.executors[id]?.runtime === binding.runtime && openCodeOptedIn()
            }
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
            if (!started || canceled || !binding.isLive() || openCodeSourceId != null && !openCodeOptedIn()) return@withContext false
            // Only offer a real native steer. Queue/interrupt on a busy ACP child is not simulated.
            mode == TeamDeliveryMode.STEER && backend.steer(id, text)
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

internal class AcpLocalTeamOwner(val runtime: RuntimeEnvironment, val active: () -> Boolean) {
    var permissionRejected = false
    var nativeStopReason: String? = null
}
private val localTeamOwners = ConcurrentHashMap<String, AcpLocalTeamOwner>()
internal fun localTeamOwner(id: String): AcpLocalTeamOwner? = localTeamOwners[id]
internal fun hasLocalTeamOwner(id: String): Boolean = localTeamOwners.containsKey(id)
