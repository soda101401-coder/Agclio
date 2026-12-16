package ai.antigem.data.agent.codex

import ai.antigem.data.agent.LiveBackgroundTurn
import ai.antigem.data.agent.BackgroundChatTurn
import ai.antigem.data.agent.BackgroundReadback
import ai.antigem.data.agent.BackgroundTurnPhase
import ai.antigem.data.agent.opencode.a
import ai.antigem.data.agent.opencode.o
import ai.antigem.data.agent.opencode.obj
import ai.antigem.data.agent.opencode.str
import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.RustCodexRuntime
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.merge
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Observe or interrupt one already-running native turn. Never start or rediscover a host. */
suspend fun CodexChatBackend.captureBackgroundTurn(conversation: Conversation, modelId: String): LiveBackgroundTurn? =
    withContext(worker) {
        val id = conversation.id
        if (conversation.agent != AgentKind.CODEX || conversation.acpProvider != null || conversation.paseo ||
            conversation.readOnly || conversation.isCloud || id.startsWith("codex-new-") ||
            attachedId != id || wantedId != id || id !in created || store.currentConversation.value?.id != id ||
            AuthPreferences.isRemoteEndpoint() || AuthPreferences.currentRemoteMode
        ) return@withContext null
        val runtimeId = client.runtimeIdForThread(id) ?: return@withContext null
        val binding = RustCodexRuntime.existingBinding(application, runtimeId) ?: return@withContext null
        val turnId = transcript.activeTurnId ?: return@withContext null
        if (modelId.isBlank() || transcript.turns[turnId]?.model != modelId) return@withContext null
        val profile = AgentPersistentStorage.activeProfile(application)
        val permissions = permissionMode.value
        val directorySetting = directoryPreferences.getString("cwd:$id", null)
        val workspaceSetting = directoryPreferences.getString("workspace:$id", null)

        fun sameTurn(): Boolean {
            val observed = if (attachedId == id) transcript else shadows[id]
            return !AuthPreferences.isRemoteEndpoint() && !AuthPreferences.currentRemoteMode &&
                AgentPersistentStorage.activeProfile(application) == profile && permissionMode.value == permissions &&
                client.runtimeIdForThread(id) == runtimeId &&
                directoryPreferences.getString("cwd:$id", null) == directorySetting &&
                directoryPreferences.getString("workspace:$id", null) == workspaceSetting &&
                RustCodexRuntime.isActiveBinding(application, binding) &&
                observed != null && observed.activeTurnId == turnId && observed.turns[turnId]?.model == modelId
        }

        suspend fun identity(): BackgroundNativeScope? {
            if (!sameTurn()) return null
            val scope = readBackgroundScope(id, binding) ?: return null
            return scope.takeIf { sameTurn() && it.status.str("type") == "active" }
        }

        val original = identity() ?: return@withContext null
        if (attachedId != id || wantedId != id || store.currentConversation.value?.id != id || !sameTurn())
            return@withContext null
        val fingerprint = BackgroundChatTurn.fingerprint(
            "codex-active-turn-v1", binding.bindingId, binding.generation.toString(), profile, runtimeId,
            conversation.sessionId, id, turnId, modelId, permissions, original.account, original.directory,
        )
        val readback = backgroundStableScope(binding, id, original)
            ?.let { BackgroundReadback(it, backgroundTurnKey(id, turnId)) }
        if (!sameTurn() || attachedId != id || wantedId != id) return@withContext null
        LiveBackgroundTurn(fingerprint, isActive = { withContext(worker) { sameTurn() } }, requestStop = {
            withContext(worker) {
                val observed = identity()
                if (observed?.account != original.account || observed.directory != original.directory ||
                    observed.provider != original.provider || !sameTurn()) false
                else client.rpc("turn/interrupt", buildJsonObject { put("threadId", id); put("turnId", turnId) },
                    timeoutMs = 5_000, binding = binding).isSuccess
            }
        }, changes = merge(runState, conversations, RustCodexRuntime.bindingRevision, permissionMode),
            readback = readback,
            terminalEvidence = {
                withContext(worker) {
                    // Never infer completion simply from disappearance, or use a newer turn.
                    val observed = if (attachedId == id) transcript else shadows[id]
                    if (!RustCodexRuntime.isActiveBinding(application, binding) ||
                        AgentPersistentStorage.activeProfile(application) != profile ||
                        client.runtimeIdForThread(id) != runtimeId) null
                    else codexTerminalPhase(observed?.turns?.get(turnId)?.status)
                }
            })
    }

private data class BackgroundNativeScope(
    val account: String,
    val directory: String,
    val provider: String?,
    val status: JsonObject?,
)

private suspend fun CodexChatBackend.readBackgroundScope(id: String, binding: RustCodexRuntime.Binding): BackgroundNativeScope? {
    return try {
        val account = client.readOnBinding(binding, "account/read", buildJsonObject { put("refreshToken", false) }, 4_000)
            .obj().o("account")
        val type = account.str("type")?.takeIf(String::isNotBlank) ?: return null
        val key = (account.str("accountId") ?: account.str("email"))?.takeIf(String::isNotBlank) ?: return null
        val thread = client.readOnBinding(binding, "thread/read", buildJsonObject {
            put("threadId", id); put("includeTurns", false)
        }, 4_000).obj().o("thread")
        if (thread.str("id") != id) return null
        val directory = thread.str("cwd")?.takeIf(String::isNotBlank) ?: return null
        BackgroundNativeScope(BackgroundChatTurn.fingerprint(type, key), directory,
            thread.str("modelProvider"), thread.o("status"))
    } catch (e: CancellationException) { throw e }
    catch (_: Exception) { null }
}

private fun CodexChatBackend.backgroundStableScope(binding: RustCodexRuntime.Binding, id: String,
    native: BackgroundNativeScope): String? {
    val project = BackgroundChatTurn.projectScope(application, binding.runtime, native.directory) ?: return null
    return BackgroundChatTurn.fingerprint("codex-readback-v1", id, project,
        AgentPersistentStorage.activeProfile(application), native.account, native.provider.orEmpty(),
        binding.componentVersion.orEmpty(), native.directory)
}

internal fun backgroundTurnKey(thread: String, turn: String) = BackgroundChatTurn.fingerprint(thread, turn)

internal fun codexTerminalPhase(status: String?) = when (status) {
    "completed" -> BackgroundTurnPhase.COMPLETED
    "interrupted" -> BackgroundTurnPhase.INTERRUPTED
    "failed" -> BackgroundTurnPhase.FAILED
    else -> null
}

internal fun codexBackgroundEvidence(thread: String, key: String, nativeStatus: JsonObject?, turns: JsonObject?): BackgroundTurnPhase? {
    val rows = turns.a("data").orEmpty().mapNotNull { it.obj() }
    val result = rows.singleOrNull { item ->
        item.str("id")?.let { backgroundTurnKey(thread, it) } == key
    } ?: return null
    val status = result.str("status")
    codexTerminalPhase(status)?.let { return it }
    if (status != "inProgress" || nativeStatus.str("type") != "active" ||
        rows.firstOrNull() !== result || rows.count { it.str("status") == "inProgress" } != 1) return null
    return if (nativeStatus.a("activeFlags").orEmpty().any {
        (it as? JsonPrimitive)?.content in setOf("waitingOnApproval", "waitingOnUserInput")
    }) BackgroundTurnPhase.NATIVE_WAITING else BackgroundTurnPhase.NATIVE_RUNNING
}

/** Original-chat readback only. Looking up an outcome does not load/resume/send or revive a lease. */
suspend fun CodexChatBackend.readBackgroundTurn(conversation: Conversation, expected: BackgroundReadback): BackgroundTurnPhase? =
    withContext(worker) {
        val id = conversation.id
        fun focused() = !AuthPreferences.currentRemoteMode && !AuthPreferences.isRemoteEndpoint() &&
            conversation.agent == AgentKind.CODEX && !conversation.isCloud && !conversation.readOnly &&
            !conversation.paseo && conversation.acpProvider == null &&
            wantedId == id && store.currentConversation.value?.id == id
        if (!focused()) return@withContext null
        val runtime = client.runtimeIdForThread(id) ?: return@withContext null
        val binding = RustCodexRuntime.existingBinding(application, runtime) ?: return@withContext null
        val native = readBackgroundScope(id, binding) ?: return@withContext null
        if (!focused() || backgroundStableScope(binding, id, native) != expected.stableScope) return@withContext null
        val turns = try {
            client.readOnBinding(binding, "thread/turns/list", buildJsonObject {
                put("threadId", id); put("limit", 20); put("sortDirection", "desc"); put("itemsView", "notLoaded")
            }, 4_000).obj()
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { return@withContext null }
        // Recheck native account/directory before exposing a delayed response after a provider switch.
        val after = readBackgroundScope(id, binding) ?: return@withContext null
        if (!focused() || client.runtimeIdForThread(id) != runtime || !RustCodexRuntime.isActiveBinding(application, binding) ||
            backgroundStableScope(binding, id, after) != expected.stableScope) return@withContext null
        codexBackgroundEvidence(id, expected.turn, after.status, turns)
    }
