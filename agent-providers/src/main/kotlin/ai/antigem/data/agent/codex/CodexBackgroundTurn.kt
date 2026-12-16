package ai.antigem.data.agent.codex

import ai.antigem.data.agent.LiveBackgroundTurn
import ai.antigem.data.agent.opencode.o
import ai.antigem.data.agent.opencode.obj
import ai.antigem.data.agent.opencode.str
import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.RustCodexRuntime
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.merge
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

        suspend fun identity(): Pair<String, String>? {
            if (!sameTurn()) return null
            val account = client.rpc("account/read", buildJsonObject { put("refreshToken", false) },
                timeoutMs = 5_000, binding = binding).getOrNull().obj().o("account") ?: return null
            val type = account.str("type")?.takeIf { it.isNotBlank() } ?: return null
            val key = (account.str("accountId") ?: account.str("email"))?.takeIf { it.isNotBlank() } ?: return null
            val thread = try {
                client.readOnBinding(binding, "thread/read", buildJsonObject { put("threadId", id) }, 5_000)
                    .obj().o("thread")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return null
            }
            if (!sameTurn() || thread.str("id") != id || thread.o("status").str("type") != "active") return null
            val directory = thread.str("cwd")?.takeIf { it.isNotBlank() } ?: return null
            return "$type\u0000$key" to directory
        }

        val original = identity() ?: return@withContext null
        if (attachedId != id || wantedId != id || store.currentConversation.value?.id != id || !sameTurn())
            return@withContext null
        val fingerprint = MessageDigest.getInstance("SHA-256").digest(listOf(
            "codex-active-turn-v1", binding.bindingId, binding.generation.toString(), profile, runtimeId,
            conversation.sessionId, id, turnId, modelId, permissions.toString(), original.first, original.second,
        ).joinToString("\u0000").toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        LiveBackgroundTurn(fingerprint, isActive = { withContext(worker) { sameTurn() } }, requestStop = {
            withContext(worker) {
                if (identity() != original || !sameTurn()) false
                else client.rpc("turn/interrupt", buildJsonObject { put("threadId", id); put("turnId", turnId) },
                    timeoutMs = 5_000, binding = binding).isSuccess
            }
        }, changes = merge(runState, conversations, RustCodexRuntime.bindingRevision, permissionMode))
    }
