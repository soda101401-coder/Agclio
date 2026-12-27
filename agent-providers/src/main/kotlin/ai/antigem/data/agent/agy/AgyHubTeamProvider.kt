package ai.antigem.data.agent.agy

import ai.antigem.data.agent.AgentPreferences
import ai.antigem.data.agent.acp.AcpPreferences
import ai.antigem.data.agent.extensions.scopedTeamMcpName
import ai.antigem.data.agent.team.NativeTeamChild
import ai.antigem.data.agent.team.TeamNativeOwner
import ai.antigem.data.agent.team.NativeTeamOutcome
import ai.antigem.data.agent.team.NativeTeamProvider
import ai.antigem.data.agent.team.TeamChildSpawnRequest
import ai.antigem.data.agent.team.TeamDeliveryMode
import ai.antigem.data.agent.team.TeamDispatchRefused
import ai.antigem.data.agent.team.TeamMemberProfile
import ai.antigem.data.agent.team.TeamProviderCapabilities
import ai.antigem.data.agent.team.TeamRuntimeBinding
import ai.antigem.data.agent.team.TeamSessionStatus
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.session.AgclioV2ServicesClient
import ai.antigem.data.session.AgclioSessionClient
import ai.antigem.data.session.TeamDispatchClient
import ai.antigem.data.session.ProviderId
import ai.antigem.data.session.SessionKey
import ai.antigem.data.session.SessionRuntimeJson
import ai.antigem.data.session.toSessionAttachment
import ai.antigem.data.local.RustLocalBridge
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.AgyBridgeService
import ai.antigem.data.remote.AgyHubClient
import ai.antigem.data.remote.services.AgyHubPinnedOperation
import ai.antigem.domain.chat.ProtoStepTranscriptMapper
import ai.antigem.data.agent.team.formatTeamPromptWithAttachments
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.MessageRole
import android.app.Application
import org.json.JSONObject
import java.util.TreeMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/** Native AGY Hub (`agy --hub`) team child provider using dedicated cascade streams. */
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

    override suspend fun profiles(binding: TeamRuntimeBinding, filter: AgentKind?): List<TeamMemberProfile> {
        if (filter != null && filter != AgentKind.AGY) return emptyList()
        if (!binding.isLive()) return emptyList()
        if (AcpPreferences.get(app).selection(AgentKind.AGY) == "acp" || !enabled(AgentKind.AGY)) {
            return emptyList()
        }
        val ownsLocal = LocalServerManager.ownsAgyHub()
        if (!ownsLocal && !AgyBridgeService.instance.systemConnectionState.value.canSend) {
            return emptyList()
        }

        val models = try {
            if (ownsLocal) prepareLocalAgyHub(binding)
            withTimeoutOrNull(4_000) {
                val runtimeId = binding.runtime.id.takeIf { ownsLocal }
                val pinned = AgyHubPinnedOperation.capture(runtimeId)
                withContext(Dispatchers.IO + pinned) {
                    if (ownsLocal) {
                        val owner = LocalServerManager.currentAgyHubRpcBinding(binding.runtime.id)
                            ?: return@withContext null
                        val host = currentHost()?.takeIf { it.isAlive && it.generation == owner.hostGeneration }
                            ?: return@withContext null
                        val response = AgclioSessionClient({host.baseUrl},{mapOf(host.authHeaderName to "1")})
                            .providerControls(binding.profile, ProviderId.AGY, runtimeId = owner.runtimeId)
                            .getOrThrow()
                        pinned.verify()
                        if (!binding.isLive() || currentHost() !== host ||
                            !LocalServerManager.isCurrentAgyHubRpcBinding(owner)) return@withContext null
                        // Do not admit another account's cached native model list.
                        if (response.source != "native") return@withContext null
                        val models = (response.catalog.nativeExt as? JsonObject)?.get("models")
                            ?: return@withContext null
                        SessionRuntimeJson.decodeFromJsonElement<List<AiModel>>(models)
                    } else {
                        // Unmanaged remote Hubs retain their native catalog protocol.
                        AgyHubClient().getAvailableModels(forceRefresh = false, hubUrl = AuthPreferences.currentHubUrl)
                            .getOrThrow().also { pinned.verify() }
                    }
                }
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { null } ?: return emptyList()
        if (!binding.isLive()) return emptyList()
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
                    displayName = model.displayName.ifBlank { model.id },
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
            ai.antigem.data.agent.team.DotIsolatedSessionRegistry.get(app).register(cascadeId)
        }
        val child=Child(
            cascadeId = cascadeId,
            modelId = request.profile.modelId,
            workspaceUri = workspaceUri,
            binding = binding,
            pinned = pinned,
            teamMcpEndpoint = request.teamMcpEndpoint,
            host=host, hubOwner=owner,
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
    ) : NativeTeamChild {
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
            val imageItems=attachments.filter { it.isImage && !it.base64.isNullOrBlank() }.map { it.toSessionAttachment().copy(path="",url=null,reference=false) }
            return dispatch.dispatchSend(key,binding.runtime.id,JsonPrimitive(text),imageItems,params=buildJsonObject {
                put("modelEnum",modelEnum);put("autoExecutionPolicy",autoExecutionPolicy);put("deliveryStrategy",strategy);put("clientMessageId",UUID.randomUUID().toString());put("generation",hubOwner.generation);put("isSupplement",supplement)
            },extraHeaders=route)
        }
        private val stepsByIndex = TreeMap<Int, JSONObject>()
        private val hubUrl = AuthPreferences.currentHubUrl
        private val modelEnum = AgyHubClient.resolveModelEnum(modelId)

        @Volatile private var started = false
        @Volatile private var canceled = false
        @Volatile private var autoExecutionPolicy = DEFAULT_POLICY
        @Volatile private var mcpServerName: String? = null

        suspend fun prepareNative()=withContext(Dispatchers.IO+pinned){
                check(binding.isLive() && host.isAlive && currentHost()===host);pinned.verify()
                if (teamMcpEndpoint != null && mcpServerName == null) {
                    val plannedName = teamMcpEndpoint.headers["X-Agclio-Team-Session"]
                        ?.takeIf { it.isNotBlank() }
                        ?.let(::scopedTeamMcpName)
                    if (plannedName != null) {
                        mcpServerName = plannedName
                        check(upsertAgyTeamMcp(app,teamMcpEndpoint,hubClient,hubUrl)==plannedName){"AGY Team MCP config was not confirmed"}
                        val ready=withTimeoutOrNull(15_000){while(binding.isLive()){pinned.verify();val state=hubClient.getMcpServerStates(hubUrl).getOrNull()?.firstOrNull{it.name==plannedName && it.isEnabled && it.status=="MCP_SERVER_STATUS_READY" && it.tools.isNotEmpty()};if(state!=null)return@withTimeoutOrNull true;delay(250)};false}==true
                        check(ready){"AGY native Team MCP is not connected"}
                    }
                }
                val policy = catalog.agyConfig(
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
                stepsByIndex.clear()
                if (canceled) {
                    runCatching { dispatch.dispatchCancel(key,binding.runtime.id,route) }
                    return@withContext NativeTeamOutcome(TeamSessionStatus.CANCELLED)
                }

                val formattedPrompt = formatTeamPromptWithAttachments(prompt, attachments)
                val sendRes=sendNative("Task delegated by the local team:\n\n$formattedPrompt",attachments,DELIVERY_NEXT_INVOCATION)
                sendRes.exceptionOrNull()?.let { if(it is CancellationException) throw it }
                if (sendRes.isFailure) {
                    return@withContext NativeTeamOutcome(
                        TeamSessionStatus.FAILED,
                        sendRes.exceptionOrNull()?.message.orEmpty(),
                    )
                }

                update(TeamSessionStatus.RUNNING)
                observeTurn(waitForNewActivity = false, update = update, onText = onText)
                    ?: NativeTeamOutcome(if (canceled) TeamSessionStatus.CANCELLED else TeamSessionStatus.FAILED)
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

        override suspend fun awaitNextTurn(
            update: suspend (TeamSessionStatus) -> Unit,
            onText: suspend (String) -> Unit,
        ): NativeTeamOutcome? =
            withContext(Dispatchers.IO + pinned) {
                if (!started || canceled || !binding.isLive()) return@withContext null
                observeTurn(waitForNewActivity = true, update = update, onText = onText)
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
                removeAgyTeamMcp(app, serverName, hubClient, hubUrl)
            }
        }

        private suspend fun observeTurn(
            waitForNewActivity: Boolean,
            update: suspend (TeamSessionStatus) -> Unit,
            onText: suspend (String) -> Unit,
        ): NativeTeamOutcome? {
            val initialUserCount = stepsByIndex.values.count(ProtoStepTranscriptMapper::isUserStep)
            var sawActivity = false
            var lastEmitted = ""
            var backoffMs = 500L

            while (currentCoroutineContext().isActive && binding.isLive()) {
                var completedOutcome: NativeTeamOutcome? = null
                try {
                    pinned.verify()
                    hubClient.streamAgentStateUpdates(id, hubUrl).collect { resp ->
                        backoffMs = 500L
                        val stateUpdate = resp.optJSONObject("update") ?: return@collect
                        val mainUpdate = stateUpdate.optJSONObject("mainTrajectoryUpdate")
                        val stepsUpdate = mainUpdate?.optJSONObject("stepsUpdate")
                        val stepsArr = stepsUpdate?.optJSONArray("steps")
                        if (stepsArr != null && stepsArr.length() > 0) {
                            val indicesArr = stepsUpdate.optJSONArray("indices")
                            val indices = buildList {
                                if (indicesArr != null) {
                                    for (i in 0 until indicesArr.length()) {
                                        if (!indicesArr.isNull(i)) add(indicesArr.optInt(i))
                                    }
                                }
                            }
                            if (indices.isEmpty() || indices.firstOrNull() == 0) {
                                stepsByIndex.clear()
                            }
                            for (pos in 0 until stepsArr.length()) {
                                val step = stepsArr.optJSONObject(pos) ?: continue
                                val idx = indices.getOrNull(pos) ?: pos
                                stepsByIndex[idx] = step
                            }
                        }

                        val orderedSteps = stepsByIndex.values.toList()
                        val waitingStep = orderedSteps.lastOrNull(ProtoStepTranscriptMapper::isWaitingInteraction)
                        val daemonActive = isActiveRunStatus(stateUpdate.opt("status"))
                        val lastStepStatus = orderedSteps.lastOrNull()?.let(ProtoStepTranscriptMapper::stepStatus)
                        val hasErrorStep = lastStepStatus == ProtoStepTranscriptMapper.STATUS_ERROR ||
                            mainUpdate?.optJSONObject("lastStepError") != null
                        val hasCanceledStep = lastStepStatus == ProtoStepTranscriptMapper.STATUS_CANCELED ||
                            lastStepStatus == ProtoStepTranscriptMapper.STATUS_INTERRUPTED
                        val phase = when {
                            waitingStep != null && ProtoStepTranscriptMapper.isAskInputStep(waitingStep) -> AgentRunPhase.WAITING_INPUT
                            waitingStep != null -> AgentRunPhase.WAITING_APPROVAL
                            daemonActive -> AgentRunPhase.GENERATING
                            canceled || hasCanceledStep -> AgentRunPhase.CANCELED
                            hasErrorStep -> AgentRunPhase.FAILED
                            else -> AgentRunPhase.IDLE
                        }
                        val fullyIdle = !stateUpdate.isNull("fullyIdle") && stateUpdate.optBoolean("fullyIdle", false)
                        val active = daemonActive || waitingStep != null || !fullyIdle
                        val messages = ProtoStepTranscriptMapper.projectSteps(orderedSteps, id)
                        val userCount = messages.count { it.role == MessageRole.USER }

                        if (active || (waitForNewActivity && userCount > initialUserCount)) {
                            sawActivity = true
                        }
                        if (!sawActivity) {
                            if (canceled || !binding.isLive()) {
                                throw StreamStopSignal()
                            }
                            return@collect
                        }

                        when (phase) {
                            AgentRunPhase.WAITING_APPROVAL -> update(TeamSessionStatus.WAITING_APPROVAL)
                            AgentRunPhase.WAITING_INPUT -> update(TeamSessionStatus.WAITING_INPUT)
                            else -> if (active) update(TeamSessionStatus.RUNNING)
                        }
                        val lastUserIdx = messages.indexOfLast { it.role == MessageRole.USER }
                        val lastAssistantIdx = messages.indexOfLast { it.role == MessageRole.ASSISTANT }
                        if (lastAssistantIdx > lastUserIdx) {
                            val partial = messages[lastAssistantIdx].content
                            if (partial.isNotBlank() && partial != lastEmitted) {
                                lastEmitted = partial
                                onText(partial)
                            }
                        }

                        if (!active) {
                            val status = when {
                                canceled || phase == AgentRunPhase.CANCELED -> TeamSessionStatus.CANCELLED
                                phase == AgentRunPhase.FAILED -> TeamSessionStatus.FAILED
                                else -> TeamSessionStatus.COMPLETED
                            }
                            val summary = if (status == TeamSessionStatus.COMPLETED) {
                                messages.lastOrNull { it.role == MessageRole.ASSISTANT && !it.isStreaming }
                                    ?.content
                                    ?.takeIf { it.isNotBlank() }
                                    ?: messages.lastOrNull { it.role == MessageRole.ASSISTANT }?.content.orEmpty()
                            } else {
                                ""
                            }
                            completedOutcome = NativeTeamOutcome(status, summary)
                            throw StreamStopSignal()
                        }
                    }
                } catch (_: StreamStopSignal) {
                    return completedOutcome
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    if (canceled || !binding.isLive()) {
                        return if (sawActivity) {
                            NativeTeamOutcome(if (canceled) TeamSessionStatus.CANCELLED else TeamSessionStatus.FAILED)
                        } else {
                            null
                        }
                    }
                }

                if (completedOutcome != null) return completedOutcome
                if (canceled || !binding.isLive()) {
                    return if (sawActivity) {
                        NativeTeamOutcome(if (canceled) TeamSessionStatus.CANCELLED else TeamSessionStatus.FAILED)
                    } else {
                        null
                    }
                }
                delay(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(5_000L)
            }
            return null
        }
    }

    private class StreamStopSignal : CancellationException("AGY Hub stream turn settled")

    companion object {
        private const val DEFAULT_POLICY = "CASCADE_COMMANDS_AUTO_EXECUTION_OFF"
        private const val DELIVERY_NEXT_INVOCATION = "MESSAGE_DELIVERY_STRATEGY_NEXT_INVOCATION"
        private const val DELIVERY_WHEN_IDLE = "MESSAGE_DELIVERY_STRATEGY_WHEN_IDLE"

        private fun isActiveRunStatus(raw: Any?): Boolean = when (raw) {
            is Number -> raw.toInt() in setOf(2, 3, 4)
            is String -> when (raw.trim()) {
                "CASCADE_RUN_STATUS_RUNNING", "CASCADE_RUN_STATUS_BUSY", "CASCADE_RUN_STATUS_CANCELING",
                "2", "3", "4" -> true
                else -> false
            }
            else -> false
        }
    }
}
