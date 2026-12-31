package com.agclio.data.history

import com.agclio.data.session.ProviderId
import com.agclio.data.session.SessionKey
import org.junit.Assert.*
import org.junit.Test

class HistoryMessageSearchReceiptTest {
    private val first = SessionKey("work", ProviderId.CODEX, "same")
    private val second = SessionKey("work", ProviderId.CLAUDE, "same")
    private val hit = UnifiedConversationStore.MessageSearchHit("native-message", "中文正文")
    private val row = UnifiedConversationStore.MessageSearchResult(first, true, false, hit)

    @Test fun exactReturnedPrefixIsTheOnlyAcceptedPageCursor() {
        assertTrue(UnifiedConversationStore.validSearchPage(listOf(first, second), listOf(row)))
        assertFalse(UnifiedConversationStore.validSearchPage(listOf(first, second), emptyList()))
        assertFalse(UnifiedConversationStore.validSearchPage(listOf(first, second), listOf(row.copy(key = second))))
        assertFalse(UnifiedConversationStore.validSearchPage(listOf(first, second), listOf(row.copy(key = first.copy(profile = "other")))))
        assertFalse(UnifiedConversationStore.validSearchPage(listOf(first, second), listOf(row, row)))
        assertFalse(UnifiedConversationStore.validSearchPage(listOf(first), listOf(row.copy(available = false))))
        assertFalse(UnifiedConversationStore.validSearchPage(listOf(first), listOf(row.copy(hit = hit.copy(messageId = "")))))
    }
}
