package com.agclio.ui.components

import com.agclio.core.resources.R
import com.agclio.domain.model.ChatMessage
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle

/**
 * The prompt a user message actually sent: a voice request's full prompt, else the text before the chat collapsed its
 * hidden parts ([ChatMessage.sentContent]), else the message as stored.
 */
fun fullPromptOf(message: ChatMessage): String =
    message.rawContent?.takeIf { message.viaVoice && it.isNotBlank() } ?: message.sentContent ?: message.content

private val HIDDEN_TAG = Regex("</?(antigem-expansion|attached-files)\\b[^>]*>")

/**
 * A user message exactly as it went to the agent, nothing hidden: the app's hidden parts (global context, Agent memory,
 * slash-command and plugin expansions, the attached-files list) are shown with their tags highlighted. For debugging.
 */
@Composable
fun FullPromptDialog(prompt: String, attachmentCount: Int = 0, onDismiss: () -> Unit) {
    val accent = MaterialTheme.colorScheme.primary
    val styled = remember(prompt, accent) {
        buildAnnotatedString {
            var last = 0
            HIDDEN_TAG.findAll(prompt).forEach { m ->
                append(prompt.substring(last, m.range.first))
                withStyle(SpanStyle(color = accent, fontWeight = FontWeight.SemiBold)) { append(m.value) }
                last = m.range.last + 1
            }
            append(prompt.substring(last))
        }
    }
    val hiddenBlocks = remember(prompt) { Regex("<antigem-expansion\\b").findAll(prompt).count() }
    val stats = buildString {
        append("%,d characters · ~%,d tokens".format(prompt.length, (prompt.length + 3) / 4))
        if (hiddenBlocks > 0) append(" · $hiddenBlocks hidden block${if (hiddenBlocks == 1) "" else "s"}")
        if (prompt.contains("<attached-files>")) append(" · file list")
    }

    DsTextInspectionSheet(
        title = stringResource(R.string.full_prompt_dialog_full_prompt),
        subtitle = stats,
        description = if (attachmentCount > 0) {
            stringResource(R.string.full_prompt_dialog_description_with_attachments, attachmentCount)
        } else {
            stringResource(R.string.full_prompt_dialog_description)
        },
        text = styled,
        copyText = prompt,
        clipLabel = "Full prompt",
        copyLabel = stringResource(R.string.full_prompt_dialog_copy_all),
        copiedMessage = stringResource(R.string.full_prompt_dialog_copied),
        onDismiss = onDismiss,
    )
}
