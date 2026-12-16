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
}
