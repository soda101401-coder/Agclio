package ai.antigem.ui.chat

import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageDeliveryFeedback
import ai.antigem.domain.model.MessageRole

/** Match exact user IDs in the same conversation, never equal prompt text. */
internal fun mergeLocalDeliveryMessages(
    canonical: List<ChatMessage>,
    localMessages: List<ChatMessage>,
    onEcho: (String) -> Unit = {},
): List<ChatMessage> {
    if (localMessages.isEmpty()) return canonical
    val expected = HashMap<String, MutableSet<String>>()
    for (row in localMessages) {
        expected.getOrPut(row.conversationId) { hashSetOf() }.apply {
            add(row.id)
            row.renderClientId?.let { add(it) }
        }
    }
    val matches = HashMap<Pair<String, String>, Int>()
    canonical.forEachIndexed { i, row ->
        val ids = expected[row.conversationId]
        if (row.role == MessageRole.USER && ids != null) {
            fun index(id: String) {
                if (id !in ids) return
                val key = row.conversationId to id
                if (matches.putIfAbsent(key, i) != null) matches[key] = -1
            }
            index(row.id)
            row.renderClientId?.takeUnless { it == row.id }?.let(::index)
        }
    }
    var adjusted: MutableList<ChatMessage>? = null
    val pending = ArrayList<ChatMessage>()
    val staged = HashSet<Pair<String, String>>()
    for (local in localMessages.sortedBy { it.createdAt }) {
        val key = local.renderClientId ?: local.id
        val scopedKey = local.conversationId to key
        val at = matches[scopedKey] ?: matches[local.conversationId to local.id]
        if (at == null) {
            if (local.deliveryFeedback != MessageDeliveryFeedback.Echoed && staged.add(scopedKey)) pending.add(local)
            continue
        }
        if (at >= 0 && local.deliveryFeedback != MessageDeliveryFeedback.Echoed) onEcho(local.id)
        if (at >= 0 && local.renderClientId != null && canonical[at].renderClientId == null) {
            // The canonical row keeps its own action ID and content; only the render key
            // is held steady through pending -> native, even when native uses its own ID.
            val rows = adjusted ?: canonical.toMutableList().also { adjusted = it }
            rows[at] = rows[at].copy(renderClientId = key)
        }
    }
    if (pending.isEmpty()) return adjusted ?: canonical
    return (adjusted ?: canonical.toMutableList()).apply {
        for (local in pending) add(indexOfLast { it.createdAt <= local.createdAt } + 1, local)
    }
}
