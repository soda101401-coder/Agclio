package com.agclio.data.session

import kotlinx.serialization.Serializable

/** Presentation-only cursor. Canonical reads never acquire this marker. */
@Serializable
data class HistoryWindow(val beforeCount: Int, val firstMessageId: String)

@Serializable
data class HistoryPage(
    val key: SessionKey,
    val bridgeEpoch: Long,
    val revision: Long,
    val beforeMessageId: String,
    val beforeCount: Int,
    val messages: List<SessionMessage>,
)

internal fun SessionSnapshot.prependHistory(page: HistoryPage): SessionSnapshot? {
    val cursor = historyWindow ?: return null
    if (page.key != key || page.bridgeEpoch != bridgeEpoch || page.revision != revision ||
        page.beforeMessageId != cursor.firstMessageId || messages.firstOrNull()?.id != cursor.firstMessageId ||
        page.beforeCount < 0 || page.messages.isEmpty() ||
        cursor.beforeCount - page.beforeCount != page.messages.size) return null
    val ids = messages.mapTo(hashSetOf()) { it.id }
    if (!page.messages.all { ids.add(it.id) }) return null
    return copy(
        messages = page.messages + messages,
        historyWindow = if (page.beforeCount == 0) null else HistoryWindow(page.beforeCount, page.messages.first().id),
        observedReply = observedReply?.let { it.copy(firstMessage = it.firstMessage + page.messages.size) },
    )
}

internal fun SessionDelta.isHistoryWindowSafeDelta(): Boolean =
    this is SessionDelta.UsageUpdated || this is SessionDelta.ContextUpdated ||
        this is SessionDelta.ConfigUpdated || this is SessionDelta.SlashCommandsUpdated
