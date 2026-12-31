package com.agclio.ui.chat

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Stable
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

/**
 * Dock geometry is observed by layout, not composition. During IME animation the dock is
 * remeasured each frame; a new eager Dp/PaddingValues in Scaffold would invalidate the full
 * timeline and composer subtree every time.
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
