package ai.antigem.ui.chat

/**
 * Substitute a stable render key only while an explicit client ID identifies one row.
 * A repeated ID is ambiguous: keep every row and use each native ID, never guess from text.
 */
internal fun withExactUserRenderIdentity(items: List<ChatFeedItem>): List<ChatFeedItem> {
    val counts = HashMap<String, Int>()
    for (item in items) {
        val id = (item as? ChatFeedItem.User)?.message?.renderClientId?.takeIf(String::isNotBlank) ?: continue
        counts[id] = (counts[id] ?: 0) + 1
    }
    if (counts.isEmpty()) return items
    return items.map { item ->
        if (item is ChatFeedItem.User) {
            val key = item.message.renderClientId?.takeIf { counts[it] == 1 }
            if (key != item.stableClientKey) item.copy(stableClientKey = key) else item
        } else item
    }
}
