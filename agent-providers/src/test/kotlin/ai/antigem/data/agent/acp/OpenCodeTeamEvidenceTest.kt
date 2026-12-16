package ai.antigem.data.agent.acp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenCodeTeamEvidenceTest {
    private val evidence = OpenCodeTeamEvidence("linux", "/project", "native-session", "provider/model", true, true)

    @Test fun existingSuccessfulTurnMustMatchOriginalProjectAndRuntime() {
        assertTrue(evidence.matches("linux", "/project"))
        assertFalse(evidence.matches("other-linux", "/project"))
        assertFalse(evidence.matches("linux", "/other"))
    }

    @Test fun installedOrInitializedIsNotProofThatTheWorkerCanReply() {
        assertFalse(evidence.copy(connected = false).matches("linux", "/project"))
        assertFalse(evidence.copy(completed = false).matches("linux", "/project"))
        assertFalse(evidence.copy(nativeSessionId = "").matches("linux", "/project"))
        assertFalse(evidence.copy(modelId = "").matches("linux", "/project"))
    }
}
