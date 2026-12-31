package com.agclio.ui.chat

import org.junit.Assert.*
import org.junit.Test

class DraftDictationAttemptTest {
    @Test fun stopAndSendWaitsForFinalTranscriptAndDispatchesOnce() {
        var draft = "已有"
        var sent = 0
        val attempt = DraftDictationAttempt({ true }, { draft }, { draft = it })
        attempt.partial("你好", false)
        attempt.sendWhenReady { sent++ }
        assertEquals(0, sent)
        attempt.partial("你好世界", true)
        attempt.finish(true)
        assertEquals("已有你好世界", draft)
        assertEquals(1, sent)
        attempt.finish(true)
        assertEquals(1, sent)
    }

    @Test fun roomSwitchAndUserEditCannotOverwriteOrSend() {
        var current = true
        var draft = "original"
        var sent = 0
        val attempt = DraftDictationAttempt({ current }, { draft }, { draft = it })
        attempt.partial("speech", false)
        attempt.sendWhenReady { sent++ }
        current = false
        draft = "another room"
        attempt.partial("late reply", true)
        attempt.cancel()
        attempt.finish(true)
        assertEquals("another room", draft)
        assertEquals(0, sent)
    }

    @Test fun cancelRestoresOnlyOwnedDraft() {
        var draft = "original"
        val attempt = DraftDictationAttempt({ true }, { draft }, { draft = it })
        attempt.partial("speech", false)
        attempt.cancel()
        assertEquals("original", draft)
        val second = DraftDictationAttempt({ true }, { draft }, { draft = it })
        second.partial("speech", false)
        draft = "user edit"
        second.cancel()
        assertEquals("user edit", draft)
    }

    @Test fun failedOrEmptyRecognitionNeverSendsExistingDraft() {
        var draft = "original"
        var sent = 0
        val attempt = DraftDictationAttempt({ true }, { draft }, { draft = it })
        attempt.sendWhenReady { sent++ }
        attempt.partial("", true)
        attempt.finish(true)
        assertEquals(0, sent)
        val failed = DraftDictationAttempt({ true }, { draft }, { draft = it })
        failed.partial("partial", false)
        failed.sendWhenReady { sent++ }
        failed.finish(false)
        assertEquals(0, sent)
    }
}
