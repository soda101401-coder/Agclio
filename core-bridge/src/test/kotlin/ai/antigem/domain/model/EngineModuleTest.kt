package ai.antigem.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineModuleTest {
    @Test
    fun quotaGroup_holdsWindowState() {
        val win = QuotaWindowUi(label = "5h", remaining = 0.488f, oneDecimal = true)
        val group = QuotaGroup(id = "claude", title = "Claude", fiveHour = win)
        assertEquals("claude", group.id)
        assertTrue(group.fiveHour != null)
        assertEquals(0.488f, group.fiveHour!!.remaining, 0.0001f)
    }
}
