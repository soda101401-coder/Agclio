package ai.antigem.ui.components

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.text.TextRange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatComposerSwipeQuoteTest {
    private val encoded = "\n\n> selected\n> another line\n\n"

    @Test fun validatesOnlyTheExactInsertedSpan() {
        val quote = ChatComposerSwipeQuote(4, encoded, "selected")
        assertTrue(quote.matches("prev" + encoded))
        assertTrue(quote.matches("prev" + encoded + "later"))
        assertFalse(quote.matches("new prev" + encoded))
        assertFalse(quote.matches("prev" + encoded.replace("selected", "edited")))
        assertFalse(quote.matches("different session"))
    }

    @Test fun clearKeepsEditsBeforeAndAfterTheQuoteAndDoesNotJoinWords() {
        val quote = ChatComposerSwipeQuote(4, encoded, "selected")
        val text = "prev" + encoded + "later"
        val state = TextFieldState(text, TextRange(text.length))
        quote.clear(state)
        assertEquals("prev\nlater", state.text.toString())
        assertEquals(TextRange(state.text.length), state.selection)
    }

    @Test fun clearCannotRemoveAnEditedOrShiftedSpan() {
        val quote = ChatComposerSwipeQuote(4, encoded, "selected")
        val text = "new prev" + encoded + "later"
        val state = TextFieldState(text)
        quote.clear(state)
        assertEquals(text, state.text.toString())
    }

    @Test fun justAQuoteKeepsTheEditorPlaceholderAndCanBeCleared() {
        val insertion = "> selected\n\n"
        val quote = ChatComposerSwipeQuote(0, insertion, "selected")
        assertTrue(quote.hasNoVisibleText(insertion))
        assertFalse(quote.hasNoVisibleText(insertion + "waiting"))
        assertEquals("", quote.visibleSeparator(insertion + "waiting"))
        val state = TextFieldState(insertion)
        quote.clear(state)
        assertEquals("", state.text.toString())
    }

    @Test fun latestSwipeDoesNotDeleteOrHideThePreviousQuote() {
        val first = "> first\n\n"
        val before = first.trimEnd()
        val quote = ChatComposerSwipeQuote(before.length, encoded, "selected")
        val state = TextFieldState(before + encoded)
        quote.clear(state)
        assertEquals(before, state.text.toString())
    }

    @Test fun keyboardFocusIsRequestedOncePerGesture() {
        val quote = ChatComposerSwipeQuote(0, encoded, "selected")
        assertTrue(quote.consumeFocusRequest())
        assertFalse(quote.consumeFocusRequest())
    }

    @Test fun updateSnippetReplacesOnlyQuotedSpanAndTracksOriginal() {
        val quote = ChatComposerSwipeQuote(4, encoded, "selected\nanother line")
        val text = "prev" + encoded + "reply"
        val state = TextFieldState(text, TextRange(text.length))
        val updated = quote.updateSnippet(state, "trimmed quote")
        assertTrue(updated != null)
        assertEquals("prev\n\n> trimmed quote\n\nreply", state.text.toString())
        assertTrue(updated!!.matches(state.text))
        assertTrue(updated.isModified)
        assertEquals("selected\nanother line", updated.originalSnippet)
        val restored = updated.updateSnippet(state, updated.originalSnippet)
        assertTrue(restored != null)
        assertEquals(text, state.text.toString())
        assertFalse(restored!!.isModified)
    }
}
