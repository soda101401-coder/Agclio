package com.agclio.data.agent.agy

import com.agclio.data.agent.AgentPreferences
import com.agclio.data.agent.acp.AcpPreferences
import com.agclio.data.agent.extensions.scopedTeamMcpName
import com.agclio.data.agent.team.NativeTeamChild
import com.agclio.data.agent.team.retainTeamMediaResources
import com.agclio.data.agent.team.TeamNativeOwner
import com.agclio.data.agent.team.NativeTeamOutcome
import com.agclio.data.agent.team.NativeTeamProvider
import com.agclio.data.agent.team.TeamChildSpawnRequest
import com.agclio.data.agent.team.TeamDeliveryMode
import com.agclio.data.agent.team.TeamDispatchRefused
import com.agclio.data.agent.team.TeamMemberProfile
import com.agclio.data.agent.team.TeamProviderCapabilities
import com.agclio.data.agent.team.TeamRuntimeBinding
import com.agclio.data.agent.team.TeamSessionStatus
import com.agclio.data.agent.team.TeamTurnObservation
import com.agclio.data.agent.team.DotTurnObserver
import com.agclio.data.local.LocalServerManager
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.local.RustPublicServices
import com.agclio.data.local.currentAgyMcpProfile
import com.agclio.data.session.AgclioV2ServicesClient
import com.agclio.data.session.AgclioSessionClient
import com.agclio.data.session.TeamDispatchClient
import com.agclio.data.session.ProviderId
import com.agclio.data.session.RustBridgeControlStore
import com.agclio.data.session.SessionKey
import com.agclio.data.session.toSessionAttachment
import com.agclio.data.local.RustLocalBridge
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.remote.AgyBridgeService
import com.agclio.data.remote.AgyHubClient
import com.agclio.data.remote.services.AgyHubPinnedOperation
import com.agclio.data.agent.team.formatTeamPromptWithAttachments
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.AiModel
import com.agclio.domain.model.nativeCatalogDisplayName
import com.agclio.core.resources.R
import com.agclio.domain.model.ChatAttachment
import android.app.Application
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/** Native AGY Hub team child uses the same Rust v2 session stream as ordinary chat. */
internal class AgyHubTeamProvider(private val app: Application,private val currentHost: () -> RustLocalBridge.Session?) : NativeTeamProvider {
    private val catalog = AgclioV2ServicesClient.forSharedBridge()
    override val kinds: Set<AgentKind> = setOf(AgentKind.AGY)
    override val capabilities = TeamProviderCapabilities(
        supportsReadOnly = false,
        supportsWorktree = false,
        supportsSteer = true,
        supportsQueue = true,
        supportsInterrupt = false,
        supportsMultiHop = true,
    )

    private suspend fun prepareLocalAgyHub(binding: TeamRuntimeBinding) {
        // Same host/transport preparation as an ordinary chat; auth is decided
        // by native requests, not by the background account observation.
        LocalServerManager.prepareLocalChatHost(app)
        LocalServerManager.prepareAgyChat(app, binding.runtime.id)
        check(binding.isLive()) { "The original runtime is unavailable." }
    }

    override fun supports(profile: TeamMemberProfile): Boolean =
        profile.agentKind == AgentKind.AGY &&
            profile.acpProviderId == null &&
            !profile.id.startsWith("agy-acp") &&
            AcpPreferences.get(app).selection(AgentKind.AGY) != "acp"

    override suspend fun profiles(binding: TeamRuntimeBinding, filter: AgentKind?): List<TeamMemberProfile> =
        readProfiles(binding, filter, requiredModelId = null)

    internal suspend fun profilesForDot(binding: TeamRuntimeBinding, modelId: String): List<TeamMemberProfile> =
        readProfiles(binding, AgentKind.AGY, modelId.trim().takeIf(String::isNotEmpty))

    private suspend fun readProfiles(binding: TeamRuntimeBinding, filter: AgentKind?, requiredModelId: String?): List<TeamMemberProfile> {
        fun unavailable(): List<TeamMemberProfile> {
            if (requiredModelId != null) throw TeamDispatchRefused("AGY native model catalog is unavailable for the current account/runtime")
            return emptyList()
        }
        if (filter != null && filter != AgentKind.AGY) return emptyList()
        if (!binding.isLive()) return unavailable()
        if (AcpPreferences.get(app).selection(AgentKind.AGY) == "acp" || !enabled(AgentKind.AGY)) {
            return unavailable()
        }
        val ownsLocal = LocalServerManager.ownsAgyHub()
        if (!ownsLocal && !AgyBridgeService.instance.systemConnectionState.value.canSend) {
            return unavailable()
        }

        val models = try {
            if (ownsLocal) prepareLocalAgyHub(binding)
            run {
                val runtimeId = binding.runtime.id.takeIf { ownsLocal }
                val pinned = AgyHubPinnedOperation.capture(runtimeId)
                withContext(Dispatchers.IO + pinned) {
                    if (ownsLocal) {
                        val owner = LocalServerManager.currentAgyHubRpcBinding(binding.runtime.id)
                            ?: return@withContext null
                        val host = currentHost()?.takeIf { it.isAlive && it.generation == owner.hostGeneration }
                            ?: return@withContext null
                        val client = AgclioSessionClient({host.baseUrl},{mapOf(host.authHeaderName to "1")})
                        val account = RustBridgeControlStore.controlAccountBinding(binding.profile, ProviderId.AGY, owner.runtimeId)
                        readScopedAgyTeamModels(binding.profile, current = {
                            pinned.verify()
                            binding.isLive() && currentHost() === host && host.isAlive &&
                                LocalServerManager.isCurrentAgyHubRpcBinding(owner) &&
                                account == RustBridgeControlStore.controlAccountBinding(binding.profile, ProviderId.AGY, owner.runtimeId)
                        }, requiredModelId = requiredModelId) { cacheOnly ->
                            client.providerControls(binding.profile, ProviderId.AGY, runtimeId = owner.runtimeId,
                                allowWake = !cacheOnly, cacheOnly = cacheOnly).getOrThrow()
                        }
                    } else {
                        // Unmanaged remote Hubs retain their native catalog protocol.
                        withTimeoutOrNull(4_000) {
                            AgyHubClient().getAvailableModels(forceRefresh = false, hubUrl = AuthPreferences.currentHubUrl)
                                .getOrThrow().also { pinned.verify() }
                        }
                    }
                }
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { null } ?: return unavailable()
        if (!binding.isLive()) return unavailable()
        if (models.isNotEmpty()) {
            AgyHubClient.updateModelRegistry(models)
        }
        return if (models.isEmpty()) {
            listOf(
                TeamMemberProfile(
                    id = "agy-hub",
                    displayName = "AGY Hub",
                    agentKind = AgentKind.AGY,
                    modelId = "",
                    roleDescription = "Use the AGY Hub default model.",
                )
            )
        } else {
            models.distinctBy { it.id }.map { model ->
                TeamMemberProfile(
                    id = "agy-hub:${model.id}",
                    displayName = model.nativeCatalogDisplayName(AgentKind.AGY)
                        ?: app.getString(R.string.chat_local_team_mention_model_unsynced),
                    agentKind = AgentKind.AGY,
                    modelId = model.id,
                )
            }
        }
    }

    override suspend fun prepare(binding: TeamRuntimeBinding, request: TeamChildSpawnRequest): NativeTeamChild {
        check(
            binding.isLive() &&
                enabled(AgentKind.AGY) &&
                AcpPreferences.get(app).selection(AgentKind.AGY) != "acp"
        ) { "AGY Hub provider or runtime is unavailable." }
        if (request.readOnly) {
            throw TeamDispatchRefused("AGY Hub does not expose a verified read-only team mode.")
        }
        if (request.worktreePath != null &&
            request.worktreePath != binding.workspace &&
            request.worktreePath != binding.cwd
        ) {
            throw TeamDispatchRefused("Use the parent workspace; a separate worktree is not enabled.")
        }
        val ownsLocal = LocalServerManager.ownsAgyHub()
        val pinned = try {
            val runtimeId = binding.runtime.id.takeIf { ownsLocal }
            if (runtimeId != null) prepareLocalAgyHub(binding)
            AgyHubPinnedOperation.capture(runtimeId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (refused: TeamDispatchRefused) {
            throw refused
        } catch (failure: Exception) {
            throw TeamDispatchRefused(failure.message ?: "AGY Hub is unavailable.")
        }

        val host=checkNotNull(currentHost()) { "AGY Team host unavailable" }
        val owner=checkNotNull(LocalServerManager.currentAgyHubRpcBinding(binding.runtime.id)) { "AGY Team runtime unavailable" }
        check(host.isAlive && owner.hostGeneration==host.generation) { "AGY Team host changed" }
        val rawPath = binding.workspace.removePrefix("file://").ifBlank { binding.cwd }
        val mappedPath = RuntimeEnvironments.projectPathForRuntime(app, binding.runtime, rawPath)
        val workspaceUri = if (mappedPath.isNotBlank()) "file://$mappedPath" else ""
        val cascadeId = UUID.randomUUID().toString()
        if (request.isolatedDotBranch || request.dotImMode) {
            com.agclio.data.agent.team.DotIsolatedSessionRegistry.get(app).register(cascadeId)
        }
        val child=Child(
            cascadeId = cascadeId,
            modelId = request.profile.modelId,
            workspaceUri = workspaceUri,
            binding = binding,
            pinned = pinned,
            teamMcpEndpoint = request.teamMcpEndpoint,
            host=host, hubOwner=owner, autonomousDotWork=request.autonomousDotWork,
        )
        try{child.prepareNative();return child}catch(failure:Throwable){withContext(NonCancellable){runCatching{child.close()}};throw failure}
    }

    private fun enabled(kind: AgentKind): Boolean =
        !AgentPreferences.hasChosenSync(app) || kind in AgentPreferences.enabledSync(app)

    private inner class Child(
        cascadeId: String,
        modelId: String,
        private val workspaceUri: String,
        private val binding: TeamRuntimeBinding,
        private val pinned: AgyHubPinnedOperation,
        private val teamMcpEndpoint: RustPublicServices.TeamMcpEndpoint?,
        private val host: RustLocalBridge.Session,
        private val hubOwner:LocalServerManager.AgyHubRpcBinding,
        private val autonomousDotWork: Boolean,
    ) : NativeTeamChild, DotTurnObserver {
        override val id: String = cascadeId
        private val hubClient = AgyHubClient()
        private val key=SessionKey(binding.profile,ProviderId.AGY,id)
        override val nativeOwner:TeamNativeOwner? get()=if(started && !canceled && binding.isLive() && host.isAlive && LocalServerManager.isCurrentAgyHubRpcBinding(hubOwner)) TeamNativeOwner(key.profile,key.provider.wire,key.conversationId,binding.runtime.id,hubOwner.generation.toString()) else null
        private val session=AgclioSessionClient({host.baseUrl},{mapOf(host.authHeaderName to "1")})
        private val dispatch=TeamDispatchClient({host.baseUrl},{mapOf(host.authHeaderName to "1")},readTimeoutSeconds=150)
        private val route=mapOf("x-agclio-team-generation" to hubOwner.generation.toString())
        private suspend fun sendNative(text:String,attachments:List<ChatAttachment>,strategy:String,supplement:Boolean=false):Result<kotlinx.serialization.json.JsonElement>{
            pinned.verify()
            check(host.isAlive && currentHost()===host)
            val mediaItems=attachments.map { it.toSessionAttachment() }
            return dispatch.dispatchSend(key,binding.runtime.id,JsonPrimitive(text),mediaItems,params=buildJsonObject {
                retainTeamMediaResources(app,attachments)
                put("modelEnum",modelEnum);put("autoExecutionPolicy",autoExecutionPolicy);put("deliveryStrategy",strategy);put("clientMessageId",UUID.randomUUID().toString());put("generation",hubOwner.generation);put("isSupplement",supplement)
                if (autonomousDotWork) put("planningMode", false)
            },extraHeaders=route)
        }
        private val turnObservation by lazy {
            TeamTurnObservation(session,
                TeamNativeOwner(key.profile, key.provider.wire, id, binding.runtime.id, hubOwner.generation.toString()),
                live = { binding.isLive() && host.isAlive && currentHost() === host && LocalServerManager.isCurrentAgyHubRpcBinding(hubOwner) })
        }
        override val turnFeed get() = turnObservation.feed
        private val hubUrl = AuthPreferences.currentHubUrl
        private val modelEnum = AgyHubClient.resolveModelEnum(modelId)

        @Volatile private var started = false
        @Volatile private var canceled = false
        @Volatile private var autoExecutionPolicy = DEFAULT_POLICY
        @Volatile private var mcpServerName: String? = null

        private fun teamMcpOwnerCurrent(): Boolean = runCatching {
            pinned.verifyWorkspaceScope()
            currentHost() === host && host.isAlive &&
                RustPublicServices.currentAgyMcpProfile(binding.runtime.id) == binding.profile
        }.getOrDefault(false)

        suspend fun prepareNative()=withContext(Dispatchers.IO+pinned){
                check(binding.isLive() && host.isAlive && currentHost()===host);pinned.verify()
                if (teamMcpEndpoint != null && mcpServerName == null) {
                    val plannedName = teamMcpEndpoint.headers["X-Agclio-Team-Session"]
                        ?.takeIf { it.isNotBlank() }
                        ?.let(::scopedTeamMcpName)
                    if (plannedName != null) {
                        mcpServerName = plannedName
                        check(upsertAgyTeamMcp(teamMcpEndpoint,hubUrl,::teamMcpOwnerCurrent)==plannedName){"AGY Team MCP config was not confirmed"}
                        val ready=withTimeoutOrNull(15_000){while(binding.isLive()){pinned.verify();val state=hubClient.getMcpServerStates(hubUrl).getOrNull()?.firstOrNull{it.name==plannedName && it.isEnabled && it.status=="MCP_SERVER_STATUS_READY" && it.tools.isNotEmpty()};if(state!=null)return@withTimeoutOrNull true;delay(250)};false}==true
                        check(ready){"AGY native Team MCP is not connected"}
                    }
                }
                val policy = if (autonomousDotWork) "CASCADE_COMMANDS_AUTO_EXECUTION_EAGER" else catalog.agyConfig(
                    runtimeId = binding.runtime.id,
                    generation = hubOwner.generation,
                ).getOrNull()
                    ?.config
                    ?.autoExecutionPolicy
                    ?.takeIf { it.isNotBlank() }
                    ?: DEFAULT_POLICY
                autoExecutionPolicy = policy

                val startRes=session.createSession(binding.profile,ProviderId.AGY,buildJsonObject {
                    put("cascadeId",id);put("modelEnum",modelEnum);put("workspaceUri",workspaceUri);put("runtimeId",binding.runtime.id);put("generation",hubOwner.generation);put("autoExecutionPolicy",autoExecutionPolicy)
                    if (autonomousDotWork) put("planningMode", false)
                },extraHeaders=mapOf(AgclioSessionClient.INSTANCE_ID_HEADER to binding.runtime.id))
                startRes.exceptionOrNull()?.let { if(it is CancellationException) throw it }
                val created=startRes.getOrNull()
                if(created==null || created.key!=key || created.canonicalMeta.runtimeId!=binding.runtime.id || !LocalServerManager.observeAgyHubCascade(hubOwner,id,false)) {
                    throw TeamDispatchRefused(startRes.exceptionOrNull()?.message ?: "AGY native owner was not confirmed")
                }
                started=true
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
        ): NativeTeamOutcome =
            withContext(Dispatchers.IO + pinned) {
                if (canceled) return@withContext NativeTeamOutcome(TeamSessionStatus.CANCELLED)
                check(binding.isLive()) { "The original runtime is unavailable." }
                pinned.verify()
                if(!started || nativeOwner==null) return@withContext NativeTeamOutcome(TeamSessionStatus.FAILED,"AGY native owner changed")
                turnObservation.observe(update, onText, begin = {
                    val formattedPrompt = formatTeamPromptWithAttachments(prompt, attachments)
                    sendNative("Task delegated by the local team:\n\n$formattedPrompt", attachments, DELIVERY_NEXT_INVOCATION).getOrThrow()
                    // AGY may coalesce steering into the same native turn; the first new
                    // echoed, fully-idle Rust receipt on this exact owner settles it.
                    null
                })
            }

        override suspend fun message(text: String, mode: TeamDeliveryMode): Boolean =
            messageWithAttachments(text, emptyList(), mode)

        override suspend fun messageWithAttachments(
            text: String,
            attachments: List<ChatAttachment>,
            mode: TeamDeliveryMode,
        ): Boolean =
            withContext(Dispatchers.IO + pinned) {
                if (!started || canceled || !binding.isLive()) return@withContext false
                val strategy = when (mode) {
                    TeamDeliveryMode.STEER -> DELIVERY_NEXT_INVOCATION
                    TeamDeliveryMode.QUEUE -> DELIVERY_WHEN_IDLE
                    TeamDeliveryMode.INTERRUPT -> return@withContext false
                }
                runCatching {
                    pinned.verify()
                    sendNative(formatTeamPromptWithAttachments(text,attachments),attachments,strategy,mode==TeamDeliveryMode.STEER).isSuccess
                }.getOrDefault(false)
            }

        override suspend fun queueAndObserveTurn(
            text: String,
            onText: suspend (String) -> Unit,
        ): NativeTeamOutcome? = queueAndObserveTurnWithAttachments(text, emptyList(), onText)

        override suspend fun queueAndObserveTurnWithAttachments(
            text: String,
            attachments: List<ChatAttachment>,
            onText: suspend (String) -> Unit,
        ): NativeTeamOutcome? = withContext(Dispatchers.IO + pinned) {
            if (canceled) return@withContext NativeTeamOutcome(TeamSessionStatus.CANCELLED)
            check(binding.isLive()) { "The original runtime is unavailable." }
            pinned.verify()
            if (!started || nativeOwner == null) return@withContext NativeTeamOutcome(TeamSessionStatus.FAILED, "AGY native owner changed")
            turnObservation.observe(update = {}, onText = onText, begin = {
                sendNative(formatTeamPromptWithAttachments(text, attachments), attachments, DELIVERY_WHEN_IDLE).getOrThrow()
                null
            })
        }

        override suspend fun awaitNextTurn(
            update: suspend (TeamSessionStatus) -> Unit,
            onText: suspend (String) -> Unit,
        ): NativeTeamOutcome? =
            withContext(Dispatchers.IO + pinned) {
                if (!started || canceled || !binding.isLive()) return@withContext null
                turnObservation.observe(update, onText)
            }

        override suspend fun cancel(): Boolean = withContext(Dispatchers.IO + pinned) {
            if (canceled) return@withContext false
            canceled = true
            if (!started) return@withContext true
            runCatching {
                pinned.verify()
                dispatch.dispatchCancel(key,binding.runtime.id,route).isSuccess
            }.getOrDefault(false)
        }

        override suspend fun close() {
            val serverName = mcpServerName ?: return
            mcpServerName = null
            withContext(NonCancellable + Dispatchers.IO + pinned) {
                teamMcpEndpoint?.let { removeAgyTeamMcp(serverName, it, hubUrl, ::teamMcpOwnerCurrent) }
            }
        }

    }

    companion object {
        private const val DEFAULT_POLICY = "CASCADE_COMMANDS_AUTO_EXECUTION_OFF"
        private const val DELIVERY_NEXT_INVOCATION = "MESSAGE_DELIVERY_STRATEGY_NEXT_INVOCATION"
        private const val DELIVERY_WHEN_IDLE = "MESSAGE_DELIVERY_STRATEGY_WHEN_IDLE"

    }
}

