package com.agclio.ui.components

import androidx.compose.runtime.State
import androidx.compose.runtime.staticCompositionLocalOf

/** Only rich previews consume this projection; ordinary message rows never observe scroll state. */
data class ChatPreviewWindow(val prepare: Boolean, val mount: Boolean, val visible: Boolean = mount) {
    companion object { val Unrestricted = ChatPreviewWindow(true, true) }
}

val LocalChatPreviewWindow = staticCompositionLocalOf<State<ChatPreviewWindow>?> { null }

/** At most one adjacent lazy item on either side receives light preparation. */
fun previewWindow(index: Int, first: Int?, last: Int?, visible: Set<Int>, scrolling: Boolean): ChatPreviewWindow {
    val inView = index in visible
    if (first == null || last == null || scrolling) return ChatPreviewWindow(false, false, inView)
    return ChatPreviewWindow(index in (first - 1)..(last + 1), inView, inView)
}
