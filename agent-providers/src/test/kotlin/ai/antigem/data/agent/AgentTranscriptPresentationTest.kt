package ai.antigem.data.agent

import org.junit.Assert.assertEquals
import org.junit.Test

class AgentTranscriptPresentationTest {
    @Test
    fun preservesNativeIdPrefixesAndSanitizesMarkerCharacters() {
        assertEquals("a_b-c_1", safeTranscriptId("a:b-c.1"))
    }
}
