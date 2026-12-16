package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.chatContentColors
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

/** Supplied only for items whose provider has decisively rejected this send. */
data class MessageSendRetry(
    val conversationId: String,
    val failedMessageIds: Set<String>,
    val retry: (String) -> Unit,
)

val LocalMessageSendRetry = compositionLocalOf<MessageSendRetry?> { null }

@Composable
internal fun MessageSendFailureRow(onRetry: () -> Unit) {
    val error = chatContentColors().error
    Row(
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xxs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(R.string.open_code_prompt_not_sent),
            color = error,
            style = AgclioDesign.typography.rowSubtitle,
        )
        DsButton(
            text = stringResource(R.string.agclio_chat_shell_retry),
            kind = DsButtonKind.TEXT,
            size = DsButtonSize.COMPACT,
            contentColor = error,
            onClick = onRetry,
        )
    }
}
