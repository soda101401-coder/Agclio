package com.agclio.ui.components

import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.unit.Dp

/** Measured composer surface width, provided to the chat's modal model picker. */
val LocalChatComposerWidth = compositionLocalOf<Dp?> { null }

// Keep the Markdown paragraph boundary in the draft while showing just one
// empty typing line after a quote. Ordinary text and intentional extra lines are unchanged.
internal fun compactQuoteSeparatorIndex(text: CharSequence): Int? {
    if (text.length < 4 || !text.endsWith("\n\n")) return null
    val quoteEnd = text.length - 2
    val quoteStart = text.lastIndexOf('\n', quoteEnd - 1) + 1
    if (quoteStart + 1 >= quoteEnd || text[quoteStart] != '>' || text[quoteStart + 1] != ' ') return null
    return quoteEnd
}
