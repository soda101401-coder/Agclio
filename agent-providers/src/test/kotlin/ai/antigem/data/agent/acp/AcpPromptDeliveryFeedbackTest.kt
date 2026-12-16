package ai.antigem.data.agent.acp

import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageDeliveryFeedback
import ai.antigem.domain.model.MessageRole
import ai.antigem.protocol.acp.AcpRpcException
import java.io.EOFException
import java.io.IOException
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AcpPromptDeliveryFeedbackTest {
    @Test fun explicitRequestRejectionIsNotSentButHasNoRetryAction() {
        val rejection = AcpRpcException(buildJsonObject { put("code", -32602) })
        assertEquals(MessageDeliveryFeedback.NotSent(), acpPromptDeliveryFeedback(rejection, null))
    }

    @Test fun daemonCloseAndGenericRpcFailureDoNotProveNonDelivery() {
        val internalError = AcpRpcException(buildJsonObject { put("code", -32603) })
        for (failure in listOf(EOFException(), IOException("timeout"), internalError)) {
            assertEquals(MessageDeliveryFeedback.Unconfirmed, acpPromptDeliveryFeedback(failure, null))
        }
    }

    @Test fun lossAfterAnActualResponseDoesNotMislabelThePrompt() {
        val reply = ChatMessage(conversationId = "chat", role = MessageRole.ASSISTANT, content = "Starting now")
        assertNull(acpPromptDeliveryFeedback(EOFException(), reply))
    }
}
