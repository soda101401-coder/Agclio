package ai.antigem.data.agent.claude

import ai.antigem.data.agent.AgentPreferences
import ai.antigem.data.agent.team.NativeTeamRuntime
import ai.antigem.data.agent.team.TeamDeliveryMode
import ai.antigem.data.agent.team.TeamRuntimeBinding
import ai.antigem.data.agent.team.TeamSessionNode
import ai.antigem.data.agent.team.teamWorkspace
import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.RustClaudeRuntime
import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal fun buildTeamMcpConfig(endpoint: RustPublicServices.TeamMcpEndpoint): JsonObject = buildJsonObject {
    put("mcpServers", buildJsonObject {
        put("agclio_team", buildJsonObject {
            put("type", "http")
            put("url", endpoint.url)
            put("headers", buildJsonObject {
                endpoint.headers.forEach { (name, value) -> put(name, value) }
            })
        })
    })
}

/** Claude-native local team enrollment, registration, and root delivery. */
class ClaudeLocalTeam internal constructor(private val claude: ClaudeChatBackend) {
    private val runtime get() = NativeTeamRuntime.get(claude.application)
    val sessions get() = runtime.sessions
    val attemptReceiptChanges get() = runtime.attemptReceiptChanges
    fun receiptScope(conversation: Conversation) = runtime.receiptScope(conversation)
    fun receiptBelongsTo(node: TeamSessionNode, scope: String?) = runtime.receiptBelongsTo(node, scope)
    suspend fun recoveredAttempts(scope: String) = runtime.recoveredAttempts(scope)
    val statusFeedReady get() = runtime.statusFeedReady
    val unconfirmedWakeRoots get() = runtime.unconfirmedWakeRoots

    private val registeredRoots = ConcurrentHashMap.newKeySet<String>()
    private val rootCwds = ConcurrentHashMap<String, String>()

    suspend fun cancelChild(rootId: String, childId: String): Boolean = runtime.cancelChild(rootId, childId)

    internal fun isRegistered(id: String): Boolean = id in registeredRoots

    internal suspend fun enrollForRoot(
        conversation: Conversation,
        cwd: String,
    ): Pair<NativeTeamRuntime.Enrollment, JsonObject>? {
        val app = claude.application
        val workspace = teamWorkspace(conversation)?.takeIf { it.startsWith('/') }
        if (AuthPreferences.isRemoteEndpoint() ||
            conversation.readOnly ||
            conversation.isCloud ||
            conversation.paseo ||
            conversation.acpProvider != null ||
            ClaudeTranscript.isSubagentId(conversation.id) ||
            workspace == null ||
            !cwd.startsWith('/') ||
            !RustClaudeRuntime.managesLocal() ||
            conversation.id in registeredRoots ||
            (AgentPreferences.hasChosenSync(app) && !runtime.hasEnabledMemberKind(AgentPreferences.enabledSync(app)))
        ) {
            return null
        }
        val enrollment = runtime.enrollLocal(depth = 0, allowSpawn = true) ?: return null
        return enrollment to buildTeamMcpConfig(enrollment.endpoint)
    }

    internal suspend fun registerRoot(
        conversation: Conversation,
        cwd: String,
        model: String,
        enrollment: NativeTeamRuntime.Enrollment,
    ): Boolean {
        val app = claude.application
        val workspace = teamWorkspace(conversation)?.takeIf { it.startsWith('/') } ?: cwd
        val bound = TeamRuntimeBinding(
            runtime = RuntimeEnvironments.current(app),
            workspace = workspace,
            cwd = cwd,
            profile = AgentPersistentStorage.activeProfile(app),
        ) {
            !AuthPreferences.isRemoteEndpoint() && RustClaudeRuntime.managesLocal()
        }
        return try {
            runtime.registerRoot(
                id = conversation.id,
                kind = AgentKind.CLAUDE,
                model = model,
                title = conversation.title,
                enrollment = enrollment,
                binding = bound,
                canDispatch = { canDispatch(conversation.id) },
                deliver = { message, mode -> deliver(conversation.id, message, mode) },
            )
            registeredRoots.add(conversation.id)
            rootCwds[conversation.id] = cwd
            true
        } catch (_: IllegalStateException) {
            false
        }
    }

    internal suspend fun revoke(enrollment: NativeTeamRuntime.Enrollment) {
        runtime.revoke(enrollment)
    }

    internal fun onSessionClosed(id: String) {
        registeredRoots.remove(id)
        rootCwds.remove(id)
        runtime.stopRoot(id)
    }

    internal fun onSessionDeleted(id: String) {
        registeredRoots.remove(id)
        rootCwds.remove(id)
        runtime.stopRoot(id)
        runtime.setWakeUnconfirmed(id, false)
    }

    private fun canDispatch(id: String): Boolean {
        if (AuthPreferences.isRemoteEndpoint() || !RustClaudeRuntime.managesLocal()) return false
        if (claude.attachedId == id && claude._permissionMode.value == "plan") return false
        return true
    }

    private suspend fun deliver(id: String, text: String, mode: TeamDeliveryMode): Boolean =
        withContext(claude.worker) {
            if (AuthPreferences.isRemoteEndpoint() || !RustClaudeRuntime.managesLocal()) {
                return@withContext false
            }
            val uuid = UUID.randomUUID().toString()
            val frame = ClaudeJson.encodeToString(
                ClaudeUserMessage(
                    uuid = uuid,
                    message = ClaudeOutgoingMessage(listOf(ClaudeContentBlock(type = "text", text = text))),
                )
            )
            val liveSocket = claude.socket?.takeIf { claude.attachedId == id && it.isCurrent() }
            if (liveSocket != null) {
                val sent = liveSocket.send(frame)
                if (sent && (mode == TeamDeliveryMode.STEER || mode == TeamDeliveryMode.INTERRUPT)) {
                    claude.sendControl(ClaudeControlRequestBody(subtype = "interrupt"))
                }
                if (sent) runtime.setWakeUnconfirmed(id, false)
                return@withContext sent
            }

            if (claude.attachedId == id) {
                val revision = claude.attachmentRevision
                val prepared = claude.client.prepareSend(id, claude.spawnConfig(), claude.isOnDisk(id))
                if (prepared.isFailure || !claude.ownsAttachment(id, revision)) {
                    runtime.setWakeUnconfirmed(id, true)
                    return@withContext false
                }
                claude.ensureConnected(id)
                claude.send(frame)
                if (mode == TeamDeliveryMode.STEER || mode == TeamDeliveryMode.INTERRUPT) {
                    claude.sendControl(ClaudeControlRequestBody(subtype = "interrupt"))
                }
                runtime.setWakeUnconfirmed(id, false)
                return@withContext true
            }

            // Detached root: wake via prepareSend + connect without disturbing the currently open chat.
            val spawn = BridgeConfigFrame(
                cwd = rootCwds[id],
                model = claude._selectedModelId.value.ifBlank { "default" },
                effort = "default",
                thinking = "on",
            )
            val prepared = claude.client.prepareSend(id, spawn, existing = true)
            if (prepared.isFailure) {
                runtime.setWakeUnconfirmed(id, true)
                return@withContext false
            }
            val sent = try {
                withTimeoutOrNull(15_000) {
                    val opened = claude.client.connect(id, since = -1, spawn)
                        .first { it is ClaudeSocketEvent.Opened || it is ClaudeSocketEvent.Closed }
                    when (opened) {
                        is ClaudeSocketEvent.Opened -> {
                            val ok = opened.socket.send(frame)
                            if (ok && (mode == TeamDeliveryMode.STEER || mode == TeamDeliveryMode.INTERRUPT)) {
                                opened.socket.send(
                                    ClaudeJson.encodeToString(
                                        ClaudeControlRequest(
                                            request_id = "app_${UUID.randomUUID()}",
                                            request = ClaudeControlRequestBody(subtype = "interrupt"),
                                        )
                                    )
                                )
                            }
                            ok
                        }
                        else -> false
                    }
                } ?: false
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            runtime.setWakeUnconfirmed(id, !sent)
            sent
        }
}
