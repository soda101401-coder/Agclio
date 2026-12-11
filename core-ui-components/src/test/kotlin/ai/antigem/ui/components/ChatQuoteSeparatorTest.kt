package ai.antigem.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChatQuoteSeparatorTest {
    @Test
    fun keepsOneVisibleTypingLineAfterQuote() {
        val draft = "现有草稿\n\n> 第一行\n> 第二行\n\n"
        val index = requireNotNull(compactQuoteSeparatorIndex(draft))
        assertEquals("现有草稿\n\n> 第一行\n> 第二行\n", draft.removeRange(index, index + 1))
    }

    @Test
    fun preservesOrdinaryWhitespaceAndTheSeparatorBeforeAReply() {
        for (draft in listOf("普通正文\n\n", "> 引用\n", "> 引用\n\n\n", "> 引用\n\n回复", "比较 x > y\n\n")) {
            assertNull(draft, compactQuoteSeparatorIndex(draft))
        }
    }
}
