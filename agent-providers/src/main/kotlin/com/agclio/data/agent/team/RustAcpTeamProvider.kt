package com.agclio.data.agent.team

import com.agclio.data.agent.acp.AcpPreferences
import com.agclio.data.agent.acp.prepareAcpNativeLaunch
import com.agclio.data.agent.extensions.teamMcpAcpEntry
import com.agclio.data.local.RustLocalBridge
import com.agclio.data.session.AgclioSessionClient
import com.agclio.data.session.AgclioV2ServicesClient
import com.agclio.data.session.SessionAttachment
import com.agclio.data.session.SessionKey
import com.agclio.data.session.TeamDispatchClient
import com.agclio.data.session.toSessionAttachment
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.ChatAttachment
import android.app.Application
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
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

        val lease = prepareAcpNativeLaunch(app, services(host), binding.profile, providerId, binding.cwd, binding.runtime.id,
            autonomousDotWork = request.autonomousDotWork)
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
            val scopedTeam = request.teamMcpEndpoint?.takeIf { lease.supportsHttpMcp }?.let(::teamMcpAcpEntry)
            val created = wire.create(scopedTeam)
            wire.selectModel(created, request.profile.modelId)
            if (request.autonomousDotWork) wire.selectDotWorkPermissions(created.key)
            if(scopedTeam != null)wire.attachScopedTeam(created.key,checkNotNull(request.teamMcpEndpoint))
            val owner = TeamNativeOwner(binding.profile, "acp", created.key.conversationId, lease.runtimeId, executionId = lease.executionId)
            val child = AcpTeamChild(
                app, wire, created.key, closed, live, {try{if(scopedTeam != null)wire.releaseScopedTeam(created.key)}finally{lease.release()}},
                owner, capabilities.copy(supportsSteer = lease.supportsSteering, supportsMultiHop = scopedTeam != null),
                TeamTurnObservation(client, owner, live),
            )
            keep = true
            return child
        } finally {
            if (!keep) withContext(NonCancellable) { lease.release() }
        }
    }
}

private class AcpTeamChild(
    private val app: Application,
    private val wire: AcpTeamNativeWire,
    private val key: SessionKey,
    private val closed: AtomicBoolean,
    private val live: () -> Boolean,
    private val release: suspend () -> Unit,
    override val nativeOwner:TeamNativeOwner,
    override val nativeCapabilities: TeamProviderCapabilities,
    private val observation: TeamTurnObservation,
) : NativeTeamChild, DotTurnObserver {
    override val turnFeed: TeamTurnFeed get() = observation.feed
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
    ) = runTurn(prompt, attachments.map { it.toSessionAttachment() }, update, onText,
        com.agclio.data.files.AttachedFiles.existingNativeMediaResourceKeys(app, attachments))

    private suspend fun runTurn(
        prompt: String,
        attachments: List<SessionAttachment>,
        update: suspend (TeamSessionStatus) -> Unit,
        onText: suspend (String) -> Unit,
        resourceKeys: List<String> = emptyList(),
    ) = coroutineScope {
        if (!live() || !active.compareAndSet(false, true)) {
            return@coroutineScope NativeTeamOutcome(TeamSessionStatus.UNCONFIRMED)
        }
        try {
            observation.observe(update, onText, begin = {
                val receipt = wire.send(key, prompt, attachments, steer = false, resourceKeys = resourceKeys) as? JsonObject
                    ?: error("ACP prompt write was not confirmed")
                val turn = receipt.scalar("turnId")?.takeIf(String::isNotBlank)
                    ?: error("ACP prompt returned no exact turn receipt")
                check(receipt["written"] == JsonPrimitive(true) || receipt.scalar("stopReason") != null) {
                    "ACP prompt write was not confirmed"
                }
                turn
            })
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            NativeTeamOutcome(TeamSessionStatus.UNCONFIRMED)
        } finally {
            active.set(false)
        }
    }

    override suspend fun message(text: String, mode: TeamDeliveryMode): Boolean =
        messageWithAttachments(text, emptyList(), mode)

    override suspend fun messageWithAttachments(text: String, attachments: List<ChatAttachment>, mode: TeamDeliveryMode): Boolean {
        if (mode != TeamDeliveryMode.STEER || !nativeCapabilities.supportsSteer || !live() || !active.get()) return false
        return try {
            wire.send(key, text, attachments.map { it.toSessionAttachment() }, steer = true,
                resourceKeys = com.agclio.data.files.AttachedFiles.existingNativeMediaResourceKeys(app, attachments))
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
    }

    override val supportsCooperativeUserPriority: Boolean get() = true
    override val supportsExactPeerSteering: Boolean get() = nativeCapabilities.supportsSteer
    override suspend fun steerPeerMessage(text: String, expectedTurnId: String): Boolean {
        if (!supportsExactPeerSteering || !live() || !active.get()) return false
        return try {
            wire.send(key, text, emptyList(), steer = true, expectedTurnId = expectedTurnId)
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
    }


    override suspend fun prioritizeUserMessage(text: String, attachments: List<ChatAttachment>, expectedTurnId: String?): Boolean {
        if (!live() || !active.get()) return false
        return try {
            // Rust selects the actual native steering mechanism first, or the
            // standard ACP cooperative cancel/continuation if unavailable.
            wire.send(key, text, attachments.map { it.toSessionAttachment() }, steer = true,
                resourceKeys = com.agclio.data.files.AttachedFiles.existingNativeMediaResourceKeys(app, attachments),
                userPriority = true, expectedTurnId = expectedTurnId)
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
