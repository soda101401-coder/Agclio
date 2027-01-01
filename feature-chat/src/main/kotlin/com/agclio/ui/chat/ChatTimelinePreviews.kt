package com.agclio.ui.chat

import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.derivedStateOf
import com.agclio.ui.components.ChatPreviewWindow
import com.agclio.ui.components.previewWindow

private val hidden = ChatPreviewWindow(false, false)
private val keepVisible = ChatPreviewWindow(false, false, true)

/** A moving list only needs to keep already mounted, intersecting previews visible. */
internal fun scrollingPreviewWindow(
    index: Int,
    rows: List<LazyListItemInfo>,
    start: Int,
    end: Int,
): ChatPreviewWindow {
    for (i in rows.indices) {
        val row = rows[i]
        if (row.index == index && row.offset < end && row.offset + row.size > start) return keepVisible
    }
    return hidden
}

/** Only preview consumers read the derived state. Share preparation bounds after scrolling stops. */
internal class ChatTimelinePreviews(private val list: LazyListState, private val active: Boolean) {
    private val settled = derivedStateOf {
        val layout = list.layoutInfo
        ChatVisibleIndexWindow.from(layout.visibleItemsInfo, layout.viewportStartOffset,
            layout.viewportEndOffset)
    }

    fun item(index: Int) = derivedStateOf {
        if (!active) return@derivedStateOf hidden
        if (list.isScrollInProgress) {
            val layout = list.layoutInfo
            scrollingPreviewWindow(index, layout.visibleItemsInfo, layout.viewportStartOffset, layout.viewportEndOffset)
        } else {
            val window = settled.value
            previewWindow(index, window.minIndex, window.maxIndex, window.visible, scrolling = false)
        }
    }
}

internal data class ChatVisibleIndexWindow(
    val visible: Set<Int>,
    val minIndex: Int?,
    val maxIndex: Int?,
) {
    companion object {
        fun from(items: List<LazyListItemInfo>, viewportStart: Int, viewportEnd: Int): ChatVisibleIndexWindow {
            var minIndex = Int.MAX_VALUE
            var maxIndex = Int.MIN_VALUE
            val visible = buildSet(items.size) {
                items.forEach { item ->
                    if (item.offset < viewportEnd && item.offset + item.size > viewportStart) {
                        add(item.index)
                        if (item.index < minIndex) minIndex = item.index
                        if (item.index > maxIndex) maxIndex = item.index
                    }
                }
            }
            return ChatVisibleIndexWindow(visible, minIndex.takeUnless { visible.isEmpty() },
                maxIndex.takeUnless { visible.isEmpty() })
        }
    }
}
