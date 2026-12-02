package ai.antigem.ui.chat

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RecentConversationGestureTest {
    private val viewport = Rect(20f, 100f, 300f, 244f)

    @Test
    fun rowsFollowFingerAndScrollPosition() {
        assertEquals(0, recentRowAt(Offset(40f, 100f), viewport, 0, 48f, 20))
        assertEquals(1, recentRowAt(Offset(40f, 149f), viewport, 0, 48f, 20))
        assertEquals(4, recentRowAt(Offset(40f, 149f), viewport, 144, 48f, 20))
    }

    @Test
    fun releaseOutsideOrWithoutAVisibleRowDoesNotSelect() {
        assertNull(recentRowAt(Offset(10f, 149f), viewport, 0, 48f, 20))
        assertNull(recentRowAt(Offset(40f, 244f), viewport, 0, 48f, 20))
        assertNull(recentRowAt(Offset(40f, 200f), viewport, 0, 48f, 2))
        assertNull(recentRowAt(null, viewport, 0, 48f, 20))
    }
}
