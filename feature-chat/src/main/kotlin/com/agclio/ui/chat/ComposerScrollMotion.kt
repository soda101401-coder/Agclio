package com.agclio.ui.chat

/** The composer responds to a user's drag/fling, not to restored history or layout-time tail requests. */
internal class ComposerScrollMotion(
    private var previousIndex: Int,
    private var previousOffset: Int,
    private val hideThreshold: Float,
    private val showThreshold: Float,
) {
    private var gesture = false
    private var up = 0f
    private var down = 0f

    fun onDragStarted() {
        gesture = true
        up = 0f
        down = 0f
    }

    fun onScrollIdle() {
        gesture = false
        up = 0f
        down = 0f
    }

    fun update(index: Int, offset: Int, canScrollForward: Boolean, scrolling: Boolean, dragging: Boolean): Boolean? {
        val result = when {
            !canScrollForward -> {
                up = 0f
                down = 0f
                if (!dragging) true else null
            }
            !gesture || !scrolling -> {
                up = 0f
                down = 0f
                null
            }
            index < previousIndex || index == previousIndex && offset < previousOffset -> {
                up += if (index < previousIndex) hideThreshold else (previousOffset - offset).toFloat()
                down = 0f
                if (up >= hideThreshold) false else null
            }
            index > previousIndex || index == previousIndex && offset > previousOffset -> {
                down += if (index > previousIndex) showThreshold else (offset - previousOffset).toFloat()
                up = 0f
                if (down >= showThreshold) true else null
            }
            else -> null
        }
        previousIndex = index
        previousOffset = offset
        return result
    }
}
