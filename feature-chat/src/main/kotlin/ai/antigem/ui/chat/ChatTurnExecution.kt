package ai.antigem.ui.chat

import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole

/**
 * Run on the existing feed worker, after display policy and plan ownership.
 * Only lift the disclosure explicitly keyed to this prompt. The folder gives
 * later runs their own keys after a request, error, summary or model boundary.
 * Keep those in situ, just like standalone steps in Detailed mode.
 */
internal fun inlineTurnFeed(
    items: List<ChatFeedItem>,
    messages: List<ChatMessage>,
    modelName: (String) -> String
): List<ChatFeedItem> {
    if (items.isEmpty()) return items
    val out = ArrayList<ChatFeedItem>(items.size)
    var cursor = 0
    var anchor = -1
    for (item in items) {
        if (item is ChatFeedItem.CompletedTools && anchor >= 0) {
            val header = out[anchor] as ChatFeedItem.TurnHeader
            if (item.firstBlockKey == "user_${header.promptId}" && header.group == null) {
                out[anchor] = header.copy(group = item)
                continue
            }
        }
        out.add(item)
        if (item !is ChatFeedItem.User || item.message.isSupplement) continue
        val prompt = item.message
        var model: String? = null
        var duration: Long? = null
        while (cursor < messages.size && messages[cursor].id != prompt.id) cursor++
        if (cursor < messages.size) cursor++
        while (cursor < messages.size) {
            val reply = messages[cursor]
            if (reply.role == MessageRole.USER && !reply.isSupplement) break
            if (reply.role == MessageRole.ASSISTANT && reply.conversationId == prompt.conversationId) {
                model = reply.modelId?.takeIf(String::isNotBlank)
                    ?: reply.turnUsage?.modelId?.takeIf(String::isNotBlank) ?: model
                if (!reply.isStreaming) duration = reply.replyDurationMs ?: duration
            }
            cursor++
        }
        anchor = out.size
        out.add(ChatFeedItem.TurnHeader(prompt.id, prompt.conversationId, model,
            model?.let { modelName(it).ifBlank { it } }, duration, null))
    }
    return out
}

/** The displayed feed may still be one emission behind the canonical transcript. */
internal fun ChatFeedItem.TurnHeader.matchingRun(
    currentPrompt: ChatMessage?,
    snapshot: AgentRunSnapshot?
): AgentRunSnapshot? = snapshot?.takeIf {
    it.conversationId == conversationId && currentPrompt?.id == promptId &&
        currentPrompt.conversationId == conversationId
}

internal fun AgentRunSnapshot.turnProgress(): String? {
    val total = totalSteps ?: return null
    return if (total > 0 && completedSteps in 0..total) "$completedSteps/$total" else null
}
