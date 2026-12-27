package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.domain.model.MessageDeliveryFeedback
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.chatContentColors
import androidx.compose.material3.MaterialTheme
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.stringResource

data class MessageSendActions(val conversationId: String, val retry: (String) -> Unit)

val LocalMessageSendActions = compositionLocalOf<MessageSendActions?> { null }

internal fun messageSendFeedbackLabel(feedback: MessageDeliveryFeedback): Int? = when (feedback) {
    MessageDeliveryFeedback.Pending -> R.string.chat_message_sending
    MessageDeliveryFeedback.Accepted, MessageDeliveryFeedback.Echoed -> null
    is MessageDeliveryFeedback.NotSent -> R.string.chat_message_not_sent
    MessageDeliveryFeedback.Unconfirmed -> R.string.chat_message_delivery_unconfirmed
}

@Composable
internal fun MessageSendFeedbackRow(feedback: MessageDeliveryFeedback, onRetry: (() -> Unit)?) {
    val label = messageSendFeedbackLabel(feedback) ?: return
    val palette = chatContentColors()
    val color = when (feedback) {
        is MessageDeliveryFeedback.NotSent -> palette.error
        MessageDeliveryFeedback.Unconfirmed -> palette.warning
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Row(
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xxs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(label),
            color = color,
            style = AgclioDesign.typography.rowSubtitle,
        )
        if (feedback is MessageDeliveryFeedback.NotSent && feedback.canRetry && onRetry != null) DsButton(
            text = stringResource(R.string.agclio_chat_shell_retry),
            kind = DsButtonKind.TEXT,
            size = DsButtonSize.COMPACT,
            contentColor = color,
            onClick = onRetry,
        )
    }
}
