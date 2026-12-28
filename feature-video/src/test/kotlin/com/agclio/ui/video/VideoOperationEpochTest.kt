package com.agclio.ui.video

import org.junit.Assert.*
import org.junit.Test

class VideoOperationEpochTest {
    @Test fun lateRefreshCannotPublishAfterNewSourceIntent() {
        val epoch = VideoOperationEpoch()
        val sourceA = epoch.advance()
        val refreshA = epoch.current
        val sourceB = epoch.advance()
        assertFalse(epoch.isCurrent(sourceA))
        assertFalse(epoch.isCurrent(refreshA))
        assertTrue(epoch.isCurrent(sourceB))
    }
}
