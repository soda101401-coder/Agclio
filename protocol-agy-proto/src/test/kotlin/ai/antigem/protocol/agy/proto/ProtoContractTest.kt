package ai.antigem.protocol.agy.proto

import exa.language_server_pb.AskQuestionEntry
import org.junit.Assert.assertNotNull
import org.junit.Test

class ProtoContractTest {
    @Test
    fun wireGeneratedMessages_areAvailableInStandaloneModule() {
        val entry = AskQuestionEntry()
        assertNotNull(entry)
    }
}
