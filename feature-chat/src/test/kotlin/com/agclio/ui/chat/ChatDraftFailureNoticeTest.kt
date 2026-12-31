package com.agclio.ui.chat

import com.agclio.core.resources.R
import org.junit.Assert.*
import org.junit.Test

class ChatDraftFailureNoticeTest {
    @Test fun rejectionPreservesItsActualReasonWithLocalizedHint() {
        val failure = describeDraftRecoveryFailure("The session runtime changed before dispatch")
        assertEquals(R.string.chat_send_reason_owner, failure?.hintResource)
        assertEquals("The session runtime changed before dispatch", failure?.detail)
    }

    @Test fun nativeErrorDetailIsRetainedButCredentialsAreRedacted() {
        val raw = "native request failed Authorization: Bearer abcdefghijklmnopqrstuvwxyz123456"
        val failure = describeDraftRecoveryFailure(raw)
        assertEquals(R.string.chat_send_reason_native, failure?.hintResource)
        assertTrue(failure?.detail.orEmpty().contains("native request failed"))
        assertFalse(failure?.detail.orEmpty().contains("abcdefghijklmnopqrstuvwxyz123456"))
    }

    @Test fun blankErrorUsesOnlyTheRestorationNotice() {
        assertNull(describeDraftRecoveryFailure("  "))
    }
}
