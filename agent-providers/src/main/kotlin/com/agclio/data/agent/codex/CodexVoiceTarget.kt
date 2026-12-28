package com.agclio.data.agent.codex

import com.agclio.data.local.AgentPersistentStorage
import com.agclio.data.local.RustCodexRuntime
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.session.nativeVoiceConversationMatches
import com.agclio.data.session.prepareCodexVoiceConversation
import com.agclio.domain.model.AgentKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext

class CodexVoiceTarget internal constructor(
    val client: CodexBridgeClient,
    val threadId: String,
    val binding: RustCodexRuntime.Binding,
    val isCurrent: () -> Boolean,
)

suspend fun CodexSessionFacade.ensureThreadReadyForVoice(
    conversationId: String,
    mayBind: (String) -> Boolean = { true },
    onCreated: (String) -> Unit,
): Result<CodexVoiceTarget> = withContext(worker) {
    runCatching {
        val conversation = requireNotNull(store.currentConversation.value)
        check(conversation.id == conversationId && conversation.agent == AgentKind.CODEX &&
            !conversation.isCloud && !conversation.readOnly && conversation.acpProvider == null &&
            !AuthPreferences.isRemoteEndpoint()
        ) { "Codex native realtime requires a writable local Codex chat." }
        val profile = AgentPersistentStorage.activeProfile(application)
        val draft = rustBackend.isDraft(conversationId)
        val knownRuntime = nativeRuntimeId(conversationId)
        fun focused(id: String, draftWorkspace: Boolean): Boolean =
            wantedId == id && nativeVoiceConversationMatches(conversation.copy(id = id),
                store.currentConversation.value, draftWorkspace) &&
                !AuthPreferences.isRemoteEndpoint() &&
                AgentPersistentStorage.activeProfile(application) == profile && mayBind(id)
        check(focused(conversationId, draft)) { "The original voice conversation is no longer active." }

        val binding = checkNotNull(client.captureLocalBinding(conversationId)) {
            "Codex native realtime requires a local Codex runtime."
        }
        fun bound(id: String): Boolean =
            binding.profile == profile && RustCodexRuntime.isActiveBinding(application, binding) &&
                nativeRuntimeId(id)?.let { it == binding.runtime.id } != false
        check(focused(conversationId, draft) && bound(conversationId) &&
            (knownRuntime == null || knownRuntime == binding.runtime.id)) {
            "The original voice conversation is no longer active."
        }
        // Native Rust session/create is the one draft owner. The legacy raw thread/start
        // helper cannot promote the Rust store or catalogue and must not be used here.
        val threadId = if (draft) {
            rustBackend.prepareCodexVoiceConversation(
                conversationId, binding.runtime.id,
                mayBind = { focused(conversationId, true) && bound(conversationId) },
                onCreated = { nativeId ->
                    client.rememberThreadBinding(nativeId, binding)
                    onCreated(nativeId)
                },
            )
        } else conversationId
        val current = { focused(threadId, false) && bound(threadId) }
        check(current()) { "The original voice conversation is no longer active." }
        CodexVoiceTarget(client, threadId, binding, current)
    }.onFailure { if (it is CancellationException) throw it }
}

/** Preserve native Codex audio, but bind to the Rust-prepared independent talk thread. */
suspend fun CodexSessionFacade.voiceWorkerTarget(
    owner: com.agclio.data.local.RuntimeBridgeHooks.PhoneFocusScope,
    mayUse: () -> Boolean,
): CodexVoiceTarget {
    val binding = RustCodexRuntime.existingBinding(application, owner.runtime)
        ?: RustCodexRuntime.withExistingBinding(application, owner.runtime) { it }
    fun current() = mayUse() && !AuthPreferences.isRemoteEndpoint() &&
        binding.profile == owner.profile && binding.runtime.id == owner.runtime &&
        binding.generation.toString() == owner.generation && RustCodexRuntime.isActiveBinding(application, binding)
    check(current()) { "Codex voice worker changed." }
    return CodexVoiceTarget(client, owner.thread, binding, ::current)
}
