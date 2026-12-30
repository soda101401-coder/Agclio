package com.agclio.ui.components

import com.agclio.theme.chatContentColors

import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsIconButton

import com.agclio.theme.AppMotion

import com.agclio.core.resources.R
import androidx.compose.ui.res.stringResource
import android.content.Intent
import android.net.Uri
import androidx.compose.animation.*
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.agclio.data.remote.dto.AskQuestionResponseItemDto
import com.agclio.domain.model.ToolCall
import com.agclio.domain.model.ExecutionState
import com.agclio.domain.model.ToolType
import com.agclio.domain.model.AgentRunPhase
import com.agclio.domain.model.toSemanticCategory
import com.agclio.theme.*
import com.agclio.ui.designsystem.dsGroupedCardColor
import com.agclio.ui.designsystem.dsGroupedCanvasColor

internal val LocalRecentExecution = compositionLocalOf { false }

private val IMAGE_FILE_REGEX = Regex(".*\\.(png|jpe?g|webp|gif)(\\?.*)?$", RegexOption.IGNORE_CASE)

/**
 * Clean, professional inline tool call component matching Cursor & Claude developer UI.
 * Rendered without heavy bordered boxes — features an animated frontend chevron (->), status icon,
 * concise action description, and smoothly expandable terminal stdout output.
 */
@Composable
fun AgentToolCallCard(
    toolCall: ToolCall,
    modifier: Modifier = Modifier,
    onApprove: ((ToolCall) -> Unit)? = null,
    onReject: ((ToolCall) -> Unit)? = null,
    onTerminate: ((ToolCall) -> Unit)? = null,
    onSubmitChoices: ((ToolCall, List<AskQuestionResponseItemDto>, String) -> Unit)? = null,
    onSkipChoices: ((ToolCall, List<AskQuestionResponseItemDto>) -> Unit)? = null
) {
    val isChoice = toolCall.toolType == ToolType.ASK_CHOICE
    if (isChoice) {
        ChoiceQuestionnaireCard(
            toolCall = toolCall,
            onSubmit = { responses, summary -> onSubmitChoices?.invoke(toolCall, responses, summary) },
            onSkip = { responses -> onSkipChoices?.invoke(toolCall, responses) },
            onCancel = { onReject?.invoke(toolCall) },
            modifier = modifier
        )
        return
    }

    val context = LocalContext.current
    val links = LocalFileLinkHandler.current

    val isSearch = toolCall.toolType == ToolType.SEARCH_WEB
    val isReader = toolCall.toolType == ToolType.READ_URL
    val isMath = toolCall.toolType == ToolType.MATH
    val isViewFile = toolCall.toolType == ToolType.VIEW_FILE
    val isEditFile = toolCall.toolType == ToolType.EDIT_FILE
    val isListDir = toolCall.toolType == ToolType.LIST_DIR
    val isFind = toolCall.toolType == ToolType.FIND
    val isGrep = toolCall.toolType == ToolType.GREP_SEARCH
    val isGenImg = toolCall.toolType == ToolType.GENERATE_IMAGE
    val isMcp = toolCall.toolType == ToolType.MCP
    val isBash = toolCall.toolType == ToolType.BASH
    val isSystemNotice = toolCall.toolType == ToolType.SYSTEM_NOTIFICATION || toolCall.name == "system_notice"

    val isImageOutput = remember(toolCall.output, isGenImg) {
        isGenImg || toolCall.output.startsWith("data:image/") ||
        (toolCall.output.startsWith("file://") && toolCall.output.matches(IMAGE_FILE_REGEX))
    }

    var showFullScreenViewer by remember { mutableStateOf(false) }

    val state = ExecutionState.fromLegacyStatus(toolCall.status)
    val isPendingApproval = state == ExecutionState.WAITING_APPROVAL
    val isWaitingInput = state == ExecutionState.WAITING_INPUT
    val isQueued = state == ExecutionState.QUEUED
    val isRunning = state == ExecutionState.RUNNING
    val isCanceled = state == ExecutionState.CANCELED
    val isTerminated = state == ExecutionState.TERMINATED
    val isRejected = state == ExecutionState.REJECTED
    val isFailed = state == ExecutionState.FAILED ||
        ((state == ExecutionState.SUCCESS || state == ExecutionState.UNKNOWN) && toolCall.exitCode?.let { it != 0 } == true)
    val defaultExpanded = !isFailed && LocalChatDisplayMode.current == com.agclio.domain.model.ChatDisplayMode.DETAILED
    val isExpanded = ToolCallExpansionCache.isExpanded(toolCall, default = defaultExpanded)
    val isSuccess = !isFailed && (state == ExecutionState.SUCCESS ||
        (state == ExecutionState.UNKNOWN && toolCall.exitCode == 0))

    val runPhase = AgentRunPhase.fromToolCategory(
        toolCall.toolType.toSemanticCategory(toolCall.name, toolCall.command)
    )
    val actionResource = toolActionLabelResource(toolCall)
    val isObserve = actionResource == R.string.agclio_chat_tool_action_background_observe
    val nativeDescription = toolCall.actionTitle?.takeIf(String::isNotBlank)
        ?.takeUnless { it == toolCall.name && isFixedToolProtocolName(toolCall) }
    val actionLabel = stringResource(actionResource)
    val actionPrefix = when {
        isQueued -> stringResource(R.string.agclio_execution_state_queued)
        isWaitingInput -> stringResource(R.string.agclio_execution_state_waiting_input)
        isPendingApproval && isMcp -> stringResource(R.string.agclio_chat_tool_approve_mcp)
        isPendingApproval && isBash -> stringResource(R.string.agclio_chat_tool_approve_command)
        isPendingApproval -> stringResource(R.string.agclio_chat_tool_action_waiting_approval, actionLabel)
        isRunning && isObserve -> stringResource(R.string.agclio_chat_tool_action_background_observing)
        isSuccess && isObserve -> stringResource(R.string.agclio_chat_tool_action_background_observed)
        isRunning && isSystemNotice -> stringResource(R.string.agclio_chat_tool_action_system_event_in_progress)
        isSuccess && isSystemNotice -> stringResource(R.string.agclio_chat_tool_action_system_event_completed)
        isRunning -> stringResource(R.string.agclio_chat_tool_action_in_progress, actionLabel)
        isSuccess -> stringResource(R.string.agclio_chat_tool_action_completed, actionLabel)
        isCanceled -> stringResource(R.string.agclio_execution_state_canceled)
        isTerminated -> stringResource(R.string.agclio_chat_tool_action_terminated, actionLabel)
        isRejected -> stringResource(R.string.agclio_chat_tool_action_rejected, actionLabel)
        isFailed -> stringResource(R.string.agclio_chat_tool_action_failed, actionLabel)
        else -> actionLabel
    }

    val preview = LocalRecentExecution.current && !isExpanded
    val previewTitle = if (preview && (isRunning || isSuccess)) {
        nativeDescription?.takeUnless { it == actionLabel || it == toolCall.command }
    } else null
    val previewTarget = if (preview && previewTitle == null && (isRunning || isSuccess)) {
        toolCall.filePaths.firstOrNull()?.substringAfterLast('/')?.takeIf(String::isNotBlank)
            ?: shortDiagnosticTitle(toolCall.command)?.let { target ->
                when {
                    target.startsWith('{') || target.startsWith('[') -> null
                    isViewFile || isEditFile || isListDir -> target.trimEnd('/').substringAfterLast('/')
                    isGrep || isFind || isSearch -> target
                    else -> null
                }
            }
    } else null
    val contentColors = chatContentColors()
    val neutralColor = MaterialTheme.colorScheme.onSurfaceVariant
    val behaviorColor = contentColors.runIndicator(runPhase, neutralColor)
    val visualState = when {
        isFailed -> ExecutionState.FAILED
        isSuccess -> ExecutionState.SUCCESS
        else -> state
    }
    val technicalCommand = isBash || isMcp || isGrep || isFind || isSearch || isMath || isViewFile || isEditFile || isListDir || isReader
    val actionColor = if (isFailed) neutralColor else contentColors.executionActionColor(visualState, behaviorColor, neutralColor)

    val rotation = AppMotion.disclosureRotation(isExpanded)

    val statusColor = contentColors.executionResultColor(visualState, behaviorColor, neutralColor)

    val attention = isPendingApproval || isWaitingInput || isTerminated || isRejected || isImageOutput
    val highlighted = isPendingApproval || isWaitingInput || isImageOutput
    val container = if (highlighted) modifier
        .clip(RoundedCornerShape(AgclioDesign.radii.cardGroup))
        .background(dsGroupedCardColor()) else modifier
    Column(container.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                    .clickable { ToolCallExpansionCache.setExpanded(toolCall, !isExpanded) }
                    .heightIn(min = if (highlighted) AgclioDesign.sizes.touchTarget else AgclioDesign.sizes.agentExecutionCompactRow)
                    .padding(horizontal = AgclioDesign.spacing.sm, vertical = if (attention) AgclioDesign.spacing.xxs else 0.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                val actionIcon = toolActionIcon(toolCall.toolType, isSystemNotice = isSystemNotice)
                val leadingIcon = when (visualState) {
                    ExecutionState.RUNNING, ExecutionState.SUCCESS -> actionIcon
                    else -> executionStateIcon(visualState) ?: actionIcon
                }
                val iconTint = if (visualState == ExecutionState.SUCCESS) actionColor else statusColor
                Box(Modifier.size(AgclioDesign.sizes.agentExecutionIcon), contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = leadingIcon,
                        contentDescription = null,
                        tint = iconTint,
                        modifier = Modifier
                            .size(AgclioDesign.sizes.agentExecutionIcon)
                            .agentIconShimmer(active = isRunning && !LocalSuppressChildExecutionShimmer.current, color = iconTint)
                    )
                }

                Spacer(modifier = Modifier.width(AgclioDesign.spacing.sm))

                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = previewTitle ?: actionPrefix,
                            modifier = Modifier
                                .then(if (previewTarget == null) Modifier.weight(1f, fill = false) else Modifier)
                                .agentLabelShimmer(
                                    active = isRunning && !LocalSuppressChildExecutionShimmer.current,
                                    color = actionColor
                                ),
                            style = if (attention) AgclioDesign.typography.sectionTitle else AgclioDesign.typography.rowSubtitle,
                            color = actionColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (previewTarget != null) {
                            Spacer(Modifier.width(AgclioDesign.spacing.sm))
                            Text(
                                text = previewTarget,
                                modifier = Modifier.weight(1f, fill = false),
                                style = AgclioDesign.typography.rowSubtitle,
                                color = neutralColor,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (isRunning && toolCall.output.isNotBlank() && !isImageOutput && !preview) {
                            Spacer(Modifier.width(AgclioDesign.spacing.xs))
                            Text(stringResource(R.string.agclio_chat_tool_live_output), style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        val cardDurationMs = toolCall.durationMs
                        if (cardDurationMs != null && cardDurationMs > 0) {
                            Spacer(modifier = Modifier.width(AgclioDesign.spacing.xs))
                            Text(
                                text = formatDuration(cardDurationMs),
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f)
                            )
                        }
                        if (isTerminated) {
                            Spacer(modifier = Modifier.width(AgclioDesign.spacing.xs))
                            Text(
                                text = stringResource(R.string.agent_tool_call_card_stopped),
                                style = MaterialTheme.typography.labelSmall,
                                color = contentColors.error
                            )
                        }
                    }

                    val toolName = if (isFixedToolProtocolName(toolCall)) "" else shortDiagnosticTitle(toolCall.name).orEmpty()
                    val commandTitle = shortDiagnosticTitle(toolCall.command)
                    val genericToolTitle = toolName.takeIf { it.isNotBlank() && it != "ACP" }
                    val summary = if (isFailed && !isSystemNotice) {
                        commandTitle ?: genericToolTitle.orEmpty()
                    } else when {
                        isSystemNotice -> shortDiagnosticTitle(toolCall.output) ?: commandTitle ?: toolName
                        attention -> commandTitle ?: toolName
                        else -> ""
                    }
                    if (!preview && summary.isNotBlank()) {
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = summary,
                            fontFamily = if (!isSystemNotice && technicalCommand) FontFamily.Monospace else FontFamily.Default,
                            style = AgclioDesign.typography.rowSubtitle,
                            color = if (!isSystemNotice && technicalCommand) contentColors.inlineCodeMuted else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                Spacer(modifier = Modifier.width(AgclioDesign.spacing.xs))
                Icon(
                    imageVector = DsRoundedIcons.Right,
                    contentDescription = if (isExpanded) stringResource(R.string.agent_tool_call_card_collapse) else stringResource(R.string.agent_tool_call_card_expand),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                    modifier = Modifier
                        .size(AgclioDesign.sizes.agentExecutionIcon)
                        .graphicsLayer { rotationZ = rotation.value }
                )
            }

        // Always-visible Image Preview for Generate Image tool (once generated)
        if (isImageOutput && !isRunning && (toolCall.output.isNotBlank() || isSuccess)) {
            var retryNonce by remember(toolCall.output) { mutableIntStateOf(0) }
            val imageRequest = remember(context, toolCall.output, retryNonce) {
                buildAgclioImageRequest(
                    context = context,
                    source = toolCall.output,
                    crossfade = false,
                    retryNonce = retryNonce
                )
            }
            var isImageLoading by remember(toolCall.output, retryNonce, imageRequest) {
                mutableStateOf(imageRequest != null)
            }
            var isImageError by remember(toolCall.output, retryNonce, imageRequest) {
                mutableStateOf(false)
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = AgclioDesign.spacing.md, top = AgclioDesign.spacing.xs, bottom = AgclioDesign.spacing.xs)
                    .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                    .background(dsGroupedCanvasColor())
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(AgclioDesign.spacing.md),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                            .background(dsGroupedCardColor())
                            .clickable(enabled = toolCall.output.isNotBlank()) {
                                if (isImageError) {
                                    retryNonce++
                                } else {
                                    showFullScreenViewer = true
                                }
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        if (imageRequest != null) {
                            AsyncImage(
                                model = imageRequest,
                                contentDescription = toolCall.command,
                                contentScale = ContentScale.Fit,
                                onLoading = {
                                    isImageLoading = true
                                    isImageError = false
                                },
                                onSuccess = {
                                    isImageLoading = false
                                    isImageError = false
                                },
                                onError = {
                                    isImageLoading = false
                                    isImageError = true
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 140.dp, max = 340.dp)
                            )
                        }

                        if (isImageLoading) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(180.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = stringResource(R.string.agent_tool_call_card_loading_image),
                                    style = AgclioDesign.typography.rowSubtitle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        if (isImageError) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                modifier = Modifier
                                    .padding(16.dp)
                            ) {
                                Icon(
                                    imageVector = DsRoundedIcons.ImageOff,
                                    contentDescription = stringResource(R.string.markdown_content_failed_to_load_image),
                                    tint = contentColors.error,
                                    modifier = Modifier.size(32.dp)
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = stringResource(R.string.chat_screen_retry),
                                    style = AgclioDesign.typography.rowSubtitle,
                                    color = contentColors.link
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(AgclioDesign.spacing.xs))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = stringResource(R.string.agent_tool_call_card_tap_image_to_enlarge_double_tap_zoom),
                            style = AgclioDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f)
                        )

                        DsIconButton(
                            icon = DsRoundedIcons.Fullscreen,
                            label = stringResource(R.string.agent_tool_call_card_full_view),
                            onClick = { showFullScreenViewer = true },
                            modifier = Modifier.size(32.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            iconSize = DsRoundedIcons.messageSize
                        )

                        val snackbarHostState = LocalSnackbarHostState.current
                        val coroutineScope = rememberCoroutineScope()
                        DsIconButton(
                            icon = DsRoundedIcons.Download,
                            label = stringResource(R.string.agent_tool_call_card_download_image),
                            onClick = {
                                ImageDownloadHelper.downloadImage(
                                    context = context,
                                    imageSource = toolCall.output,
                                    title = toolCall.command,
                                    coroutineScope = coroutineScope,
                                    snackbarHostState = snackbarHostState
                                )
                            },
                            modifier = Modifier.size(32.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            iconSize = DsRoundedIcons.messageSize
                        )
                    }
                }
            }
        }

        // Expanded Terminal / Tool Output
        com.agclio.ui.designsystem.DsExpandableContent(isExpanded) {
            if (nativeDescription != null && nativeDescription != actionLabel && nativeDescription != toolCall.command) {
                Text(
                    text = nativeDescription,
                    style = AgclioDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.xxs)
                )
            }
            val exitCode = toolCall.exitCode
            val showNonZeroExit = exitCode != null && exitCode != 0 && !state.isActive && !isRejected && !isCanceled && !isTerminated
            val distinctFilePaths = toolCall.filePaths.distinct().filter { it.isNotBlank() }
            val useCompactFileDetail = (isViewFile || isEditFile || isListDir) && distinctFilePaths.isNotEmpty()
            val showEmptyOutputNotice = state.isActive || isFailed || isPendingApproval || isWaitingInput
            val emptyMessage = when {
                isQueued -> stringResource(R.string.agclio_execution_state_queued)
                isPendingApproval -> stringResource(R.string.agclio_execution_state_waiting_approval)
                isWaitingInput -> stringResource(R.string.agclio_execution_state_waiting_input)
                isRunning -> stringResource(R.string.agclio_chat_tool_output_wait)
                isCanceled -> stringResource(R.string.agclio_chat_tool_output_cancelled)
                isTerminated -> stringResource(R.string.agclio_chat_tool_output_stopped)
                isRejected -> stringResource(R.string.agclio_chat_tool_output_rejected)
                isFailed -> stringResource(R.string.agclio_chat_tool_output_failed)
                else -> stringResource(R.string.agclio_chat_tool_output_empty)
            }

            if (isBash) {
                com.agclio.ui.designsystem.DsInsetBlock(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(
                            start = AgclioDesign.spacing.md,
                            end = AgclioDesign.spacing.sm,
                            top = AgclioDesign.spacing.xxs,
                            bottom = AgclioDesign.spacing.xs
                        )
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = AgclioDesign.spacing.sm, vertical = AgclioDesign.spacing.xs)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.Top,
                            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
                        ) {
                            androidx.compose.foundation.text.selection.SelectionContainer(
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(
                                    text = "$ ${toolCall.command.trim()}",
                                    style = AgclioDesign.typography.codeBlock,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState())
                                )
                            }
                            if (isRunning && onTerminate != null) {
                                DsIconButton(
                                    icon = DsRoundedIcons.Stop,
                                    label = stringResource(R.string.agent_tool_call_card_stop_command),
                                    onClick = { onTerminate(toolCall) },
                                    tint = contentColors.error,
                                    modifier = Modifier.size(28.dp),
                                    iconSize = DsRoundedIcons.popoverSize
                                )
                            }
                            if (showNonZeroExit) {
                                Text(
                                    text = stringResource(R.string.agent_tool_call_card_exit, exitCode.toString()),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = contentColors.error,
                                    modifier = Modifier.padding(top = 2.dp)
                                )
                            }
                            val copyPayload = buildString {
                                append(toolCall.command.trim())
                                if (toolCall.output.isNotBlank()) {
                                    append("\n\n")
                                    append(toolCall.output)
                                }
                            }
                            if (copyPayload.isNotBlank()) {
                                MessageContentActionBar(
                                    text = copyPayload,
                                    quoteText = if (!isImageOutput) "${toolCall.name}: ${toolCall.command}\n${toolCall.output}" else null,
                                    copyLabel = R.string.code_block_copy_code,
                                    fillWidth = false
                                )
                            }
                        }
                        if (toolCall.output.isNotEmpty() || showEmptyOutputNotice) {
                            Spacer(Modifier.height(AgclioDesign.spacing.xs))
                            if (toolCall.output.isEmpty()) {
                                Text(
                                    text = emptyMessage,
                                    style = AgclioDesign.typography.codeBlock,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            } else {
                                androidx.compose.foundation.text.selection.SelectionContainer {
                                    Text(
                                        text = rememberLinkedOutput(toolCall.output),
                                        style = AgclioDesign.typography.codeBlock,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .horizontalScroll(rememberScrollState())
                                    )
                                }
                            }
                        }
                    }
                }
            } else if (useCompactFileDetail) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(
                            start = AgclioDesign.spacing.md,
                            end = AgclioDesign.spacing.sm,
                            top = AgclioDesign.spacing.xxs,
                            bottom = AgclioDesign.spacing.xs
                        ),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
                ) {
                    val commandLineRange = Regex("\\(lines?\\s+([^)]+)\\)", RegexOption.IGNORE_CASE)
                        .find(toolCall.command)
                        ?.groupValues
                        ?.getOrNull(1)
                        ?.trim()
                        ?.takeIf { it.isNotBlank() }
                        ?.let { "L$it" }
                    distinctFilePaths.forEach { path ->
                        val lineNum = toolCall.fileLineNumbers[path]
                        val pathDisplay = when {
                            lineNum != null -> "$path:$lineNum"
                            commandLineRange != null && distinctFilePaths.size == 1 -> "$path · $commandLineRange"
                            else -> path
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                                .clickable { links.onOpenFile(path) }
                                .padding(horizontal = AgclioDesign.spacing.xs, vertical = AgclioDesign.spacing.xxs),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
                        ) {
                            Text(
                                text = pathDisplay,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                color = contentColors.linkMuted,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Icon(
                                imageVector = DsRoundedIcons.Right,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                                modifier = Modifier.size(AgclioDesign.sizes.agentExecutionIcon)
                            )
                        }
                    }
                    if (toolCall.output.isNotBlank()) {
                        com.agclio.ui.designsystem.DsInsetBlock(modifier = Modifier.fillMaxWidth()) {
                            androidx.compose.foundation.text.selection.SelectionContainer {
                                Text(
                                    text = rememberLinkedOutput(toolCall.output),
                                    style = AgclioDesign.typography.codeBlock,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState())
                                        .padding(horizontal = AgclioDesign.spacing.sm, vertical = AgclioDesign.spacing.xs)
                                )
                            }
                        }
                    }
                }
            } else {
                Column {
                    com.agclio.ui.designsystem.DsHairlineDivider(
                        modifier = Modifier.padding(horizontal = AgclioDesign.spacing.md)
                    )
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(AgclioDesign.spacing.md)
                    ) {
                        if (isFailed && !isSystemNotice && toolCall.name.isNotBlank()) {
                            Text(
                                text = toolCall.name,
                                style = AgclioDesign.typography.rowSubtitle,
                                color = neutralColor,
                                fontFamily = FontFamily.Monospace
                            )
                            Spacer(Modifier.height(AgclioDesign.spacing.xs))
                        }
                        if (showNonZeroExit) {
                            Text(
                                text = stringResource(R.string.agent_tool_call_card_exit, exitCode.toString()),
                                style = MaterialTheme.typography.labelSmall,
                                color = contentColors.error
                            )
                            Spacer(Modifier.height(AgclioDesign.spacing.xs))
                        }
                        val commandHasCodeBlock = '\n' in toolCall.command || toolCall.command.length > 120
                        val commandPrefix = when {
                            isSystemNotice -> stringResource(R.string.agclio_chat_tool_input_notice, toolCall.command)
                            isSearch -> stringResource(R.string.agclio_chat_tool_input_query, toolCall.command)
                            isReader -> stringResource(R.string.agclio_chat_tool_input_url, toolCall.command)
                            isMath -> stringResource(R.string.agclio_chat_tool_input_cas, toolCall.command)
                            isViewFile || isEditFile -> stringResource(R.string.agclio_chat_tool_input_file, toolCall.command)
                            isListDir -> stringResource(R.string.agclio_chat_tool_input_directory, toolCall.command)
                            isGrep -> stringResource(R.string.agclio_chat_tool_input_grep, toolCall.command)
                            isFind -> stringResource(R.string.agclio_chat_tool_input_find, toolCall.command)
                            isGenImg -> stringResource(R.string.agclio_chat_tool_input_prompt, toolCall.command)
                            isMcp -> stringResource(R.string.agclio_chat_tool_input_mcp, toolCall.command)
                            else -> toolCall.command
                        }
                        if (!commandHasCodeBlock) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = if (isViewFile || isEditFile || isListDir || isReader) rememberLinkedOutput(commandPrefix.substringBefore('\n')) else androidx.compose.ui.text.AnnotatedString(commandPrefix.substringBefore('\n')),
                                    fontFamily = if (isMcp) FontFamily.Monospace else FontFamily.Default,
                                    style = AgclioDesign.typography.sectionTitle,
                                    color = if (technicalCommand) behaviorColor else MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.weight(1f)
                                )
                                if (toolCall.command.isNotBlank()) {
                                    MessageContentActionBar(text = toolCall.command, copyLabel = R.string.code_block_copy_code, fillWidth = false)
                                }
                            }
                        }

                        if (commandHasCodeBlock) {
                            CodeBlock(toolCall.command, language = toolCommandLanguage(toolCall.command, isBash), readOnly = true, plainText = !isBash)
                        }
                        val input = toolCall.inputRaw?.takeIf { it.isNotBlank() && it != toolCall.command }
                        if (input != null) {
                            Spacer(modifier = Modifier.height(AgclioDesign.spacing.xs))
                            var showInput by remember(toolCall.id) { mutableStateOf(false) }
                            com.agclio.ui.designsystem.DsDisclosureHeader(
                                title = stringResource(R.string.agclio_execution_tool_input),
                                expanded = showInput, onToggle = { showInput = !showInput }, compact = true
                            )
                            // ui-native: 聊天时间线工具调用卡片允许单层子级 inputRaw 展开
                            com.agclio.ui.designsystem.DsExpandableContent(showInput) {
                                val json = input.trimStart().let { it.startsWith("{") || it.startsWith("[") }
                                CodeBlock(input, language = if (json) "json" else "text", readOnly = true, plainText = !json)
                            }
                        }
                        distinctFilePaths.forEach { path ->
                            com.agclio.ui.designsystem.DsCompactRow(
                                title = path.substringAfterLast('/').ifBlank { path },
                                subtitle = toolCall.fileLineNumbers[path]?.let { "$path:$it" } ?: path,
                                titleColor = contentColors.linkMuted,
                                onClick = { links.onOpenFile(path) },
                                leading = { Icon(DsRoundedIcons.File, null, tint = contentColors.linkMuted, modifier = Modifier.size(DsRoundedIcons.fileTreeSize)) },
                                trailing = { Icon(DsRoundedIcons.Right, null, modifier = Modifier.size(DsRoundedIcons.popoverSize)) }
                            )
                        }
                        if (toolCall.output.isNotEmpty() || showEmptyOutputNotice) {
                            Spacer(Modifier.height(AgclioDesign.spacing.sm))
                            com.agclio.ui.designsystem.DsHairlineDivider()
                            Spacer(Modifier.height(AgclioDesign.spacing.sm))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(stringResource(R.string.agclio_execution_tool_output), style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                                if (toolCall.output.isNotBlank()) {
                                    MessageContentActionBar(text = toolCall.output,
                                        quoteText = if (!isImageOutput) "${toolCall.name}: ${toolCall.command}\n${toolCall.output}" else null,
                                        copyLabel = R.string.agent_tool_call_card_copy_output, fillWidth = false)
                                }
                            }
                            if (toolCall.output.isEmpty()) {
                                Text(
                                    text = emptyMessage,
                                    style = AgclioDesign.typography.codeBlock,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            } else {
                                val sourceLanguage = if (isViewFile) toolCall.filePaths.singleOrNull()?.let(CodeSyntax::fileLanguage) else null
                                if (sourceLanguage != null || toolCall.output.count { it == '\n' } >= CODE_PREVIEW_LINES || toolCall.output.length > 600) {
                                    CodeBlock(toolCall.output, language = sourceLanguage ?: "log", readOnly = true, plainText = sourceLanguage == null, showInlineCopy = false)
                                } else {
                                    androidx.compose.foundation.text.selection.SelectionContainer {
                                        Text(text = rememberLinkedOutput(toolCall.output), style = AgclioDesign.typography.codeBlock,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showFullScreenViewer && toolCall.output.isNotBlank()) {
        FullScreenImageDialog(
            imageUrl = toolCall.output,
            title = toolCall.command,
            onDismiss = { showFullScreenViewer = false }
        )
    }
}
