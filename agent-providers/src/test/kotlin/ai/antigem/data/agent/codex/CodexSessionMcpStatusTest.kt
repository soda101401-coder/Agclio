package ai.antigem.data.agent.codex

import org.junit.Assert.assertEquals
import org.junit.Test

class CodexSessionMcpStatusTest {
    @Test fun onlyExplicitLiveStatesCountAsKnown() {
        assertEquals(
            CodexSessionMcpStatus(1, 1, 1, 4),
            summarizeMcpRuntimeStates(listOf("connected", "failed", "disabled", null, "", "starting", "unknown")),
        )
    }

    @Test fun reportedEmptyListHasNoEntries() {
        assertEquals(CodexSessionMcpStatus(0, 0, 0, 0), summarizeMcpRuntimeStates(emptyList()))
    }

    @Test fun summarizesServerListWithToolCounts() {
        val servers = listOf(
            CodexSessionMcpServer(name = "android-automation", runtimeStatus = "connected", toolCount = 18),
            CodexSessionMcpServer(name = "github-remote", runtimeStatus = "failed", toolCount = 0),
            CodexSessionMcpServer(name = "figma-dev", runtimeStatus = "disabled", toolCount = null),
        )
        assertEquals(
            CodexSessionMcpStatus(connected = 1, failed = 1, disabled = 1, unreported = 0, servers = servers),
            summarizeMcpRuntimeServers(servers),
        )
    }
}
