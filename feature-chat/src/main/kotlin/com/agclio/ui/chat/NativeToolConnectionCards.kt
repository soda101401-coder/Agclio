package com.agclio.ui.chat

import com.agclio.core.resources.R
import com.agclio.domain.model.AgentRunPhase
import com.agclio.domain.model.AgentRunSnapshot
import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.ToolConnectionRequest
import com.agclio.ui.components.AgentRequestFrame
import com.agclio.ui.components.openAgentSignInBrowser
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsRoundedIcons
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource

internal data class NativeToolConnection(
    val messageId: String,
    val toolId: String,
    val request: ToolConnectionRequest,
)

/** Only the exact active native turn can expose a connection request; no transcript URL scanning. */
internal fun activeNativeToolConnections(
    conversationId: String?,
    run: AgentRunSnapshot,
    messages: List<ChatMessage>,
): List<NativeToolConnection> {
    val turn = run.turnId?.takeIf(String::isNotBlank) ?: return emptyList()
    if (conversationId == null || run.conversationId != conversationId || !run.isActive ||
        run.terminalConfirmed || run.isCanceling || run.phase == AgentRunPhase.RECONNECTING) return emptyList()
    return messages.asSequence()
        .filter { it.conversationId == conversationId && it.nativeTurnId == turn }
        .flatMap { message -> message.toolCalls.asSequence().mapNotNull { tool ->
            val request = tool.connectionRequest ?: return@mapNotNull null
            if (tool.status != "RUNNING" || tool.exitCode != null) return@mapNotNull null
            NativeToolConnection(message.id, tool.id, request)
        } }
        .distinctBy { it.messageId to it.toolId }
        .toList()
}

@Composable
internal fun NativeToolConnectionCards(
    requests: List<NativeToolConnection>,
    modifier: Modifier = Modifier,
    mayOpen: (NativeToolConnection) -> Boolean,
) {
    val context = LocalContext.current
    for (item in requests) key(item.messageId, item.toolId) {
        AgentRequestFrame(
            title = stringResource(R.string.chat_native_connection_title, item.request.service),
            subtitle = stringResource(R.string.chat_native_connection_subtitle),
            icon = DsRoundedIcons.Help,
            modifier = modifier.fillMaxWidth(),
            actions = {
                DsButton(
                    text = stringResource(R.string.chat_native_connection_open),
                    kind = DsButtonKind.PRIMARY,
                    onClick = {
                        if (mayOpen(item)) openAgentSignInBrowser(context, item.request.url)
                    },
                )
            },
        ) {}
    }
}
