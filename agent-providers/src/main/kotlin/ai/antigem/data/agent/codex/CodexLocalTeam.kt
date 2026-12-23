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
import android.app.Application
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Codex-native injection and delivery only. Shared team behavior lives in NativeTeamRuntime. */
class CodexLocalTeam internal constructor(private val codex: CodexSessionFacade) {
    private val runtime get() = NativeTeamRuntime.get(codex.application)
    val sessions get() = runtime.sessions
    val attemptReceiptChanges get() = runtime.attemptReceiptChanges
    fun receiptScope(conversation: Conversation) = runtime.receiptScope(conversation)
    fun receiptBelongsTo(node: TeamSessionNode, scope: String?) = runtime.receiptBelongsTo(node, scope)
    suspend fun recoveredAttempts(scope: String) = runtime.recoveredAttempts(scope)
    val statusFeedReady get() = runtime.statusFeedReady
    val unconfirmedWakeRoots get() = runtime.unconfirmedWakeRoots
    private val resumingThreads = ConcurrentHashMap.newKeySet<String>()

    suspend fun cancelChild(rootId: String, childId: String): Boolean = runtime.cancelChild(rootId, childId)

    internal fun cancel(id: String?) {
        if (id != null && sessions.value.any {
                it.rootSessionId == id && it.parentSessionId != null && !it.status.isTerminal
            }) runtime.stopRoot(id)
    }

    internal fun onThreadDeleted(id: String) {
        runtime.stopRoot(id)
        runtime.setWakeUnconfirmed(id, false)
    }

    internal fun onBindingsChanged() = runtime.retireUnavailableBindings()

    internal suspend fun start(
        conversation: Conversation,
        binding: RustCodexRuntime.Binding?,
        params: JsonObject,
        validatePermission: () -> String? = { null },
    ): Result<JsonElement> {
        suspend fun startNative(input: JsonObject): Result<JsonElement> {
            validatePermission()?.let { return Result.failure(IllegalStateException(it)) }
            return codex.client.rpc("thread/start", input, binding = binding)
        }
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
            return startNative(params)
        }

        val bound = TeamRuntimeBinding(binding.runtime, workspace, cwd, AgentPersistentStorage.activeProfile(app)) {
            RustCodexRuntime.isActiveBinding(app, binding)
        }
        val enrollment = runtime.enroll(binding.session)
            ?: return startNative(params)
        var registered = false
        try {
            val teamConfig = buildJsonObject {
                put("url", enrollment.endpoint.url)
                put("http_headers", buildJsonObject {
                    enrollment.endpoint.headers.forEach { (name, value) -> put(name, value) }
                })
            }
            val response = startNative(JsonObject(params + ("config" to JsonObject(config + (teamKey to teamConfig)))))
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

    internal suspend fun resume(
        conversation: Conversation,
        binding: RustCodexRuntime.Binding?,
        params: JsonObject,
        cwd: String?,
        timeoutMs: Long = 5_000,
    ): Result<JsonElement> {
        suspend fun resumeNative(input: JsonObject): Result<JsonElement> =
            codex.client.rpc("thread/resume", input, timeoutMs = timeoutMs, binding = binding)

        val app = codex.application
        val workspace = teamWorkspace(conversation)?.takeIf { it.startsWith('/') }
        val effectiveCwd = cwd?.takeIf { it.isNotBlank() } ?: workspace
        val config = (params["config"] as? JsonObject).orEmpty()
        val teamKey = "mcp_servers.agclio_team"
        val alreadyRegistered = sessions.value.any { it.sessionId == conversation.id && !it.status.isTerminal }
        if (alreadyRegistered || binding == null || binding.sharedServerUrl != null || conversation.readOnly ||
            conversation.isCloud || conversation.paseo || conversation.acpProvider != null ||
            workspace == null || effectiveCwd == null || teamKey in config || !RustCodexRuntime.managesLocal(app) ||
            (AgentPreferences.hasChosenSync(app) && !runtime.hasEnabledMemberKind(AgentPreferences.enabledSync(app))) ||
            !resumingThreads.add(conversation.id)
        ) {
            return resumeNative(params)
        }

        try {
            if (sessions.value.any { it.sessionId == conversation.id && !it.status.isTerminal }) {
                return resumeNative(params)
            }
            val bound = TeamRuntimeBinding(binding.runtime, workspace, effectiveCwd, AgentPersistentStorage.activeProfile(app)) {
                RustCodexRuntime.isActiveBinding(app, binding)
            }
            val enrollment = runtime.enroll(binding.session)
                ?: return resumeNative(params)
            var registered = false
            try {
                val teamConfig = buildJsonObject {
                    put("url", enrollment.endpoint.url)
                    put("http_headers", buildJsonObject {
                        enrollment.endpoint.headers.forEach { (name, value) -> put(name, value) }
                    })
                }
                val response = resumeNative(JsonObject(params + ("config" to JsonObject(config + (teamKey to teamConfig)))))
                response.onFailure { if (it is CancellationException) throw it }
                val id = response.getOrNull().obj().o("thread").str("id") ?: return response
                val queue = codex.client.rpc("thread/queue/list", buildJsonObject { put("threadId", id) }, binding = binding)
                queue.onFailure { if (it is CancellationException) throw it }
                if (queue.isSuccess) {
                    try {
                        runtime.registerRoot(id, AgentKind.CODEX, conversation.modelId, conversation.title,
                            enrollment, bound, canDispatch = { canDispatch(id) }) { message, mode ->
                            deliver(id, binding, message, mode)
                        }
                        registered = true
                    } catch (_: IllegalStateException) {
                        // Already registered concurrently or runtime changed during resume.
                    }
                }
                return response
            } finally {
                if (!registered) withContext(NonCancellable) { runtime.revoke(enrollment) }
            }
        } finally {
            resumingThreads.remove(conversation.id)
        }
    }

    private fun canDispatch(id: String): Boolean {
        val permission = codex.effectivePermission.value?.takeIf { it.threadId == id } ?: return false
        return codex.currentCodexPlan(id) != true && codex.observedCodexPlan(id) != true &&
            codex.permissionMode.value !in setOf("read-only", ":read-only") &&
            codexTeamHasWriteScope(permission.sandboxType)
    }

    private suspend fun deliver(id: String, binding: RustCodexRuntime.Binding, text: String, mode: TeamDeliveryMode): Boolean =
        withContext(codex.worker) {
            deliverCodexTeamRoot(
                codex.application, codex.client, runtime, binding, id, text, codex.textInput(text), mode,
                isRunning = { codex.isStreaming.value && codex.currentConversation.value?.id == id },
                onFailure = { codex._toasts.tryEmit(codex.application.getString(R.string.chat_local_team_delivery_unconfirmed)) },
                onAccepted = { },
            )
        }
}

internal suspend fun deliverCodexTeamRoot(
    app: Application,
    client: CodexBridgeClient,
    runtime: NativeTeamRuntime,
    binding: RustCodexRuntime.Binding,
    id: String,
    text: String,
    input: JsonObject,
    mode: TeamDeliveryMode,
    isRunning: () -> Boolean,
    onFailure: suspend () -> Unit = {},
    onAccepted: suspend () -> Unit = {},
): Boolean {
    if (mode != TeamDeliveryMode.QUEUE || !RustCodexRuntime.isActiveBinding(app, binding)) return false
    val receiptId = UUID.nameUUIDFromBytes(("$id:$text").toByteArray()).toString()
    val queued = client.rpc("thread/queue/add", buildJsonObject {
        put("threadId", id)
        put("clientUserMessageId", "agclio-team-$receiptId")
        put("input", JsonArray(listOf(input)))
    }, binding = binding)
    if (queued.isFailure) {
        // An uncertain acknowledgement never falls back to another chat or resends input.
        onFailure()
        return false
    }
    if (!isRunning()) {
        val wakeConfirmed = RustCodexRuntime.isActiveBinding(app, binding) &&
            client.rpc("thread/queue/start", buildJsonObject { put("threadId", id) }, binding = binding).isSuccess
        runtime.setWakeUnconfirmed(id, !wakeConfirmed)
    }
    // An accepted result remains in this native queue, including when the wake was not confirmed.
    if (RustCodexRuntime.isActiveBinding(app, binding)) onAccepted()
    return true
}

internal fun codexTeamHasWriteScope(sandboxType: String?): Boolean =
    sandboxType == "workspaceWrite" || sandboxType == "dangerFullAccess"
