package ai.antigem.ui.opencode

import org.junit.Assert.assertEquals
import org.junit.Test

class OpenCodePluginLoadStatusTest {
    @Test
    fun onlyAnActiveServerStateConfirmsLoading() {
        assertEquals(OpenCodePluginLoadStatus.LOADED, openCodePluginLoadStatus("active"))
        assertEquals(OpenCodePluginLoadStatus.FAILED, openCodePluginLoadStatus("failed"))
        for (state in listOf("configured", "pending", "disabled", "updating", "")) {
            assertEquals(state, OpenCodePluginLoadStatus.UNCONFIRMED, openCodePluginLoadStatus(state))
        }
    }
}
