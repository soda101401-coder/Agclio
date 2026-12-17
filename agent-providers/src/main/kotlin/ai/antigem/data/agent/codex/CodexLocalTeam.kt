package ai.antigem.data.agent.codex

import ai.antigem.core.resources.R
import ai.antigem.data.agent.AgentPreferences
import ai.antigem.data.agent.opencode.o
import ai.antigem.data.agent.opencode.obj
import ai.antigem.data.agent.opencode.str
import ai.antigem.data.agent.team.NativeTeamRuntime
import ai.antigem.data.agent.team.TeamDeliveryMode
import ai.antigem.data.agent.team.TeamRuntimeBinding
import ai.antigem.data.agent.team.TeamSessionNode
import ai.antigem.data.agent.team.teamWorkspace
import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.RustCodexRuntime
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID

/** Codex-native injection and delivery only. Shared team behavior lives in NativeTeamRuntime. */
class CodexLocalTeam internal constructor(private val codex: CodexChatBackend) {
    private val runtime get() = NativeTeamRuntime.get(codex.application)
    val sessions get() = runtime.sessions
    val attemptReceiptChanges get() = runtime.attemptReceiptChanges
    fun receiptScope(conversation: Conversation) = runtime.receiptScope(conversation)
    fun receiptBelongsTo(node: TeamSessionNode, scope: String?) = runtime.receiptBelongsTo(node, scope)
    suspend fun recoveredAttempts(scope: String) = runtime.recoveredAttempts(scope)
    val statusFeedReady get() = runtime.statusFeedReady
    private val unresolvedWake = MutableStateFlow(emptySet<String>())
    val unconfirmedWakeRoots = unresolvedWake.asStateFlow()

    suspend fun cancelChild(rootId: String, childId: String): Boolean = runtime.cancelChild(rootId, childId)

    internal fun cancel(id: String?) {
        if (id != null && sessions.value.any {
                it.rootSessionId == id && it.parentSessionId != null && !it.status.isTerminal
            }) runtime.stopRoot(id)
    }

    internal fun onThreadDeleted(id: String) {
        runtime.stopRoot(id)
        unresolvedWake.update { it - id }
    }

    internal fun onBindingsChanged() = runtime.retireUnavailableBindings()

    internal suspend fun start(
        conversation: Conversation,
        binding: RustCodexRuntime.Binding?,
        params: JsonObject,
    ): Result<JsonElement> {
        val app = codex.application
        val workspace = teamWorkspace(conversation)?.takeIf { it.startsWith('/') }
        val cwd = params.str("cwd")
        val config = (params["config"] as? JsonObject).orEmpty()
        val teamKey = "mcp_servers.agclio_team"
        if (binding == null || binding.sharedServerUrl != null || conversation.readOnly ||
            conversation.isCloud || conversation.paseo || conversation.acpProvider != null ||
            workspace == null || cwd == null || teamKey in config || !RustCodexRuntime.managesLocal(app) ||
            (AgentPreferences.hasChosenSync(app) && !runtime.hasEnabledMemberKind(AgentPreferences.enabledSync(app)))
        ) {
            return codex.client.rpc("thread/start", params, binding = binding)
        }

        val bound = TeamRuntimeBinding(binding.runtime, workspace, cwd, AgentPersistentStorage.activeProfile(app)) {
            RustCodexRuntime.isActiveBinding(app, binding)
        }
        val enrollment = runtime.enroll(binding.session)
            ?: return codex.client.rpc("thread/start", params, binding = binding)
        var registered = false
        try {
            val teamConfig = buildJsonObject {
                put("url", enrollment.endpoint.url)
                put("http_headers", buildJsonObject {
                    enrollment.endpoint.headers.forEach { (name, value) -> put(name, value) }
                })
            }
            val response = codex.client.rpc("thread/start",
                JsonObject(params + ("config" to JsonObject(config + (teamKey to teamConfig)))), binding = binding)
            response.onFailure { if (it is CancellationException) throw it }
            val id = response.getOrNull().obj().o("thread").str("id") ?: return response
            val queue = codex.client.rpc("thread/queue/list", buildJsonObject { put("threadId", id) }, binding = binding)
            queue.onFailure { if (it is CancellationException) throw it }
            if (queue.isSuccess) {
                try {
                    runtime.registerRoot(id, AgentKind.CODEX, params.str("model").orEmpty(), conversation.title,
                        enrollment, bound, canDispatch = { canDispatch(id) }) { message, mode ->
                        deliver(id, binding, message, mode)
                    }
                    registered = true
                } catch (_: IllegalStateException) {
                    if (RustCodexRuntime.isActiveBinding(app, binding)) {
                        codex._toasts.tryEmit(app.getString(R.string.chat_local_team_unavailable))
                    }
                }
            }
            return response
        } finally {
            if (!registered) withContext(NonCancellable) { runtime.revoke(enrollment) }
        }
    }

    private fun canDispatch(id: String): Boolean {
        val permission = codex.effectivePermission.value?.takeIf { it.threadId == id } ?: return false
        return codex.planMode.value != true &&
            codex.permissionMode.value !in setOf("read-only", ":read-only") &&
            permission.sandboxType in setOf("workspaceWrite", "dangerFullAccess")
    }

    private suspend fun deliver(id: String, binding: RustCodexRuntime.Binding, text: String, mode: TeamDeliveryMode): Boolean =
        withContext(codex.worker) {
            if (mode != TeamDeliveryMode.QUEUE || !RustCodexRuntime.isActiveBinding(codex.application, binding)) return@withContext false
            val receiptId = UUID.nameUUIDFromBytes(("$id:$text").toByteArray()).toString()
            val queued = codex.client.rpc("thread/queue/add", buildJsonObject {
                put("threadId", id)
                put("clientUserMessageId", "agclio-team-$receiptId")
                put("input", JsonArray(listOf(codex.textInput(text))))
            }, binding = binding)
            if (queued.isFailure) {
                // An uncertain acknowledgement never falls back to another chat or resends input.
                codex._toasts.tryEmit(codex.application.getString(R.string.chat_local_team_delivery_unconfirmed))
                return@withContext false
            }
            if (id !in codex.running) {
                val wakeConfirmed = RustCodexRuntime.isActiveBinding(codex.application, binding) &&
                    codex.client.rpc("thread/queue/start", buildJsonObject { put("threadId", id) }, binding = binding).isSuccess
                unresolvedWake.update { if (wakeConfirmed) it - id else it + id }
            }
            // An accepted result remains in this native queue, including when the wake was not confirmed.
            if (RustCodexRuntime.isActiveBinding(codex.application, binding)) codex.refreshQueue(id, binding)
            true
        }
}
