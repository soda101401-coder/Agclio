@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package com.agclio.ui.chat

import com.agclio.ui.components.AttachmentTypeBadge
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsExpandableContent


import com.agclio.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.animation.*
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsLoadingRow
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.designsystem.dsSoftSelectedFill
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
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
import com.agclio.theme.*
import java.io.File
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.agclio.domain.model.Conversation
import com.agclio.data.remote.SlashCommandItem
import com.agclio.data.remote.SlashCommandsCache

@Composable
internal fun BoxScope.TimelineSlashSuggestions(
    viewModel: ChatViewModel,
    inputState: TextFieldState,
    slash: SlashTrigger?,
    currentConv: Conversation?,
    isClaudeChat: Boolean,
    isCodexChat: Boolean,
    isOpenCodeChat: Boolean,
    isDshChat: Boolean,
    isAgyChat: Boolean,
    isActivelyRunning: Boolean,
    hasAttachments: Boolean,
    effectiveSlashCommands: List<SlashCommandItem>,
    agyHubUrl: String,
    activeConversationKey: String,
    bottomOverlayPadding: PaddingValues,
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
        if (!isSlashActive || currentConv?.readOnly == true) return@LaunchedEffect
        val now = System.currentTimeMillis()
        if (now - lastSlashRefresh < 10_000) return@LaunchedEffect
        lastSlashRefresh = now
        when {
            currentConv?.acpProvider != null -> currentConv?.id?.let(viewModel::ensureAcpConnected)
            isClaudeChat -> viewModel.refreshClaudeInfoForChat()
            isCodexChat -> viewModel.refreshCodexSkills(includeExtensions = true)
            isOpenCodeChat -> viewModel.refreshOpenCodeSlashCommands()
            isDshChat -> viewModel.refreshDshSlashCommands()
            isAgyChat -> SlashCommandsCache.refresh(agyHubUrl,
                scope = viewModel.agyBackend.commandScope(agyHubUrl, currentConv))
        }
    }

    val customCommands = com.agclio.data.remote.CustomSlashCommands.commands.toList()
    val isAcpChat = currentConv?.acpProvider != null
    val slashAgent = when {
        isAcpChat -> when (currentConv?.acpProvider?.lowercase()) {
            "agy" -> com.agclio.domain.model.AgentKind.AGY
            "codex" -> com.agclio.domain.model.AgentKind.CODEX
            "claude" -> com.agclio.domain.model.AgentKind.CLAUDE
            "opencode" -> com.agclio.domain.model.AgentKind.OPENCODE
            else -> null
        }
        else -> currentConv?.agent
    }
    val slashLocale = androidx.compose.ui.platform.LocalConfiguration.current.locales.toLanguageTags()
    val canOpenSlashPage = slash?.nothingBefore == true && !hasAttachments
    val agySlashAtStart = slash?.nothingBefore == true
    val slashSuggestions = remember(slashQuery, effectiveSlashCommands, isSlashActive, customCommands, slashAgent, slashLocale, canOpenSlashPage, isCodexChat, isDshChat, isAcpChat, agySlashAtStart) {
        if (!isSlashActive || currentConv?.readOnly == true) emptyList()
        else {
            val merged = UnifiedSlashCommands.mergeWithCustomCommands(
                customCommands = com.agclio.data.remote.PromptExpansion.baseSlashItems(),
                effectiveCommands = effectiveSlashCommands,
                preferNativeOnCollision = true,
            )
            val eligible = merged.filter { item ->
                val agyPositionValid = slashAgent != com.agclio.domain.model.AgentKind.AGY || agySlashAtStart ||
                    (item.type == "custom" && customCommands.any { it.name == item.name && it.pluginId.isBlank() && it.skill.isBlank() })
                agyPositionValid && (item.type != "app" || canOpenSlashPage)
            }
            if (slashQuery.isBlank()) {
                eligible
            } else {
                eligible.mapNotNull { item ->
                    val presentation = slashCommandPresentation(context, slashAgent, item)
                    val title = listOfNotNull(item.command, presentation.label).joinToString(" · ")
                    val aliases = listOfNotNull(
                        item.name.takeIf { it.isNotBlank() },
                        item.pluginName?.takeIf { it.isNotBlank() },
                        item.argumentHint.takeIf { it.isNotBlank() },
                        presentation.description.takeIf { it.isNotBlank() },
                    )
                    val match = ComposerFuzzyMatcher.match(slashQuery, title, aliases) ?: return@mapNotNull null
                    item to match.score
                }.sortedByDescending { it.second }.map { it.first }
            }
        }
    }

    // Native Rust/CLI commands that need no argument run on tap (when nothing else is typed and no turn runs)
    val slashRunsOnTap: (SlashCommandItem) -> Boolean = { item ->
        UnifiedSlashCommands.canRunOnTap(
            item = item,
            supportsImmediateCommand = isCodexChat || isDshChat || isAcpChat || isOpenCodeChat || isAgyChat,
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
            .padding(remember(bottomOverlayPadding, topOverlayPadding) {
                bottomOverlayPadding.withChatOffsets(horizontal = 12.dp, top = topOverlayPadding + 8.dp, bottom = 6.dp)
            })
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
                        val nativeSelection = if (isCodexChat) com.agclio.data.agent.codex.CodexExtensionSelection.selection(item) else null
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
    bottomOverlayPadding: PaddingValues,
    topOverlayPadding: Dp
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    val activeChatProject by com.agclio.data.daemon.IdeDaemonManager.activeProject.collectAsStateWithLifecycle()
    val mentionProjectPath = remember(activeChatProject?.path, currentConv?.workingDirectory, currentConv?.workspaceUri) {
        if (!com.agclio.data.preferences.AuthPreferences.currentRemoteMode && currentConv?.isCloud != true)
            com.agclio.data.local.RuntimeEnvironments.defaultUserWorkDirectory(context)
        else UnifiedMentionSource.resolveWorkspaceRoot(activeChatProject?.path, currentConv)
    }
    // Floating Mention Suggestions when user types @ (sessions immediately, workspace files on query)
    val atIndex = mention?.index ?: -1
    val isAtMentioning = mention != null && !isReadOnlyChat
    val atQuery = mention?.query ?: ""

    var mentionResults by remember { mutableStateOf(UnifiedMentionResults()) }
    val mentionGeneration = remember { java.util.concurrent.atomic.AtomicLong(0L) }
    LaunchedEffect(isAtMentioning, atQuery, mentionProjectPath, isDshChat, currentConv?.id, currentConv?.agent, currentConv?.acpProvider ) {
        val gen = mentionGeneration.incrementAndGet()
        if (!isAtMentioning) {
            mentionResults = UnifiedMentionResults()
            return@LaunchedEffect
        }
        val trimmed = atQuery.trim()
        if (trimmed.isNotEmpty()) delay(80)
        if (mentionGeneration.get() != gen) return@LaunchedEffect
        coroutineScope {
            val dshJob = async {
                if (isDshChat) viewModel.dshSessionRefCandidates(trimmed).getOrElse { emptyList() }
                else emptyList()
            }
            val threadJob = async {
                com.agclio.data.history.UnifiedConversationStore.references(trimmed, limit = 12, current = currentConv)
                    .getOrElse { emptyList() }
            }
            val fileJob = async {
                if (trimmed.isNotBlank() && !mentionProjectPath.isNullOrBlank()) {
                    com.agclio.data.files.FileExplorerApi.searchFileNames(mentionProjectPath, trimmed, filesOnly = false)
                } else emptyList()
            }
            val rawDsh = dshJob.await()
            val rawThreads = threadJob.await()
            val rawFiles = fileJob.await()
            if (mentionGeneration.get() != gen) return@coroutineScope
            mentionResults = if (trimmed.isEmpty()) {
                UnifiedMentionResults(
                    dshCandidates = rawDsh,
                    threadSuggestions = rawThreads,
                    fileSuggestions = rawFiles,
                )
            } else {
                UnifiedMentionResults(
                    dshCandidates = rawDsh.sortedByDescending {
                        ComposerFuzzyMatcher.match(trimmed, it.title, listOfNotNull(it.mention, it.cwd))?.score ?: 0
                    },
                    threadSuggestions = rawThreads.sortedByDescending {
                        ComposerFuzzyMatcher.match(trimmed, it.title, listOf(it.preview))?.score ?: 0
                    },
                    fileSuggestions = rawFiles.sortedByDescending {
                        ComposerFuzzyMatcher.match(trimmed, it.name, listOf(it.path))?.score ?: 0
                    },
                )
            }
        }
    }

    val dshCandidates = mentionResults.dshCandidates
    val threadSuggestions = mentionResults.threadSuggestions
    val fileSuggestions = mentionResults.fileSuggestions
    val hasAny = mentionResults.hasAny
    val mentionMotionStyle = com.agclio.theme.ThemeManager.popupMotionStyle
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
            .padding(remember(bottomOverlayPadding, topOverlayPadding) {
                bottomOverlayPadding.withChatOffsets(horizontal = 14.dp, top = topOverlayPadding + 8.dp, bottom = 6.dp)
            })
    ) {
        com.agclio.ui.designsystem.DsFloatingPopover(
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
                        com.agclio.ui.designsystem.DsCompactRow(
                            title = item.title,
                            titleHighlightRanges = if (atQuery.isBlank()) emptyList() else ComposerFuzzyMatcher.match(atQuery, item.title)?.titleRanges.orEmpty(),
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
                        val threadTitle = thread.title.ifBlank { stringResource(R.string.thread_history_untitled) }
                        com.agclio.ui.designsystem.DsCompactRow(
                            title = threadTitle,
                            titleHighlightRanges = if (atQuery.isBlank()) emptyList() else ComposerFuzzyMatcher.match(atQuery, threadTitle)?.titleRanges.orEmpty(),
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
                                    viewModel.attachThreadReference(thread).onFailure { err ->
                                        com.agclio.ui.components.AppToastHelper.showToast(
                                            err.message ?: context.getString(R.string.thread_history_reference_failed),
                                            com.agclio.ui.components.ChatToastType.ERROR
                                        )
                                    }
                                }
                            }
                        )
                    }
                }
                if (fileSuggestions.isNotEmpty()) {
                    items(fileSuggestions, key = { file -> "file:${file.path}" }) { file ->
                        com.agclio.ui.designsystem.DsCompactRow(
                            title = file.name, subtitle = file.path,
                            titleHighlightRanges = if (atQuery.isBlank()) emptyList() else ComposerFuzzyMatcher.match(atQuery, file.name)?.titleRanges.orEmpty(),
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
    val localHostStatus = if (!com.agclio.data.preferences.AuthPreferences.currentRemoteMode) {
        com.agclio.data.local.LocalServerManager.rustHostStatus.collectAsStateWithLifecycle().value
    } else null
    val isLocalHostStarting = localHostStatus is com.agclio.data.local.LocalServerStatus.Starting
    val isLocalHostError = localHostStatus is com.agclio.data.local.LocalServerStatus.Error
    val isReconnecting = isAgyReconnecting || isForegroundReconnecting || isLocalHostStarting

    // Unified foreground / local-host reconnecting banner across all agents and modes
    DsExpandableContent(
        expanded = isForegroundReconnecting || isLocalHostStarting || isLocalHostError
    ) {
        val showError = isLocalHostError && !isForegroundReconnecting && !isLocalHostStarting
        val localHostErrorDetail = (localHostStatus as? com.agclio.data.local.LocalServerStatus.Error)
            ?.message?.trim()?.takeIf { it.isNotEmpty() }
        DsHintBanner(
            text = when {
                showError && localHostErrorDetail != null -> localHostErrorDetail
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
        DsHintBanner(
            text = bridgeStatusMessage ?: "",
            icon = DsRoundedIcons.Refresh,
            tone = DsStatusTone.NEUTRAL,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 3.dp)
        )
    }

    // Disconnection / Reconnecting Inline Banner (Compact, non-intrusive with Reconnect action)
    DsExpandableContent(
        expanded = com.agclio.data.preferences.AuthPreferences.currentRemoteMode &&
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

@Composable
internal fun TimelineAnchorScrubber(
    feedItems: List<ChatFeedItem>, listState: androidx.compose.foundation.lazy.LazyListState,
    topOverlayPadding: Dp, bottomOverlayPadding: PaddingValues, onPauseFollowTail: () -> Unit, modifier: Modifier,
) {
    if (feedItems.isEmpty()) return
    val scope = rememberCoroutineScope()
    val feedIndexByKey = remember(feedItems) {
        HashMap<String, Int>(feedItems.size).apply {
            for (i in feedItems.indices) putIfAbsent(feedItems[i].key, i)
        }
    }
    MessageAnchorScrubber(
        feedItems = feedItems, listState = listState,
        onJump = { key ->
            val index = feedIndexByKey[key] ?: -1
            if (index >= 0) {
                onPauseFollowTail()
                scope.launch { listState.scrollToItem(index) }
            }
        },
        modifier = modifier.padding(remember(bottomOverlayPadding, topOverlayPadding) {
            bottomOverlayPadding.withChatOffsets(top = topOverlayPadding + 8.dp, bottom = 52.dp)
        }),
    )
}
