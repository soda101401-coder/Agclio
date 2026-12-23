package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.data.agent.AgentChatControls
import ai.antigem.data.agent.AgentConnection
import ai.antigem.data.agent.acp.AcpSessionState
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.SlashCommandItem
import ai.antigem.data.remote.SlashCommandsCache
import ai.antigem.data.session.RustAgentChatBackend
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.MessageRole
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import android.app.Application
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource

internal data class ContextCompact(
    val id: String,
    val agent: AgentKind,
    val provider: String?,
    val session: String,
    val available: Boolean,
    val busy: Boolean,
    val hubScope: SlashCommandsCache.Scope? = null,
) {
    val openCodeSnapshot get() = provider == null && agent == AgentKind.OPENCODE
    val enabled get() = available && !busy
}

internal fun agyCommandScope(hubUrl: String, conv: Conversation?, listedId: String?) =
    SlashCommandsCache.Scope(
        hubUrl, cascadeId = listedId.takeIf { conv?.title != "New Chat" }.orEmpty(),
        workspaceUri = conv?.workspaceUri.orEmpty().let {
            if (it.isBlank() || it.startsWith("file://")) it else "file://$it"
        },
        projectId = conv?.cloudProjectId.orEmpty(),
    )

// History may keep the previous catalog for display, but it cannot authorize a new action.
internal fun AgentChatControls?.liveAcpCommands(id: String?) =
    this?.takeIf { !id.isNullOrBlank() && it.conversationId == id && it.connection == AgentConnection.READY }
        ?.commands.orEmpty()

// Both entry points use the actual owner. An ACP conversation may carry a native agent badge.
internal fun contextCompact(
    conv: Conversation?, messages: List<ChatMessage>, commands: List<SlashCommandItem>,
    busy: Boolean, controls: AgentChatControls? = null, acp: AcpSessionState? = null,
    hubScope: SlashCommandsCache.Scope? = null,
): ContextCompact? {
    if (conv == null || conv.readOnly || conv.paseo || conv.id.isBlank() ||
        messages.none { it.conversationId == conv.id && it.role == MessageRole.USER }) return null
    val provider = conv.acpProvider
    val session = acp?.takeIf {
        provider != null && it.transcript.provider.id == provider && it.transcript.conversation.id == conv.id
    }
    val nativeId = if (provider == null) conv.sessionId else session?.transcript?.conversation?.sessionId.orEmpty()
    val available = when {
        provider != null -> session != null && session.connected && !session.connecting &&
            nativeId.isNotBlank() && !session.transcript.continuationPending &&
            controls.liveAcpCommands(conv.id).singleOrNull { it.id == "compact" } != null
        conv.isCloud && conv.agent != AgentKind.AGY -> false
        conv.agent == AgentKind.AGY && hubScope?.cascadeId != conv.id -> false
        conv.agent == AgentKind.CODEX -> true // thread/compact/start uses the conversation ID.
        conv.agent == AgentKind.DSH -> nativeId.isNotBlank()
        conv.agent == AgentKind.OPENCODE -> false // Must wait for the native snapshot and confirm.
        else -> commands.singleOrNull { it.command == "/compact" }?.let {
            it.type == "command" && it.pluginName.isNullOrBlank() &&
                (conv.agent != AgentKind.AGY || '<' !in it.argumentHint)
        } == true
    }
    val blocked = busy || conv.awaitingApproval || (provider != null &&
        (session == null || session.busy || session.generating || session.approvals.isNotEmpty() ||
            session.elicitations.isNotEmpty() || controls?.canSend != true))
    return ContextCompact(conv.id, conv.agent, provider, nativeId, available, blocked, hubScope)
}

internal fun ChatViewModel.currentCompact(): ContextCompact? {
    val conv = currentConversation.value ?: return null
    val hubScope = if (conv.agent == AgentKind.AGY && conv.acpProvider == null)
        agyCommandScope(AuthPreferences.currentHubUrl, conv, conv.id.takeIf { id -> conversations.value.any { it.id == id } })
    else null
    val commands = when {
        hubScope != null -> SlashCommandsCache.getCachedSync(hubScope)
        conv.acpProvider == null && conv.agent == AgentKind.CLAUDE -> claudeBackend.slashCommands.value
        else -> emptyList()
    }
    return contextCompact(conv, messages.value, commands,
        busy = isCurrentChatActivelyRunning.value || isCurrentChatBackgroundActive.value ||
            activeContextState.value.isCompacting || attachments.value.isNotEmpty() || isUploadingAttachment.value,
        controls = if (conv.acpProvider != null) acpBackend.controls(conv.id) else null,
        acp = acpBackend.sessions.value[conv.id], hubScope = hubScope)
}

internal fun ChatViewModel.requestContextCompact(target: ContextCompact?, onSubmitted: (() -> Unit)? = null): Boolean {
    fun declined(): Boolean {
        agentUiHooks.onErrorMessage(getApplication<Application>().getString(R.string.context_compact_not_sent))
        return false
    }
    if (target == null || !target.enabled || target != currentCompact()) return declined()
    val origin = currentSendOrigin()
    if (origin.conversationId != target.id || origin.agent != target.agent || origin.acpProvider != target.provider ||
        origin.paseo || origin.attachmentIds.isNotEmpty() ||
        origin.localRuntimeId?.let { RuntimeEnvironments.byId(getApplication<Application>(), it) == null } == true) {
        return declined()
    }
    if (checkSendOrigin(origin) != null) return false
    // Dedicated action: do not consume a draft, expand a shortcut, or attach staged files/history.
    val accepted = runCatching {
        if (target.provider != null) {
            acpBackend.requestContextCompaction(target.id, target.session) { declined() }
        } else if (target.hubScope != null) {
            agyBackend.requestContextCompaction(target.hubScope) { declined() }
        } else {
            val backend = backendRegistry.backendOf(target.agent)
            if (target.agent == AgentKind.CODEX && backend is RustAgentChatBackend) {
                backend.compactConversation(target.id, onFailure = { declined() })
            } else backend.sendMessageWithReceipt("/compact", onNotSent = { declined() }) {}
        }
    }.getOrDefault(false)
    if (!accepted) return declined()
    onSubmitted?.invoke()
    return true
}

@Composable
internal fun ContextCompactButton(
    available: Boolean, busy: Boolean, compacting: Boolean, nativeApi: Boolean = false, onClick: () -> Unit,
) {
    DsButton(
        text = stringResource(when {
            compacting -> R.string.agclio_context_compacting
            !available -> R.string.context_compact_unavailable
            nativeApi -> R.string.agclio_native_chat_opencode_compact
            else -> R.string.agclio_context_compact_action
        }),
        kind = DsButtonKind.SECONDARY,
        enabled = available && !busy && !compacting,
        size = DsButtonSize.COMPACT,
        modifier = Modifier.fillMaxWidth(),
        onClick = onClick,
    )
}
