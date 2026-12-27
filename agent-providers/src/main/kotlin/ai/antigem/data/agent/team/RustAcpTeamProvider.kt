package ai.antigem.data.agent.team

import ai.antigem.data.agent.acp.AcpPreferences
import ai.antigem.data.agent.acp.prepareAcpNativeLaunch
import ai.antigem.data.agent.extensions.teamMcpAcpEntry
import ai.antigem.data.local.RustLocalBridge
import ai.antigem.data.session.AgclioSessionClient
import ai.antigem.data.session.AgclioV2ServicesClient
import ai.antigem.data.session.RunPhase
import ai.antigem.data.session.SessionAttachment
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
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.util.concurrent.atomic.AtomicBoolean

/** Team uses ACP through SessionRuntime, not an independent ACP connection or UI backend. */
internal class RustAcpTeamProvider(
    private val app: Application,
    private val currentHost: () -> RustLocalBridge.Session?,
) : NativeTeamProvider {
    override val kinds = AgentKind.entries.toSet()
    override val capabilities = TeamProviderCapabilities(
        supportsReadOnly = false,
        supportsWorktree = false,
        supportsSteer = false,
        supportsQueue = false,
        supportsInterrupt = false,
        supportsMultiHop = false,
    )

    override fun supports(profile: TeamMemberProfile) = !profile.acpProviderId.isNullOrBlank()

    private fun isCurrent(binding: TeamRuntimeBinding, host: RustLocalBridge.Session) =
        binding.isLive() && host.isAlive && currentHost() === host

    private fun current(binding: TeamRuntimeBinding) = currentHost()?.takeIf {
        isCurrent(binding, it) && AgclioSessionClient.CAPABILITY in it.capabilities && "team-control-v1" in it.capabilities
    }

    private fun services(host: RustLocalBridge.Session) = AgclioV2ServicesClient(
        baseUrlProvider = { host.baseUrl },
        headersProvider = { mapOf(host.authHeaderName to "1") },
    )

    override suspend fun profiles(binding: TeamRuntimeBinding, filter: AgentKind?): List<TeamMemberProfile> {
        val host = current(binding) ?: return emptyList()
        val preferences = AcpPreferences.get(app)
        val builtIns = kinds.mapNotNull { kind ->
            AcpPreferences.builtIn(kind)?.id?.let { it to kind }
        }.toMap()
        val registration = services(host)
        val saved = registration.getAcpRegistry().getOrNull()?.providers.orEmpty()
        val configuredBuiltIns = builtIns.filterValues { preferences.selection(it) == "acp" }.keys
        val discovered = registration.discoverAcpProviders(binding.runtime.id).getOrNull()?.providers.orEmpty()
        if (!isCurrent(binding, host)) return emptyList()
        return (saved + discovered).distinctBy { it.id }.mapNotNull { provider ->
            val kind = builtIns[provider.id] ?: AgentKind.AGY
            if (filter != null && kind != filter) return@mapNotNull null
            if (provider.id.isBlank() || !provider.enabled || provider.command.isEmpty() ||
                (provider.detectedRuntimeId != null && provider.detectedRuntimeId != binding.runtime.id) ||
                (provider.id in builtIns && provider.id !in configuredBuiltIns)
            ) return@mapNotNull null
            TeamMemberProfile(
                id = "acp:${provider.id}",
                displayName = provider.name,
                agentKind = kind,
                modelId = "",
                acpProviderId = provider.id,
                capabilities = capabilities,
            )
        }
    }

    override suspend fun prepare(binding: TeamRuntimeBinding, request: TeamChildSpawnRequest): NativeTeamChild {
        val providerId = checkNotNull(request.profile.acpProviderId)
        val host = current(binding) ?: throw TeamDispatchRefused("ACP team host is unavailable.")
        if (request.readOnly || request.dotImMode) {
            throw TeamDispatchRefused("This ACP provider has no verified tool-free or read-only team mode.")
        }
        if (request.worktreePath != null && request.worktreePath != binding.workspace &&
            request.worktreePath != binding.cwd
        ) throw TeamDispatchRefused("This ACP member must use the parent workspace.")

        val lease = prepareAcpNativeLaunch(app, services(host), binding.profile, providerId, binding.cwd, binding.runtime.id)
            ?: throw TeamDispatchRefused("ACP team launch is unavailable.")
        var keep = false
        try {
            val closed = AtomicBoolean()
            val live = { !closed.get() && isCurrent(binding, host) && lease.hostGeneration == host.generation }
            check(live()) { "ACP team owner has changed" }
            val client = AgclioSessionClient(
                baseUrlProvider = { host.baseUrl },
                headersProvider = { mapOf(host.authHeaderName to "1") },
            )
            val dispatch = TeamDispatchClient(
                baseUrlProvider = { host.baseUrl },
                headersProvider = { mapOf(host.authHeaderName to "1") },
                readTimeoutSeconds = 150,
            )
            val wire = AcpTeamNativeWire(
                client, dispatch, binding.profile, providerId, lease.runtimeId, lease.cwd, lease.executionId, live,
            )
            // An ACP agent may perform this assigned task without HTTP MCP. Do not inject
            // a transport it didn't negotiate and don't infer that stdio implies HTTP.
            val servers = JsonArray(listOfNotNull(
                request.teamMcpEndpoint?.takeIf { lease.supportsHttpMcp }?.let(::teamMcpAcpEntry),
            ))
            val created = wire.create(servers)
            wire.selectModel(created, request.profile.modelId)
            if(servers.isNotEmpty())wire.attachScopedTeam(created.key,checkNotNull(request.teamMcpEndpoint))
            val child = AcpTeamChild(
                wire, created.key, closed, live, {try{if(servers.isNotEmpty())wire.releaseScopedTeam(created.key)}finally{lease.release()}},
                TeamNativeOwner(binding.profile, "acp",created.key.conversationId,lease.runtimeId,executionId=lease.executionId),
                capabilities.copy(supportsSteer = lease.supportsSteering, supportsMultiHop = servers.isNotEmpty()),
            )
            keep = true
            return child
        } finally {
            if (!keep) withContext(NonCancellable) { lease.release() }
        }
    }
}

private class AcpTeamChild(
    private val wire: AcpTeamNativeWire,
    private val key: SessionKey,
    private val closed: AtomicBoolean,
    private val live: () -> Boolean,
    private val release: suspend () -> Unit,
    override val nativeOwner:TeamNativeOwner,
    override val nativeCapabilities: TeamProviderCapabilities,
) : NativeTeamChild {
    override val id: String get() = key.conversationId
    private val active = AtomicBoolean()

    override suspend fun run(
        prompt: String,
        update: suspend (TeamSessionStatus) -> Unit,
        onText: suspend (String) -> Unit,
    ) = runTurn(prompt, emptyList(), update, onText)

    override suspend fun runWithAttachments(
        prompt: String,
        attachments: List<ChatAttachment>,
        update: suspend (TeamSessionStatus) -> Unit,
        onText: suspend (String) -> Unit,
    ) = runTurn(prompt, attachments.map { it.toSessionAttachment() }, update, onText)

    private suspend fun runTurn(
        prompt: String,
        attachments: List<SessionAttachment>,
        update: suspend (TeamSessionStatus) -> Unit,
        onText: suspend (String) -> Unit,
    ) = coroutineScope {
        if (!live() || !active.compareAndSet(false, true)) {
            return@coroutineScope NativeTeamOutcome(TeamSessionStatus.UNCONFIRMED)
        }
        try {
            val initial = wire.snapshot(key)
            val alreadyShown = initial.messages.mapTo(hashSetOf()) { it.id }
            fun textOf(snapshot: SessionSnapshot) =
                snapshot.messages.filter { it.role == "assistant" && it.id !in alreadyShown }
                    .joinToString("\n") { it.text }

            wire.open(key).use { stream ->
                val observation = launch(start = CoroutineStart.UNDISPATCHED) {
                    stream.snapshot.filterNotNull().collect { observed ->
                        if (observed.bridgeEpoch != initial.bridgeEpoch || !wire.belongsTo(observed, key)) return@collect
                        when (observed.runState.phase) {
                            RunPhase.RUNNING -> update(TeamSessionStatus.RUNNING)
                            RunPhase.WAITING_APPROVAL -> update(TeamSessionStatus.WAITING_APPROVAL)
                            else -> Unit
                        }
                        textOf(observed).takeIf(String::isNotBlank)?.let { onText(it) }
                    }
                }
                try {
                    val receipt = wire.send(key, prompt, attachments, steer = false)
                    when ((receipt as? JsonObject)?.scalar("stopReason")) {
                        "end_turn" -> {
                            val final = wire.snapshot(key)
                            if (final.bridgeEpoch != initial.bridgeEpoch) {
                                NativeTeamOutcome(TeamSessionStatus.UNCONFIRMED)
                            } else {
                                NativeTeamOutcome(TeamSessionStatus.COMPLETED, textOf(final))
                            }
                        }
                        "cancelled" -> NativeTeamOutcome(TeamSessionStatus.CANCELLED)
                        "max_tokens", "max_turn_requests", "refusal" -> NativeTeamOutcome(TeamSessionStatus.FAILED)
                        else -> NativeTeamOutcome(TeamSessionStatus.UNCONFIRMED)
                    }
                } finally {
                    observation.cancelAndJoin()
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            NativeTeamOutcome(TeamSessionStatus.UNCONFIRMED)
        } finally {
            active.set(false)
        }
    }

    override suspend fun message(text: String, mode: TeamDeliveryMode): Boolean {
        if (mode != TeamDeliveryMode.STEER || !nativeCapabilities.supportsSteer || !live() || !active.get()) return false
        return try {
            wire.send(key, text, emptyList(), steer = true)
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
    }

    override suspend fun cancel() = live() && active.get() && wire.cancel(key)

    override suspend fun close() {
        if (closed.compareAndSet(false, true)) withContext(NonCancellable) { release() }
    }
}

private fun JsonObject.scalar(name: String) = (get(name) as? JsonPrimitive)?.contentOrNull
