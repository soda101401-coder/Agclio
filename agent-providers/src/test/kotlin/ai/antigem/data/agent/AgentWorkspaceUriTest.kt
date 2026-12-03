package ai.antigem.data.agent

import org.junit.Assert.assertEquals
import org.junit.Test

class AgentWorkspaceUriTest {
    @Test
    fun preservesExistingUrisAndEmptyWorkspace() {
        assertEquals("", workspaceUri(""))
        assertEquals("", workspaceUri("  "))
        assertEquals("file:///work/project", workspaceUri("/work/project"))
        assertEquals("file:///work/project", workspaceUri("file:///work/project"))
    }
}
