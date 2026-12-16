package ai.antigem.data.agent.opencode

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.EOFException
import java.net.SocketTimeoutException

class OpenCodePromptRetriesTest {
    @Test fun manualRetryRequiresDecisiveRejection() {
        listOf(400, 401, 403, 404, 405, 413, 415, 422).forEach {
            assertTrue(isDecisiveOpenCodePromptRejection(OpenCodePromptHttpError(it, "rejected")))
        }
        assertTrue(isDecisiveOpenCodePromptRejection(OpenCodeUnavailableException("disabled", disabled = true)))
    }
    @Test fun ambiguousTransportAndBridgeFailureDoNotPermitRetry() {
        listOf(408, 409, 429, 500, 502, 503, 504).forEach {
            assertFalse(isDecisiveOpenCodePromptRejection(OpenCodePromptHttpError(it, "unknown")))
        }
        assertFalse(isDecisiveOpenCodePromptRejection(EOFException()))
        assertFalse(isDecisiveOpenCodePromptRejection(SocketTimeoutException()))
        assertFalse(isDecisiveOpenCodePromptRejection(OpenCodeLocationChangedException("changed")))
    }
}
