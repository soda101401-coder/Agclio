package ai.antigem.ui.chat

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatHistoryNavigationBarTest {
    @Test fun transfersContrastOnlyWhileDrawerCoversNavigationCenter() {
        assertFalse(historyDrawerCoversNavigationCenter(1080, 1080, -1080f))
        assertFalse(historyDrawerCoversNavigationCenter(1080, 1080, -600f))
        assertTrue(historyDrawerCoversNavigationCenter(1080, 1080, -480f))
        assertTrue(historyDrawerCoversNavigationCenter(1080, 1080, 0f))
        assertFalse(historyDrawerCoversNavigationCenter(1080, 1080, -700f))
    }

    @Test fun ignoresNarrowDrawersAndUnmeasuredOrInvalidPositions() {
        assertFalse(historyDrawerCoversNavigationCenter(2560, 1000, 0f))
        assertFalse(historyDrawerCoversNavigationCenter(1080, 0, 0f))
        assertFalse(historyDrawerCoversNavigationCenter(0, 1080, 0f))
        assertFalse(historyDrawerCoversNavigationCenter(1080, 1080, Float.NaN))
        assertFalse(historyDrawerCoversNavigationCenter(1080, 1080, Float.POSITIVE_INFINITY))
    }
}
