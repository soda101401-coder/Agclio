package com.agclio.ui.chat

/**
 * Substitute a stable render key only while an explicit client ID identifies one row.
 * A repeated ID is ambiguous: keep every row and use each native ID, never guess from text.
 */
internal fun withExactUserRenderIdentity(items: List<ChatFeedItem>): List<ChatFeedItem> =
    exactUserRenderIdentity(items, emptyList(), emptyList())

/** Session-local display projection: the raw feed already reuses immutable prefix rows.
 * Keep their transformed user rows as well, but recheck ID uniqueness over the complete
 * visible list every time so a duplicate or native correction cannot reuse an unsafe key.
 */
internal class UserRenderIdentityProjection {
    private var previousRaw: List<ChatFeedItem> = emptyList()
    private var previousRendered: List<ChatFeedItem> = emptyList()

    fun project(items: List<ChatFeedItem>): List<ChatFeedItem> {
        if (items === previousRaw) return previousRendered
        val rendered = exactUserRenderIdentity(items, previousRaw, previousRendered)
        previousRaw = items
        previousRendered = rendered
        return rendered
    }
}

private fun exactUserRenderIdentity(
    items: List<ChatFeedItem>,
    previousRaw: List<ChatFeedItem>,
    previousRendered: List<ChatFeedItem>,
): List<ChatFeedItem> {
    val counts = HashMap<String, Int>()
    for (item in items) {
        val id = (item as? ChatFeedItem.User)?.message?.renderClientId?.takeIf(String::isNotBlank) ?: continue
        counts[id] = (counts[id] ?: 0) + 1
    }
    if (counts.isEmpty()) return items
    return items.mapIndexed { index, item ->
        if (item is ChatFeedItem.User) {
            val key = item.message.renderClientId?.takeIf { counts[it] == 1 }
            if (key == item.stableClientKey) item
            else (previousRendered.getOrNull(index) as? ChatFeedItem.User)
                ?.takeIf { previousRaw.getOrNull(index) === item && it.stableClientKey == key }
                ?: item.copy(stableClientKey = key)
        } else item
    }
}
