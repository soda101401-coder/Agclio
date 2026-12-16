@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package ai.antigem.ui.chat

import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsExpandableContent


import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.animation.*
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.dsSoftSelectedFill
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import ai.antigem.theme.*
import java.io.File
import kotlinx.coroutines.delay
import ai.antigem.domain.model.Conversation
import ai.antigem.data.remote.SlashCommandItem
import ai.antigem.data.remote.SlashCommandsCache

@Composable
internal fun BoxScope.TimelineSlashSuggestions(
    viewModel: ChatViewModel,
    inputState: TextFieldState,
    slash: SlashTrigger?,
    currentConv: Conversation?,
    isExistingConversation: Boolean,
    isClaudeChat: Boolean,
    isCodexChat: Boolean,
    isOpenCodeChat: Boolean,
    isDshChat: Boolean,
    isAgyChat: Boolean,
    isActivelyRunning: Boolean,
    hasAttachments: Boolean,
    effectiveSlashCommands: List<SlashCommandItem>,
    systemConnectionState: ai.antigem.data.remote.SystemConnectionState,
    agyHubUrl: String,
    activeConversationKey: String,
    bottomOverlayPadding: Dp,
    topOverlayPadding: Dp,
    callbacks: ChatTimelineCallbacks
) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val claudeBackend = viewModel.claudeBackend
    val openCodeBackend = viewModel.openCodeBackend
    val codexBackend = viewModel.codexBackend
    val latestConversationKey by rememberUpdatedState(activeConversationKey)
    fun dismissKeyboard() {
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
    }
    // Floating Slash Commands & Skills Autocomplete Suggestions
    val slashIndex = slash?.index ?: -1
    val isSlashActive = slash != null
    val slashQuery = slash?.query ?: ""

    // opening the "/" menu reads the agent's skills again (at most every 10 s), so ones added meanwhile show
    var lastSlashRefresh by remember(currentConv?.id, currentConv?.workspaceUri, currentConv?.cloudProjectId) { mutableStateOf(0L) }
    LaunchedEffect(isSlashActive, currentConv?.id, currentConv?.workspaceUri, currentConv?.cloudProjectId) {
        if (!isSlashActive) return@LaunchedEffect
        val now = System.currentTimeMillis()
        if (now - lastSlashRefresh < 10_000) return@LaunchedEffect
        lastSlashRefresh = now
        when {
            currentConv?.acpProvider != null -> currentConv?.id?.let(viewModel.acpBackend::ensureConnected)
            isClaudeChat -> claudeBackend.refreshInfoForChat()
            isCodexChat -> codexBackend.refreshSkills(includeExtensions = true)
            isOpenCodeChat -> openCodeBackend.refreshSlashCommands()
            isDshChat -> viewModel.dshBackend.refreshSlashCommands()
            isAgyChat && systemConnectionState.isHubOnline -> SlashCommandsCache.refresh(agyHubUrl,
                scope = SlashCommandsCache.Scope(
                    agyHubUrl,
                    currentConv?.id.orEmpty().takeIf { isExistingConversation }.orEmpty(),
                    currentConv?.workspaceUri.orEmpty().let {
                        if (it.isBlank() || it.startsWith("file://")) it else "file://$it"
                    },
                    currentConv?.cloudProjectId.orEmpty()
                ))
        }
    }

    val customCommands = ai.antigem.data.remote.CustomSlashCommands.commands.toList()
    val isAcpChat = currentConv?.acpProvider != null
    val slashAgent = when {
        currentConv?.paseo == true -> ai.antigem.data.agent.paseo.paseoAgentKind(currentConv?.paseoProvider)
        isAcpChat -> when (currentConv?.acpProvider?.lowercase()) {
            "agy" -> ai.antigem.domain.model.AgentKind.AGY
            "codex" -> ai.antigem.domain.model.AgentKind.CODEX
            "claude" -> ai.antigem.domain.model.AgentKind.CLAUDE
            "opencode" -> ai.antigem.domain.model.AgentKind.OPENCODE
            else -> null
        }
        else -> currentConv?.agent
    }
    val slashLocale = androidx.compose.ui.platform.LocalConfiguration.current.locales.toLanguageTags()
    val canOpenSlashPage = slash?.nothingBefore == true && !hasAttachments
    val agySlashAtStart = slash?.nothingBefore == true
    val slashSuggestions = remember(slashQuery, effectiveSlashCommands, isSlashActive, customCommands, slashAgent, slashLocale, canOpenSlashPage, isCodexChat, isDshChat, isAcpChat, agySlashAtStart) {
        if (!isSlashActive) emptyList()
        else {
            val custom = ai.antigem.data.remote.PromptExpansion.baseSlashItems().filterNot { candidate ->
                (isCodexChat || isDshChat || isAcpChat || slashAgent == ai.antigem.domain.model.AgentKind.AGY) &&
                    effectiveSlashCommands.any { it.command.equals(candidate.command, ignoreCase = true) }
            }
            (custom + effectiveSlashCommands).filter { item ->
                val agyPositionValid = slashAgent != ai.antigem.domain.model.AgentKind.AGY || agySlashAtStart ||
                    (item.type == "custom" && customCommands.any { it.name == item.name && it.pluginId.isBlank() && it.skill.isBlank() })
                agyPositionValid && (item.type != "app" || canOpenSlashPage) &&
                    slashCommandPresentation(context, slashAgent, item).matches(item, slashQuery)
            }
        }
    }

    // a Claude/Codex/DSH/ACP native command that needs no argument runs on tap (when nothing else is typed and no turn runs)
    val slashRunsOnTap: (SlashCommandItem) -> Boolean = { item ->
        (isClaudeChat || ((isCodexChat || isDshChat || isAcpChat) && item.type == "command")) && item.type != "app" && item.type != "plugin" && item.type != "custom" && item.argumentHint.isBlank() &&
            (slash == null || slash.nothingBefore) && !isActivelyRunning && !hasAttachments
    }
    DsExpandableContent(
        expanded = slashSuggestions.isNotEmpty(),
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .padding(start = 12.dp, end = 12.dp, top = topOverlayPadding + 8.dp, bottom = bottomOverlayPadding + 6.dp)
    ) {
        SlashCommandOverlay(
            items = slashSuggestions,
            query = slashQuery,
            agent = slashAgent,
            runsOnTap = slashRunsOnTap,
            onPick = pick@ { item ->
                if (slash == null || latestConversationKey != activeConversationKey || findSlashTrigger(inputState.text) != slash) return@pick
                if (currentConv?.acpProvider != null && item.type == "command") {
                    val live = viewModel.currentConversation.value ?: return@pick
                    if (live.id != currentConv.id || live.acpProvider != currentConv.acpProvider ||
                        live.sessionId != currentConv.sessionId) return@pick
                    val commands = viewModel.acpBackend.controls(live.id).liveAcpCommands(live.id)
                    if (commands.singleOrNull { "/${it.id}" == item.command }?.argumentHint != item.argumentHint) return@pick
                }
                val before = inputState.text.substring(0, slashIndex)
                val appCmd = if (canOpenSlashPage && isClaudeChat && item.type == "app") claudeBackend.appCommand(item.command) else null
                val codexCmd = if (canOpenSlashPage && isCodexChat && item.type == "app") codexBackend.appCommand(item.command) else null
                when {
                    codexCmd != null -> {
                        inputState.setTextAndPlaceCursorAtEnd(before)
                        dismissKeyboard()
                        callbacks.handleCodexCommand(codexCmd)
                    }
                    appCmd != null -> {
                        inputState.setTextAndPlaceCursorAtEnd(before)
                        dismissKeyboard()
                        callbacks.handleClaudeCommand(appCmd)
                    }
                    slashRunsOnTap(item) -> {
                        // e.g. /compact: Claude Code runs a command sent as a message
                        val originKey = activeConversationKey
                        val originalText = inputState.text.toString()
                        val onOutcome: (SendMessageResult) -> Unit = { result ->
                            if (result == SendMessageResult.SUBMITTED) {
                                callbacks.onUserSentMessage()
                                val liveDraft = if (latestConversationKey == originKey)
                                    androidx.compose.ui.text.input.TextFieldValue(inputState.text.toString(), inputState.selection) else null
                                if (viewModel.finishSubmittedDraft(originKey, originalText, liveDraft)) {
                                    inputState.clearText()
                                    dismissKeyboard()
                                }
                            }
                        }
                        if (isAcpChat && item.command == "/compact") {
                            val target = viewModel.currentCompact()?.takeIf {
                                currentConv != null && it.provider != null && it.id == currentConv.id &&
                                    it.provider == currentConv.acpProvider && it.session == currentConv.sessionId
                            }
                            viewModel.requestContextCompact(target) { onOutcome(SendMessageResult.SUBMITTED) }
                        } else {
                            viewModel.sendMessage(item.command, onOutcome = onOutcome)
                        }
                    }
                    else -> {
                        // "/plu:" and "/plu:<plugin>:" keep the picker open for the next level
                        val nativeSelection = if (isCodexChat) ai.antigem.data.agent.codex.CodexExtensionSelection.selection(item) else null
                        val newText = if (nativeSelection != null) "$before$nativeSelection "
                            else if (item.command.endsWith(":")) "$before${item.command}" else "$before${item.command} "
                        inputState.setTextAndPlaceCursorAtEnd(newText)
                    }
                }
            }
        )
    }
}

@Composable
internal fun BoxScope.TimelineMentionSuggestions(
    inputState: TextFieldState,
    mention: MentionTrigger?,
    bottomOverlayPadding: Dp,
    topOverlayPadding: Dp
) {
    val activeChatProject by ai.antigem.data.daemon.IdeDaemonManager.activeProject.collectAsStateWithLifecycle()
    val mentionProjectPath = activeChatProject?.path
    // Floating File Autocomplete Suggestions when user types @
    val atIndex = mention?.index ?: -1
    val isAtMentioning = mention != null
    val atQuery = mention?.query ?: ""

    // Nothing is loaded before an @mention: the bridge searches the project's files and folders by name
    // (by path when the text has a "/") once something is typed. A new keystroke (or removing the @,
    // sending, leaving) cancels the running search.
    var fileSuggestions by remember { mutableStateOf<List<ai.antigem.data.files.ExplorerEntry>>(emptyList()) }
    LaunchedEffect(isAtMentioning, atQuery, mentionProjectPath) {
        if (!isAtMentioning || atQuery.isBlank() || mentionProjectPath.isNullOrBlank()) {
            fileSuggestions = emptyList()
            return@LaunchedEffect
        }
        delay(250) // wait for a pause in typing
        fileSuggestions = ai.antigem.data.files.FileExplorerApi.searchFileNames(mentionProjectPath, atQuery, filesOnly = false)
    }

    DsExpandableContent(
        expanded = fileSuggestions.isNotEmpty(),
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .padding(start = 14.dp, end = 14.dp, top = topOverlayPadding + 8.dp, bottom = bottomOverlayPadding + 6.dp)
    ) {
        ai.antigem.ui.designsystem.DsFloatingPopover(
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(vertical = AgclioDesign.spacing.xs)
        ) {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 220.dp)) {
                items(fileSuggestions, key = { file -> file.path }) { file ->
                    ai.antigem.ui.designsystem.DsCompactRow(
                        title = file.name, subtitle = file.path,
                        leading = {
                            Icon(if (file.isDir) DsRoundedIcons.Folder else DsRoundedIcons.File,
                                null, tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(DsRoundedIcons.messageSize))
                        },
                        onClick = {
                            val newText = inputState.text.substring(0, atIndex) + "@${file.path} "
                            inputState.setTextAndPlaceCursorAtEnd(newText)
                        }
                    )
                }
            }
        }
    }
}

@Composable
internal fun AgyTimelineConnectionBanners(
    viewModel: ChatViewModel,
    isAgyChat: Boolean,
    hasMessages: Boolean
) {
    val isServerOnline = if (isAgyChat) viewModel.isServerOnline.collectAsStateWithLifecycle().value else null
    val bridgeStatusMessage = if (isAgyChat) viewModel.bridgeStatusMessage.collectAsStateWithLifecycle().value else null
    val isReconnecting = isAgyChat && viewModel.isReconnecting.collectAsStateWithLifecycle().value

    // Dynamic Bridge / Project / Model Initialization Banner
    DsExpandableContent(
        expanded = isAgyChat && !bridgeStatusMessage.isNullOrBlank() && !isReconnecting && isServerOnline != false
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 3.dp),
            shape = RoundedCornerShape(AgclioDesign.radii.md),
            color = dsSoftSelectedFill(),
            border = BorderStroke(
                AgclioDesign.borders.hairline,
                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)
            )
        ) {
            DsLoadingRow(
                label = bridgeStatusMessage ?: "",
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
            )
        }
    }

    // Disconnection / Reconnecting Inline Banner (Compact, non-intrusive with Reconnect action)
    DsExpandableContent(
        expanded = ai.antigem.data.preferences.AuthPreferences.currentRemoteMode &&
            isAgyChat && (isServerOnline == false || isReconnecting) && hasMessages
    ) {
        DsHintBanner(
            text = if (isReconnecting) stringResource(R.string.chat_screen_connecting_to_antigravity) else stringResource(R.string.chat_screen_antigravity_disconnected),
            icon = if (isReconnecting) DsRoundedIcons.Refresh else DsRoundedIcons.Disconnected,
            tone = if (isReconnecting) DsStatusTone.NEUTRAL else DsStatusTone.DANGER,
            actionLabel = if (!isReconnecting) stringResource(R.string.chat_screen_reconnect) else null,
            onAction = if (!isReconnecting) { { viewModel.retryConnections() } } else null,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 3.dp)
        )
    }
}
