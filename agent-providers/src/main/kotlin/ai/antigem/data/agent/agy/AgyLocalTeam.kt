package ai.antigem.data.agent.agy

import ai.antigem.data.agent.AgentPreferences
import ai.antigem.data.agent.extensions.AGCLIO_TEAM_MCP_NAME
import ai.antigem.data.agent.extensions.reconcileLocalTeamMcp
import ai.antigem.data.agent.extensions.teamMcpConfig
import ai.antigem.data.agent.extensions.teamMcpLooksLikeAgclio
import ai.antigem.data.agent.extensions.teamMcpMatches
import ai.antigem.data.agent.team.NativeTeamRuntime
import ai.antigem.data.agent.team.TeamDeliveryMode
import ai.antigem.data.agent.team.TeamRuntimeBinding
import ai.antigem.data.agent.team.TeamSessionNode
import ai.antigem.data.agent.team.teamWorkspace
import ai.antigem.data.daemon.IdeApiClient
import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.AgyHubClient
import ai.antigem.data.remote.services.AgyHubPinnedOperation
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import android.util.Log
import exa.language_server_pb.MessageDeliveryStrategy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

private val agyTeamMcpMutex = Mutex()
private val agyTeamJson = Json { ignoreUnknownKeys = true }

internal fun parseAgyMcpConfigObject(raw: String?): JsonObject? {
    if (raw == null) return null
    val text = raw.trim()
    if (text.isEmpty()) return JsonObject(mapOf("mcpServers" to JsonObject(emptyMap())))
    val parsed = runCatching { agyTeamJson.parseToJsonElement(text) }.getOrNull() as? JsonObject ?: return null
    val servers = parsed["mcpServers"]
    if (servers != null && servers !is JsonObject) return null
    return parsed
}

internal fun agyMcpServersOf(root: JsonObject): JsonObject =
    (root["mcpServers"] as? JsonObject) ?: JsonObject(emptyMap())

internal fun agyMcpServerEnabled(entry: JsonObject?): Boolean =
    (entry?.get("disabled") as? JsonPrimitive)?.booleanOrNull != true

internal fun withAgyMcpServer(root: JsonObject, name: String, config: JsonObject): JsonObject {
    val servers = agyMcpServersOf(root).toMutableMap()
    servers[name] = config
    return JsonObject(root + ("mcpServers" to JsonObject(servers)))
}

internal fun withoutAgyMcpServer(root: JsonObject, name: String): JsonObject {
    val servers = agyMcpServersOf(root).toMutableMap()
    servers.remove(name)
    return JsonObject(root + ("mcpServers" to JsonObject(servers)))
}

/**
 * AGY Hub (`agy --hub`) native local team enrollment, `mcp_config.json` reconciliation,
 * and result delivery back to the root cascade.
 */
class AgyLocalTeam internal constructor(private val agy: AgyChatBackend) {
    private val runtime get() = NativeTeamRuntime.get(agy.application)

    val sessions get() = runtime.sessions
    val attemptReceiptChanges get() = runtime.attemptReceiptChanges
    fun receiptScope(conversation: Conversation) = runtime.receiptScope(conversation)
    fun receiptBelongsTo(node: TeamSessionNode, scope: String?) = runtime.receiptBelongsTo(node, scope)
    suspend fun recoveredAttempts(scope: String) = runtime.recoveredAttempts(scope)
    val statusFeedReady get() = runtime.statusFeedReady
    val unconfirmedWakeRoots get() = runtime.unconfirmedWakeRoots

    suspend fun cancelChild(rootId: String, childId: String): Boolean = runtime.cancelChild(rootId, childId)

    private data class ActiveRoot(
        val enrollment: NativeTeamRuntime.Enrollment,
        val runtimeId: String,
        val hubUrl: String,
        val binding: TeamRuntimeBinding,
        val pinned: AgyHubPinnedOperation,
    )

    private val activeRoots = ConcurrentHashMap<String, ActiveRoot>()

    internal suspend fun ensureRoot(
        conversation: Conversation,
        pinned: AgyHubPinnedOperation,
        hubUrl: String,
    ) {
        val app = agy.application
        if (AuthPreferences.isRemoteEndpoint() || conversation.readOnly ||
            conversation.isCloud || conversation.paseo || conversation.acpProvider != null
        ) {
            return
        }
        val workspace = teamWorkspace(conversation)?.takeIf { it.startsWith('/') } ?: return
        if (AgentPreferences.hasChosenSync(app) &&
            !runtime.hasEnabledMemberKind(AgentPreferences.enabledSync(app))
        ) {
            return
        }

        val ownsLocal = LocalServerManager.ownsAgyHub()
        val targetRuntimeId = pinned.runtimeId ?: agy.nativeRuntimeId(conversation.id)
        val runtimeEnv = targetRuntimeId?.let { RuntimeEnvironments.byId(app, it) }
            ?: RuntimeEnvironments.current(app)
        if (ownsLocal) {
            val rpc = LocalServerManager.currentAgyHubRpcBinding(runtimeEnv.id)
            if (rpc?.loggedIn != true) return
        } else if (!agy.systemConnectionState.value.canSend) {
            return
        }

        val existing = activeRoots[conversation.id]
        if (existing != null) {
            if (existing.runtimeId == runtimeEnv.id && existing.binding.isLive()) {
                runCatching { attachTeamMcp(existing.enrollment, hubUrl) }
                    .onFailure {
                        if (it is CancellationException) throw it
                        Log.w(TAG, "Unable to refresh AGY team MCP for ${conversation.id}: ${it.message}")
                    }
                return
            }
            activeRoots.remove(conversation.id, existing)
            runtime.stopRoot(conversation.id, existing.enrollment)
        }

        val mappedCwd = RuntimeEnvironments.projectPathForRuntime(app, runtimeEnv, workspace)
            .takeIf { it.startsWith('/') } ?: workspace
        val enrollment = runtime.enrollLocal(depth = 0, allowSpawn = true) ?: return

        var mcpAttached = false
        var registered = false
        try {
            mcpAttached = attachTeamMcp(enrollment, hubUrl)
            if (!mcpAttached) return
            val binding = TeamRuntimeBinding(
                runtime = runtimeEnv,
                workspace = workspace,
                cwd = mappedCwd,
                profile = AgentPersistentStorage.activeProfile(app),
            ) {
                isHubLive(ownsLocal, runtimeEnv.id)
            }
            val modelId = conversation.modelId.ifBlank { agy.modelOfChat(conversation.id) }
            runtime.registerRoot(
                id = conversation.id,
                kind = AgentKind.AGY,
                model = modelId,
                title = conversation.title,
                enrollment = enrollment,
                binding = binding,
                canDispatch = { canDispatch(conversation.id, ownsLocal, runtimeEnv.id) },
                deliver = { text, mode -> deliver(conversation.id, hubUrl, pinned, ownsLocal, runtimeEnv.id, text, mode) },
            )
            activeRoots[conversation.id] = ActiveRoot(
                enrollment = enrollment,
                runtimeId = runtimeEnv.id,
                hubUrl = hubUrl,
                binding = binding,
                pinned = pinned,
            )
            registered = true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Log.w(TAG, "Unable to register AGY local team root ${conversation.id}", failure)
        } finally {
            if (!registered) {
                withContext(NonCancellable) {
                    runCatching { runtime.revoke(enrollment) }
                    if (mcpAttached && activeRoots.isEmpty()) {
                        removeTeamMcp(hubUrl)
                    }
                }
            }
        }
    }

    internal fun cancel(id: String?) {
        if (id != null && sessions.value.any {
                it.rootSessionId == id && it.parentSessionId != null && !it.status.isTerminal
            }
        ) {
            runtime.stopRoot(id)
        }
    }

    internal fun onSessionDeleted(id: String) {
        val removed = activeRoots.remove(id)
        runtime.stopRoot(id)
        if (removed != null) {
            agy.backendScope.launch(Dispatchers.IO + removed.pinned) {
                withContext(NonCancellable) {
                    runCatching { runtime.revoke(removed.enrollment) }
                    if (activeRoots.isEmpty()) {
                        removeTeamMcp(removed.hubUrl)
                    }
                }
            }
        }
    }

    internal fun onStop() {
        val snapshot = activeRoots.entries.toList()
        activeRoots.clear()
        for ((id, _) in snapshot) {
            runtime.stopRoot(id)
        }
        val last = snapshot.lastOrNull()?.value ?: return
        CoroutineScope(SupervisorJob() + Dispatchers.IO + last.pinned).launch {
            withContext(NonCancellable) {
                for ((_, active) in snapshot) {
                    runCatching { runtime.revoke(active.enrollment) }
                }
                removeTeamMcp(last.hubUrl)
            }
        }
    }

    private fun isHubLive(ownsLocal: Boolean, runtimeId: String): Boolean {
        if (AuthPreferences.isRemoteEndpoint()) return false
        return if (ownsLocal) {
            LocalServerManager.currentAgyHubRpcBinding(runtimeId)?.loggedIn == true
        } else {
            agy.systemConnectionState.value.canSend
        }
    }

    private fun canDispatch(id: String, ownsLocal: Boolean, runtimeId: String): Boolean {
        if (!isHubLive(ownsLocal, runtimeId)) return false
        if (agy.securityManager.effectivePlanningMode()) return false
        val conv = agy._currentConversation.value?.takeIf { it.id == id }
            ?: agy._conversations.value.firstOrNull { it.id == id }
        if (conv != null && (conv.readOnly || conv.isCloud || conv.paseo || conv.acpProvider != null)) {
            return false
        }
        return true
    }

    private suspend fun deliver(
        id: String,
        hubUrl: String,
        pinned: AgyHubPinnedOperation,
        ownsLocal: Boolean,
        runtimeId: String,
        text: String,
        mode: TeamDeliveryMode,
    ): Boolean = withContext(Dispatchers.IO + pinned) {
        if (!isHubLive(ownsLocal, runtimeId)) return@withContext false
        val strategy = when (mode) {
            TeamDeliveryMode.STEER -> MessageDeliveryStrategy.MESSAGE_DELIVERY_STRATEGY_NEXT_INVOCATION
            TeamDeliveryMode.QUEUE -> MessageDeliveryStrategy.MESSAGE_DELIVERY_STRATEGY_WHEN_IDLE
            TeamDeliveryMode.INTERRUPT -> return@withContext false
        }
        val conv = agy._currentConversation.value?.takeIf { it.id == id }
            ?: agy._conversations.value.firstOrNull { it.id == id }
        val modelId = conv?.modelId?.takeIf { it.isNotBlank() } ?: agy.modelOfChat(id)
        val modelEnum = AgyHubClient.resolveModelEnum(modelId)
        val autoExecutionPolicy = agy.securityManager.commandPolicy(conv)
        runCatching {
            pinned.verify()
            agy.agyHubClient.sendUserPrompt(
                cascadeId = id,
                text = text,
                modelEnum = modelEnum,
                autoExecutionPolicy = autoExecutionPolicy,
                hubUrl = hubUrl,
                deliveryStrategy = strategy,
                clientMessageId = UUID.randomUUID().toString(),
                isSupplement = mode == TeamDeliveryMode.STEER,
                planningMode = agy.securityManager.effectivePlanningMode(),
            ).isSuccess
        }.getOrDefault(false)
    }

    private suspend fun attachTeamMcp(
        enrollment: NativeTeamRuntime.Enrollment,
        hubUrl: String,
    ): Boolean = agyTeamMcpMutex.withLock {
        val callerToken = enrollment.endpoint.headers["X-Agclio-Team-Token"]
            ?: return@withLock false
        val root = parseAgyMcpConfigObject(IdeApiClient.getMcpConfig()) ?: return@withLock false
        val servers = agyMcpServersOf(root)
        val existingElement = servers[AGCLIO_TEAM_MCP_NAME]
        val existingConfig = existingElement as? JsonObject
        if (existingElement != null && (existingConfig == null || !teamMcpLooksLikeAgclio(existingConfig))) {
            return@withLock false
        }
        val alreadyMatched = existingConfig != null &&
            agyMcpServerEnabled(existingConfig) &&
            teamMcpMatches(enrollment.endpoint, AgentKind.AGY, existingConfig)
        var upserted = false
        val modified = reconcileLocalTeamMcp(
            context = agy.application,
            agent = AgentKind.AGY,
            callerSessionId = enrollment.actor,
            callerToken = callerToken,
            shouldAttach = true,
            existingPresent = existingElement != null,
            existingConfig = existingConfig,
            isExistingEnabled = agyMcpServerEnabled(existingConfig),
            onRemove = {
                val updated = withoutAgyMcpServer(root, AGCLIO_TEAM_MCP_NAME)
                check(IdeApiClient.saveMcpConfig(updated.toString())) { "AGY team MCP removal write failed" }
            },
            onUpsert = { endpoint, _ ->
                val updated = withAgyMcpServer(root, AGCLIO_TEAM_MCP_NAME, teamMcpConfig(endpoint, AgentKind.AGY))
                check(IdeApiClient.saveMcpConfig(updated.toString())) { "AGY team MCP write failed" }
                upserted = true
            },
        )
        if (modified) {
            agy.agyHubClient.refreshMcpServers(hubUrl).onFailure {
                Log.w(TAG, "AGY Hub refreshMcpServers failed after attaching team MCP: ${it.message}")
            }
        }
        alreadyMatched || upserted
    }

    private suspend fun removeTeamMcp(hubUrl: String) = agyTeamMcpMutex.withLock {
        if (AuthPreferences.isRemoteEndpoint()) return@withLock
        runCatching {
            val root = parseAgyMcpConfigObject(IdeApiClient.getMcpConfig()) ?: return@withLock
            val servers = agyMcpServersOf(root)
            val existingElement = servers[AGCLIO_TEAM_MCP_NAME]
            val existingConfig = existingElement as? JsonObject
            val modified = reconcileLocalTeamMcp(
                context = agy.application,
                agent = AgentKind.AGY,
                callerSessionId = null,
                callerToken = null,
                shouldAttach = false,
                existingPresent = existingElement != null,
                existingConfig = existingConfig,
                isExistingEnabled = agyMcpServerEnabled(existingConfig),
                onRemove = {
                    val updated = withoutAgyMcpServer(root, AGCLIO_TEAM_MCP_NAME)
                    check(IdeApiClient.saveMcpConfig(updated.toString())) { "AGY team MCP removal write failed" }
                },
                onUpsert = { _, _ -> },
            )
            if (modified) {
                agy.agyHubClient.refreshMcpServers(hubUrl).onFailure {
                    Log.w(TAG, "AGY Hub refreshMcpServers failed after removing team MCP: ${it.message}")
                }
            }
        }.onFailure {
            if (it is CancellationException) throw it
            Log.w(TAG, "Unable to remove AGY local team MCP: ${it.message}")
        }
    }

    companion object {
        private const val TAG = "AgyLocalTeam"
    }
}
