package ai.antigem.data.agent.codex

import ai.antigem.data.local.RustCodexRuntime
import ai.antigem.domain.model.AgentKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext

class CodexVoiceTarget internal constructor(
    val client: CodexBridgeClient,
    val threadId: String,
    val binding: RustCodexRuntime.Binding,
)

suspend fun CodexSessionFacade.ensureThreadReadyForVoice(
    conversationId: String,
    onCreated: (String) -> Unit,
): Result<CodexVoiceTarget> = withContext(worker) {
    runCatching {
        val conversation = requireNotNull(store.currentConversation.value)
        check(conversation.id == conversationId && conversation.agent == AgentKind.CODEX &&
            !conversation.isCloud && !conversation.readOnly && !conversation.paseo && conversation.acpProvider == null
        ) { "Codex native realtime requires a writable local Codex chat." }
        fun originError(): String? = if (wantedId == conversationId && store.currentConversation.value == conversation) {
            null
        } else "The original voice conversation is no longer active."

        val binding = checkNotNull(client.captureLocalBinding(conversationId)) {
            "Codex native realtime requires a local Codex runtime."
        }
        check(originError() == null) { "The original voice conversation is no longer active." }
        val threadId = if (isCodexDraftId(conversationId)) {
            createThread(conversation, binding, ::originError, onCreated)
                ?: error("Unable to create a Codex voice session.")
        } else conversationId
        check(store.currentConversation.value?.id == threadId) {
            "The original voice conversation is no longer active."
        }
        CodexVoiceTarget(client, threadId, binding)
    }.onFailure { if (it is CancellationException) throw it }
}
