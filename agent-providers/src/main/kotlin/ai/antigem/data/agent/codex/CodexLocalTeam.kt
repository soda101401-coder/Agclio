package ai.antigem.data.agent.codex

import ai.antigem.core.resources.R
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
    private val selections = MutableStateFlow(emptySet<String>())
    val selected = selections.asStateFlow()
    val sessions get() = runtime.sessions
    val attemptReceiptChanges get() = runtime.attemptReceiptChanges
    fun receiptScope(conversation: Conversation) = runtime.receiptScope(conversation)
    fun receiptBelongsTo(node: TeamSessionNode, scope: String?) = runtime.receiptBelongsTo(node, scope)
    suspend fun recoveredAttempts(scope: String) = runtime.recoveredAttempts(scope)
    val statusFeedReady get() = runtime.statusFeedReady
    private val unresolvedWake = MutableStateFlow(emptySet<String>())
    val unconfirmedWakeRoots = unresolvedWake.asStateFlow()

    fun available(): Boolean = RustCodexRuntime.managesLocal(codex.application)
    fun hasEnabledMemberKind(enabled: Collection<AgentKind>): Boolean = runtime.hasEnabledMemberKind(enabled.toSet())
    fun choose(draftId: String, enabled: Boolean): Boolean {
        if (!draftId.startsWith("codex-new-") || !available()) return false
        selections.update { ids ->
            ids.filterNot { it.startsWith("codex-new-") }.toSet() + if (enabled) setOf(draftId) else emptySet()
        }
        return true
    }

    suspend fun cancelChild(rootId: String, childId: String): Boolean = runtime.cancelChild(rootId, childId)

    internal fun cancel(id: String?) {
        if (id != null && id in selections.value) runtime.stopRoot(id)
    }

    internal fun onThreadDeleted(id: String) {
        if (id !in selections.value) return
        runtime.stopRoot(id)
        selections.update { it - id }
        unresolvedWake.update { it - id }
    }

    internal fun onBindingsChanged() = runtime.retireUnavailableBindings()

    internal suspend fun start(
        conversation: Conversation,
        binding: RustCodexRuntime.Binding?,
        params: JsonObject,
    ): Result<JsonElement> {
        if (conversation.id !in selections.value) return codex.client.rpc("thread/start", params, binding = binding)
        return runCatching {
            val app = codex.application
            val pinned = checkNotNull(binding) { app.getString(R.string.chat_local_team_unavailable) }
            val workspace = checkNotNull(teamWorkspace(conversation)?.takeIf { it.startsWith('/') }) {
                app.getString(R.string.chat_local_team_workspace)
            }
            val cwd = params.str("cwd") ?: error(app.getString(R.string.chat_local_team_workspace))
            val bound = TeamRuntimeBinding(pinned.runtime, workspace, cwd, AgentPersistentStorage.activeProfile(app)) {
                RustCodexRuntime.isActiveBinding(app, pinned)
            }
            val enrollment = runtime.enroll(pinned.session)
                ?: error(app.getString(R.string.chat_local_team_unavailable))
            try {
                val config = (params["config"] as? JsonObject).orEmpty() + ("mcp_servers.agclio_team" to buildJsonObject {
                    put("url", enrollment.endpoint.url)
                    put("http_headers", buildJsonObject {
                        enrollment.endpoint.headers.forEach { (name, value) -> put(name, value) }
                    })
                })
                val response = codex.client.rpc("thread/start",
                    JsonObject(params + ("config" to JsonObject(config))), binding = pinned).getOrThrow()
                val id = response.obj().o("thread").str("id") ?: error(app.getString(R.string.chat_local_team_unavailable))
                val queue = codex.client.rpc("thread/queue/list", buildJsonObject { put("threadId", id) }, binding = pinned)
                check(queue.isSuccess) { app.getString(R.string.chat_local_team_unavailable) }
                runtime.registerRoot(id, AgentKind.CODEX, params.str("model").orEmpty(), conversation.title, enrollment, bound) { message, mode ->
                    deliver(id, pinned, message, mode)
                }
                selections.update { it - conversation.id + id }
                response
            } catch (failure: Throwable) {
                withContext(NonCancellable) { runtime.revoke(enrollment) }
                throw failure
            }
        }.onFailure { if (it is CancellationException) throw it }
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
