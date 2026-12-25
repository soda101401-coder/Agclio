@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package ai.antigem.ui.chat

import ai.antigem.ui.components.AttachmentTypeBadge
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
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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
            currentConv?.paseo == true -> viewModel.rustPaseoBackend.refreshSessions()
            currentConv?.acpProvider != null -> currentConv?.id?.let(viewModel::ensureAcpConnected)
            isClaudeChat -> viewModel.refreshClaudeInfoForChat()
            isCodexChat -> viewModel.refreshCodexSkills(includeExtensions = true)
            isOpenCodeChat -> viewModel.refreshOpenCodeSlashCommands()
            isDshChat -> viewModel.refreshDshSlashCommands()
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
            val merged = UnifiedSlashCommands.mergeWithCustomCommands(
                customCommands = ai.antigem.data.remote.PromptExpansion.baseSlashItems(),
                effectiveCommands = effectiveSlashCommands,
                preferNativeOnCollision = true,
            )
            merged.filter { item ->
                val agyPositionValid = slashAgent != ai.antigem.domain.model.AgentKind.AGY || agySlashAtStart ||
                    (item.type == "custom" && customCommands.any { it.name == item.name && it.pluginId.isBlank() && it.skill.isBlank() })
                agyPositionValid && (item.type != "app" || canOpenSlashPage) &&
                    slashCommandPresentation(context, slashAgent, item).matches(item, slashQuery)
            }
        }
    }

    // Native Rust/CLI commands that need no argument run on tap (when nothing else is typed and no turn runs)
    val slashRunsOnTap: (SlashCommandItem) -> Boolean = { item ->
        UnifiedSlashCommands.canRunOnTap(
            item = item,
            supportsImmediateCommand = isCodexChat || isDshChat || isAcpChat || isOpenCodeChat || isAgyChat || currentConv?.paseo == true,
            isClaudeChat = isClaudeChat,
            nothingBefore = slash == null || slash.nothingBefore,
            isActivelyRunning = isActivelyRunning,
            hasAttachments = hasAttachments,
        )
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
                    val commands = viewModel.focusedSlashCommandsFor(live, viewModel.newChatAgent.value)
                    if (commands.singleOrNull { it.command == item.command }?.argumentHint != item.argumentHint) return@pick
                }
                val before = inputState.text.substring(0, slashIndex)
                val appCmd = if (canOpenSlashPage && isClaudeChat && item.type == "app") viewModel.claudeAppCommand(item.command) else null
                val codexCmd = if (canOpenSlashPage && isCodexChat && item.type == "app") viewModel.codexAppCommand(item.command) else null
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
    viewModel: ChatViewModel,
    currentConv: Conversation?,
    isDshChat: Boolean,
    isReadOnlyChat: Boolean,
    inputState: TextFieldState,
    mention: MentionTrigger?,
    bottomOverlayPadding: Dp,
    topOverlayPadding: Dp
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    val activeChatProject by ai.antigem.data.daemon.IdeDaemonManager.activeProject.collectAsStateWithLifecycle()
    val mentionProjectPath = remember(activeChatProject?.path, currentConv?.workingDirectory, currentConv?.workspaceUri) {
        UnifiedMentionSource.resolveWorkspaceRoot(activeChatProject?.path, currentConv)
    }
    // Floating Mention Suggestions when user types @ (sessions immediately, workspace files on query)
    val atIndex = mention?.index ?: -1
    val isAtMentioning = mention != null && !isReadOnlyChat
    val atQuery = mention?.query ?: ""

    var mentionResults by remember { mutableStateOf(UnifiedMentionResults()) }
    LaunchedEffect(isAtMentioning, atQuery, mentionProjectPath, isDshChat, currentConv?.id) {
        if (!isAtMentioning) {
            mentionResults = UnifiedMentionResults()
            return@LaunchedEffect
        }
        val trimmed = atQuery.trim()
        if (trimmed.isNotEmpty()) delay(200)
        coroutineScope {
            val dshJob = async {
                if (isDshChat) viewModel.dshSessionRefCandidates(trimmed).getOrElse { emptyList() }
                else emptyList()
            }
            val threadJob = async {
                ai.antigem.data.history.UnifiedConversationStore.list(query = trimmed, limit = 12)
                    .getOrElse { emptyList() }
                    .filterNot { it.id == currentConv?.id }
            }
            val fileJob = async {
                if (trimmed.isNotBlank() && !mentionProjectPath.isNullOrBlank()) {
                    ai.antigem.data.files.FileExplorerApi.searchFileNames(mentionProjectPath, trimmed, filesOnly = false)
                } else emptyList()
            }
            mentionResults = UnifiedMentionResults(
                dshCandidates = dshJob.await(),
                threadSuggestions = threadJob.await(),
                fileSuggestions = fileJob.await(),
            )
        }
    }

    val dshCandidates = mentionResults.dshCandidates
    val threadSuggestions = mentionResults.threadSuggestions
    val fileSuggestions = mentionResults.fileSuggestions
    val hasAny = mentionResults.hasAny
    val mentionMotionStyle = ai.antigem.theme.ThemeManager.popupMotionStyle
    val mentionReduced = AgclioDesign.reducedMotion
    val mentionOrigin = androidx.compose.ui.graphics.TransformOrigin(0.5f, 1f)
    androidx.compose.animation.AnimatedVisibility(
        visible = isAtMentioning && hasAny,
        enter = if (mentionReduced) androidx.compose.animation.EnterTransition.None else {
            androidx.compose.animation.fadeIn(AppMotion.Transitions.popoverAlpha(true, mentionMotionStyle, false)) +
                androidx.compose.animation.scaleIn(
                    animationSpec = AppMotion.Transitions.compactPopoverScaleX(true, mentionMotionStyle, false),
                    initialScale = AppMotion.Transitions.compactPopoverClosedScaleX(mentionMotionStyle),
                    transformOrigin = mentionOrigin,
                )
        },
        exit = if (mentionReduced) androidx.compose.animation.ExitTransition.None else {
            androidx.compose.animation.fadeOut(AppMotion.Transitions.popoverAlpha(false, mentionMotionStyle, false)) +
                androidx.compose.animation.scaleOut(
                    animationSpec = AppMotion.Transitions.compactPopoverScaleX(false, mentionMotionStyle, false),
                    targetScale = AppMotion.Transitions.compactPopoverClosedScaleX(mentionMotionStyle),
                    transformOrigin = mentionOrigin,
                )
        },
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .padding(start = 14.dp, end = 14.dp, top = topOverlayPadding + 8.dp, bottom = bottomOverlayPadding + 6.dp)
    ) {
        ai.antigem.ui.designsystem.DsFloatingPopover(
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(vertical = AgclioDesign.spacing.xs),
            elasticPress = false
        ) {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 260.dp)) {
                if (dshCandidates.isNotEmpty()) {
                    item(key = "hdr_dsh_sessions") {
                        Text(
                            text = stringResource(R.string.thread_history_dsh_section),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.xs)
                        )
                    }
                    items(dshCandidates, key = { "dsh:${it.mention}" }) { item ->
                        ai.antigem.ui.designsystem.DsCompactRow(
                            title = item.title,
                            subtitle = item.mention +
                                if (!item.sameWorkspace && !item.cwd.isNullOrBlank()) " · ${item.cwd}" else "",
                            leading = {
                                Icon(DsRoundedIcons.Link, null, tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(DsRoundedIcons.messageSize))
                            },
                            onClick = {
                                inputState.setTextAndPlaceCursorAtEnd(
                                    UnifiedMentionSource.insertMentionToken(inputState.text.toString(), atIndex, item.mention)
                                )
                            }
                        )
                    }
                }
                if (threadSuggestions.isNotEmpty()) {
                    item(key = "hdr_saved_threads") {
                        Text(
                            text = stringResource(R.string.thread_history_saved_section),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.xs)
                        )
                    }
                    items(threadSuggestions, key = { "thread:${it.id}" }) { thread ->
                        val preview = cleanThreadPreview(thread.preview)
                        val engine = unifiedEngineDisplayName(thread.primaryAgent)
                        val sub = if (preview.isNotBlank()) "$engine · $preview" else engine
                        ai.antigem.ui.designsystem.DsCompactRow(
                            title = thread.title.ifBlank { stringResource(R.string.thread_history_untitled) },
                            subtitle = sub,
                            leading = {
                                Icon(DsRoundedIcons.History, null, tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(DsRoundedIcons.messageSize))
                            },
                            onClick = {
                                inputState.setTextAndPlaceCursorAtEnd(
                                    UnifiedMentionSource.stripMentionTrigger(inputState.text.toString(), atIndex)
                                )
                                scope.launch {
                                    viewModel.attachThreadReference(
                                        threadId = thread.id,
                                        title = thread.title,
                                        sourceAgent = thread.primaryAgent,
                                    ).onSuccess {
                                        ai.antigem.ui.components.AppToastHelper.showToast(
                                            context.getString(
                                                R.string.thread_history_reference_attached,
                                                thread.title.ifBlank { context.getString(R.string.thread_history_fallback) },
                                            ),
                                            ai.antigem.ui.components.ChatToastType.SUCCESS
                                        )
                                    }.onFailure { err ->
                                        ai.antigem.ui.components.AppToastHelper.showToast(
                                            err.message ?: context.getString(R.string.thread_history_reference_failed),
                                            ai.antigem.ui.components.ChatToastType.ERROR
                                        )
                                    }
                                }
                            }
                        )
                    }
                }
                if (fileSuggestions.isNotEmpty()) {
                    items(fileSuggestions, key = { file -> "file:${file.path}" }) { file ->
                        ai.antigem.ui.designsystem.DsCompactRow(
                            title = file.name, subtitle = file.path,
                            leading = {
                                AttachmentTypeBadge(
                                    name = file.name,
                                    uri = file.path,
                                    isFolder = file.isDir,
                                    size = 28.dp,
                                    cornerRadius = AgclioDesign.radii.xs,
                                )
                            },
                            onClick = {
                                inputState.setTextAndPlaceCursorAtEnd(
                                    UnifiedMentionSource.insertMentionToken(inputState.text.toString(), atIndex, "@${file.path}")
                                )
                            }
                        )
                    }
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
    val isAgyReconnecting = isAgyChat && viewModel.isReconnecting.collectAsStateWithLifecycle().value
    val isForegroundReconnecting = viewModel.isForegroundReconnecting.collectAsStateWithLifecycle().value
    val localHostStatus = if (!ai.antigem.data.preferences.AuthPreferences.currentRemoteMode) {
        ai.antigem.data.local.LocalServerManager.rustHostStatus.collectAsStateWithLifecycle().value
    } else null
    val isLocalHostStarting = localHostStatus is ai.antigem.data.local.LocalServerStatus.Starting
    val isLocalHostError = localHostStatus is ai.antigem.data.local.LocalServerStatus.Error
    val isReconnecting = isAgyReconnecting || isForegroundReconnecting || isLocalHostStarting

    // Unified foreground / local-host reconnecting banner across all agents and modes
    DsExpandableContent(
        expanded = isForegroundReconnecting || isLocalHostStarting || isLocalHostError
    ) {
        val showError = isLocalHostError && !isForegroundReconnecting && !isLocalHostStarting
        DsHintBanner(
            text = when {
                showError && isAgyChat -> stringResource(R.string.chat_screen_antigravity_disconnected)
                showError -> stringResource(R.string.main_ui_the_local_server_is_not_running)
                else -> stringResource(R.string.voice_upgrade_reconnecting)
            },
            icon = if (showError) DsRoundedIcons.Disconnected else DsRoundedIcons.Refresh,
            tone = if (showError) DsStatusTone.DANGER else DsStatusTone.WARNING,
            actionLabel = if (showError) stringResource(R.string.chat_screen_reconnect) else null,
            onAction = if (showError) { { viewModel.onAppForegrounded(); viewModel.retryConnections() } } else null,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 3.dp)
        )
    }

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
            isAgyChat && (isServerOnline == false || isAgyReconnecting) && !isForegroundReconnecting && hasMessages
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
