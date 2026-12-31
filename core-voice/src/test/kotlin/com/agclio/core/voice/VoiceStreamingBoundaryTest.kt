package com.agclio.core.voice

import org.junit.Assert.assertEquals
import org.junit.Test

class VoiceStreamingBoundaryTest {
    @Test fun confirmedNativeItemPlaysEvenWithoutTrailingSecondSentence() {
        val first = "我正在检查。"
        assertEquals(emptyList<String>(), SpeakableTextFilter.readyStreamingChunks(first, true, false))
        assertEquals(listOf(first), SpeakableTextFilter.readyStreamingChunks(first, true, true))
        val all = SpeakableTextFilter.readyStreamingChunks("$first\n已完成。", false, true)
        assertEquals(listOf("已完成。"), all.drop(1)) // terminal only enqueues unread tail
    }

    @Test fun unsealedNumberAndUnfinishedClauseRemainHeld() {
        assertEquals(emptyList<String>(), SpeakableTextFilter.readyStreamingChunks("Working on version 2.", true, false))
        assertEquals(listOf("已确认。"), SpeakableTextFilter.readyStreamingChunks("已确认。正在检查", true, false))
        assertEquals(listOf("已确认。", "正在检查"), SpeakableTextFilter.readyStreamingChunks("已确认。正在检查", false, false))
    }
}
