package com.agclio.data.agent.team

import com.agclio.data.memory.AgentMemory
import com.agclio.data.memory.MemoryAutoExtractor
import com.agclio.data.memory.MemoryBridgeClient
import com.agclio.data.session.ProviderId
import com.agclio.data.session.SessionKey
import com.agclio.data.session.TeamDotMemoryDispatch
import com.agclio.domain.model.AgentKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Only the real private user input is recall/extraction material, never the generated room prompt. */
data class DotPersonalMemoryInput(val turnId: String, val userText: String)

internal class DotPersonalMemoryTurn(
    private val input: DotPersonalMemoryInput,
    private val kind: AgentKind,
    private val binding: TeamRuntimeBinding,
) {
    private val storage = MemoryBridgeClient.storageScope()
    private val extraction = storage.takeIf { AgentMemory.enabled.value && AgentMemory.extractMode.value == "opencode" && AgentMemory.canWrite(kind) }
        ?.let(MemoryAutoExtractor::captureOpenCodeScope)?.takeIf {
        it.profile == binding.profile && it.runtimeId == binding.runtime.id
    }

    suspend fun recall(): String? {
        if (!binding.isLive() || !AgentMemory.enabled.value || !AgentMemory.canRecall(kind)) return null
        return try {
            withTimeoutOrNull(1_500L) {
                MemoryBridgeClient.recall(project = null, message = input.userText, scope = storage,
                    limit = AgentMemory.listLimit.value, namespace = MemoryBridgeClient.DOT_NAMESPACE)
            }?.trim()?.takeIf { it.isNotEmpty() && binding.isLive() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null // Optional recall cannot prevent a genuine user turn.
        }
    }

    suspend fun <T> dispatch(child: NativeTeamChild, send: suspend () -> T): T {
        val pinned = child.nativeOwner
        val scope = extraction
        val provider = pinned?.let { owner -> ProviderId.entries.firstOrNull { it.wire == owner.provider } }
        val config = if (AgentMemory.enabled.value && binding.isLive() && scope != null)
            MemoryAutoExtractor.rustIntent(scope, MemoryBridgeClient.DOT_NAMESPACE, kind) else null
        if (pinned == null || provider == null || config == null || pinned.profile != binding.profile ||
            pinned.runtimeId != binding.runtime.id || pinned.conversationId != child.id) return send()
        val key = SessionKey(pinned.profile, provider, pinned.conversationId)
        val intent = buildJsonObject {
            put("config", config)
            put("txn", input.turnId)
            put("userText", input.userText)
        }
        val context = TeamDotMemoryDispatch(key, intent) {
            AgentMemory.enabled.value && binding.isLive() && child.nativeOwner == pinned &&
                runCatching { scope?.requireCurrent(); scope != null }.getOrDefault(false)
        }
        return withContext(context) { send() }
    }
}
