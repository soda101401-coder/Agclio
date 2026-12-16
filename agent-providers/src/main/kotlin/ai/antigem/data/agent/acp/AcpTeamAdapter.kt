package ai.antigem.data.agent.acp

import ai.antigem.data.agent.AgentPreferences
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
    override val kinds: Set<AgentKind> = setOf(AgentKind.AGY)
    private val backend get() = AcpChatBackend.get(app)

    override suspend fun profiles(binding: TeamRuntimeBinding, filter: AgentKind?): List<TeamMemberProfile> {
        if (filter != null && filter !in kinds || !binding.isLive() || !enabled(AgentKind.AGY)) return emptyList()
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

    override suspend fun prepare(binding: TeamRuntimeBinding, request: TeamChildSpawnRequest): NativeTeamChild {
        check(binding.isLive() && enabled(request.profile.agentKind)) { "Native provider or runtime is unavailable." }
        if (request.readOnly) throw TeamDispatchRefused("This provider does not expose a verified read-only team mode.")
        if (request.worktreePath != null && request.worktreePath != binding.workspace && request.worktreePath != binding.cwd) {
            throw TeamDispatchRefused("Use the parent workspace; a separate worktree is not enabled.")
        }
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
        return Child(provider, conversation, request.profile.modelId, binding)
    }

    private fun enabled(kind: AgentKind) =
        !AgentPreferences.hasChosenSync(app) || kind in AgentPreferences.enabledSync(app)

    private inner class Child(
        private val provider: AcpProvider,
        private val conversation: Conversation,
        private val modelId: String,
        private val binding: TeamRuntimeBinding,
    ) : NativeTeamChild {
        override val id = conversation.id
        private val owner = AcpLocalTeamOwner(binding.runtime, binding.isLive)
        private var started = false
        private var canceled = false

        override suspend fun run(prompt: String, update: suspend (TeamSessionStatus) -> Unit): NativeTeamOutcome =
            withContext(Dispatchers.Main.immediate) {
                if (canceled) return@withContext NativeTeamOutcome(TeamSessionStatus.CANCELLED)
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
                    check(binding.isLive() && backend.send(id, "Task delegated by the local team:\n\n$prompt", emptyList())) {
                        "AGY ACP did not accept the team task."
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
}
private val localTeamOwners = ConcurrentHashMap<String, AcpLocalTeamOwner>()
internal fun localTeamOwner(id: String): AcpLocalTeamOwner? = localTeamOwners[id]
internal fun hasLocalTeamOwner(id: String): Boolean = localTeamOwners.containsKey(id)
