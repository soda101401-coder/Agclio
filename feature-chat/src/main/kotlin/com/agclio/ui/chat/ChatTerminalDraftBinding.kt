package com.agclio.ui.chat

import com.termux.view.textselection.TerminalDraftSelection

/** A mounted developer editor offers a local draft action, not a model send. */
class ChatTerminalDraftBinding {
    private var editor: (() -> ((String) -> Boolean)?)? = null

    internal fun bind(capture: () -> ((String) -> Boolean)?): () -> Unit {
        editor = capture
        return { if (editor === capture) editor = null }
    }

    fun capture(): ((String) -> Boolean)? {
        val current = editor ?: return null
        val append = current() ?: return null
        return { text -> editor === current && append(text) }
    }
}

internal fun appendTerminalSelection(draft: String, selection: String): String? {
    if (selection.isBlank() || selection.length > TerminalDraftSelection.MAX_CHARACTERS) return null
    return if (draft.isEmpty()) selection else draft + "\n\n" + selection
}

/** The deliberate route into PTY changes this boundary, not the actual editor's owner. */
internal fun ScreenshotDraftTarget.forTerminalDraft(): ScreenshotDraftTarget =
    copy(destination = destination.copy(terminalBoundary = 0))
