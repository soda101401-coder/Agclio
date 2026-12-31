package com.agclio.ui.chat

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Stable
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

/**
 * Dock geometry is observed by layout, not composition. The inset source is the same one
 * that pads the composer, so the timeline does not wait for an IME-sized measured dock to
 * write its height back on each keyboard animation frame.
 */
@Stable
internal class ChatDockPadding(
    private val bottom: () -> Dp,
    private val top: Dp = 0.dp,
    private val horizontal: Dp = 0.dp,
) : PaddingValues {
    override fun calculateBottomPadding(): Dp = bottom()
    override fun calculateTopPadding(): Dp = top
    override fun calculateLeftPadding(layoutDirection: LayoutDirection): Dp = horizontal
    override fun calculateRightPadding(layoutDirection: LayoutDirection): Dp = horizontal
}

internal fun PaddingValues.withChatOffsets(
    horizontal: Dp = 0.dp,
    top: Dp = 0.dp,
    bottom: Dp = 0.dp,
): ChatDockPadding = ChatDockPadding(
    bottom = { calculateBottomPadding() + bottom },
    top = top,
    horizontal = horizontal,
)

/** Keep the expanded content reserve while collapsed, without retaining an old keyboard height. */
internal fun chatDockBottomPx(
    composerContentHeightPx: Int,
    expandedContentHeightPx: Int,
    capsuleVisible: Boolean,
    unconsumedBottomInsetPx: Int,
): Int {
    val content = if (capsuleVisible) composerContentHeightPx
        else maxOf(expandedContentHeightPx, composerContentHeightPx)
    return content + unconsumedBottomInsetPx
}
