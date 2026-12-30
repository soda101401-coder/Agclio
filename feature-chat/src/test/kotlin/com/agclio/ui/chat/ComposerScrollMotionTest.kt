package com.agclio.ui.chat

import org.junit.Assert.*
import org.junit.Test

class ComposerScrollMotionTest {
    @Test fun automaticHistoryRestoreAndTailMovementDoNotCollapseComposer() {
        val motion = ComposerScrollMotion(100, 0, 80f, 36f)
        assertNull(motion.update(5, 0, true, true, false))
        assertNull(motion.update(90, 0, true, true, false))
        assertEquals(true, motion.update(100, 0, false, false, false))
    }

    @Test fun dragAndItsFlingKeepOriginalThresholdsWithoutLeakingIntoLaterProgrammaticScroll() {
        val motion = ComposerScrollMotion(100, 400, 80f, 36f)
        motion.onDragStarted()
        assertNull(motion.update(100, 350, true, true, true))
        // Fling continues the user's scroll after pointer release.
        assertEquals(false, motion.update(100, 300, true, true, false))
        assertEquals(true, motion.update(100, 340, true, true, false))
        motion.onScrollIdle()
        assertNull(motion.update(1, 0, true, true, false))
    }
}
