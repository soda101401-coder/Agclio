package com.agclio.data.agent.team

import com.agclio.data.memory.AgentMemory
import com.agclio.data.memory.MemoryAutoExtractor
import com.agclio.data.memory.MemoryBridgeClient
import com.agclio.data.local.RustPublicServices
import com.agclio.data.session.ProviderId
import com.agclio.data.session.SessionKey
import com.agclio.data.session.TeamDotMemoryDispatch
import com.agclio.domain.model.AgentKind
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

enum class DotMemoryDomain(val namespace: String) {
    CHAT(MemoryBridgeClient.DOT_NAMESPACE),
    WORK(MemoryBridgeClient.DEFAULT_NAMESPACE),
}

/** Only the actual user's input is recall/extraction material, never a generated room prompt. */
data class DotPersonalMemoryInput(
    val turnId: String,
    val userText: String,
    val roomId: String,
    val domain: DotMemoryDomain,
)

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

    suspend fun <T> dispatch(child: NativeTeamChild, send: suspend () -> T): T {
        val pinned = child.nativeOwner ?: return send()
        val provider = ProviderId.entries.firstOrNull { it.wire == pinned.provider } ?: return send()
        fun ownsContext() = runCatching {
            AgentMemory.enabled.value && binding.isLive() &&
                child.nativeOwner == pinned && RustPublicServices.isPersistenceScopeCurrent(storage)
        }.getOrDefault(false)
        if (pinned.profile != binding.profile || pinned.runtimeId != binding.runtime.id ||
            pinned.conversationId != child.id || !ownsContext()) return send()

        // Only policy and the genuine user's text cross this existing dispatch.
        // Rust retrieves and deduplicates the content at the native admission point.
        val recall = AgentMemory.nativeRecallIntent(kind, storage, input.domain.namespace,
            project = null, message = input.userText, append = false)
        val config = MemoryAutoExtractor.rustTurnIntent(binding.runtime.id, input.domain.namespace, kind, extraction)
        val writePrompt = config?.let { AgentMemory.writePrompt(kind, allowProjectScope = false) }
        if (recall == null && config == null) return send()
        val key = SessionKey(pinned.profile, provider, pinned.conversationId)
        val intent = buildJsonObject {
            config?.let { put("config", it) }
            writePrompt?.let { put("writePrompt", it) }
            recall?.let { put("recall", it) }
            put("runtimeId", binding.runtime.id)
            pinned.executionId?.let { put("executionId", it) }
            put("txn", input.turnId)
            put("roomId", input.roomId)
            put("namespace", input.domain.namespace)
            put("userText", input.userText)
        }
        val context = TeamDotMemoryDispatch(key, intent) {
            ownsContext() &&
                (recall == null || AgentMemory.canRecall(kind)) &&
                (config == null || AgentMemory.canWrite(kind))
        }
        return withContext(context) { send() }
    }
}
