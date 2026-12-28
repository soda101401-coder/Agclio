package com.agclio.ui.video

/** Rejects stale async completions, even when their coroutine was already in flight. */
internal class VideoOperationEpoch {
    var current: Long = 0L
        private set
    fun advance(): Long = ++current
    fun isCurrent(revision: Long): Boolean = revision == current
}

