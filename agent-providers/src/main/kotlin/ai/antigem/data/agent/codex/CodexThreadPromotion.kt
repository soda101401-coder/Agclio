package ai.antigem.data.agent.codex

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.FirstPromptHandoff
import kotlinx.coroutines.flow.update

/** A new chat got its thread id: the app's temporary id is replaced everywhere (on [worker]). */
internal fun CodexChatBackend.remap(tempId: String, threadId: String, firstPromptClientId: String? = null) {
    created.add(threadId)
    client.forgetDraftRuntime(tempId)
    val local = conversationCatalog.localRows.remove(tempId)
    if (attachedId == tempId) {
        attachedId = threadId
        transcript.threadId = threadId
    }
    if (wantedId == tempId) wantedId = threadId
    _planMode.value?.takeIf { it.thread == tempId }?.let { staged ->
        _planMode.compareAndSet(staged, CodexPlanChoice(threadId, sessionControlsKey(threadId)?.owner, staged.plan))
    }
    persistentRestore?.takeIf { it.conversationId == tempId }?.let {
        persistentRestore = it.copy(conversationId = threadId)
    }
    sessionPermissionChoices.remove(tempId)?.let {
        sessionPermissionChoices[threadId] = it.copy(scope = it.scope.copy(conversationId = threadId))
    }
    val cur = store.currentConversation.value
    val firstPrompt = firstPromptClientId?.let { FirstPromptHandoff(tempId, threadId, it) }
    store.currentConversation.update { current ->
        if (current?.id == tempId) current.copy(id = threadId, sessionId = threadId, firstPromptHandoff = firstPrompt)
        else current
    }
    if (firstPrompt != null && store.currentConversation.value?.firstPromptHandoff == firstPrompt) emitNow()
    conversationCatalog.localRows[threadId] = (local ?: cur ?: Conversation(id = threadId, agent = AgentKind.CODEX)).copy(id = threadId, sessionId = threadId)
    conversationCatalog.localRows[threadId]?.let { saveWorkingDirectory(it) }
    // thread/start only creates the thread. Delivery is confirmed by turn/start.
    ai.antigem.data.context.GlobalContext.forget(tempId)
    // files copied for the first message were kept under the temporary id
    ai.antigem.data.files.AttachedFiles.moveCopies(application, tempId, threadId)
    conversationCatalog.publish()
}
