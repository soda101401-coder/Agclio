package ai.antigem.data.agent.acp

import ai.antigem.data.local.RuntimeLibc
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AcpAgentInstallerTest {

    @Test
    fun isManagedInstallPathAcceptsSharedAndLegacyAndRejectsTraversal() {
        assertTrue(AcpAgentInstaller.isManagedInstallPath("/opt/agclio/agent-data/acp-tools/goose"))
        assertTrue(AcpAgentInstaller.isManagedInstallPath("/data/user/0/ai.antigem/files/agent-data/acp-tools/goose"))
        assertTrue(AcpAgentInstaller.isManagedInstallPath("/root/.agclio/acp/goose"))

        assertFalse(AcpAgentInstaller.isManagedInstallPath("/opt/agclio/agent-data/acp-tools"))
        assertFalse(AcpAgentInstaller.isManagedInstallPath("/opt/agclio/agent-data/acp-tools/../profiles"))
        assertFalse(AcpAgentInstaller.isManagedInstallPath("/root/.agclio/acp"))
        assertFalse(AcpAgentInstaller.isManagedInstallPath("/root"))
        assertFalse(AcpAgentInstaller.isManagedInstallPath("relative/agent-data/acp-tools/goose"))
    }
}
