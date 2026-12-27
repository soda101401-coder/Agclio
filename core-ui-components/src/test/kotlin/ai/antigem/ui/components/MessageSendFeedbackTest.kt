package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.domain.model.MessageDeliveryFeedback
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MessageSendFeedbackTest {
    @Test fun confirmedDeliveryDoesNotDisplayASuccessLabel() {
        assertNull(messageSendFeedbackLabel(MessageDeliveryFeedback.Accepted))
        assertNull(messageSendFeedbackLabel(MessageDeliveryFeedback.Echoed))
    }

    @Test fun pendingAndFailedDeliveryRetainTheirLabels() {
        assertEquals(R.string.chat_message_sending, messageSendFeedbackLabel(MessageDeliveryFeedback.Pending))
        assertEquals(R.string.chat_message_not_sent, messageSendFeedbackLabel(MessageDeliveryFeedback.NotSent(false)))
        assertEquals(R.string.chat_message_not_sent, messageSendFeedbackLabel(MessageDeliveryFeedback.NotSent(true)))
        assertEquals(R.string.chat_message_delivery_unconfirmed, messageSendFeedbackLabel(MessageDeliveryFeedback.Unconfirmed))
    }
}
