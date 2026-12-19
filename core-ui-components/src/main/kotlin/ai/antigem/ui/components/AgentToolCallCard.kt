package ai.antigem.ui.components

import ai.antigem.theme.chatContentColors

import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsIconButton

import ai.antigem.theme.AppMotion

import ai.antigem.core.resources.R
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
import ai.antigem.data.remote.dto.AskQuestionResponseItemDto
import ai.antigem.domain.model.ToolCall
import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.ToolType
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.toSemanticCategory
import ai.antigem.theme.*
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsGroupedCanvasColor

/** Selects which parts of the same native tool call are presented. */
enum class ToolCallDetailMode(val showInput: Boolean, val showOutput: Boolean) {
    FULL(true, true), STEPS(true, false), LOGS(false, true)
}

/** Only explicit provider locations; never parse shell commands or stdout to infer files. */
internal fun ToolCall.reportedLocationSummary(): String? {
    val paths = filePaths.filter { it.isNotBlank() }.distinct()
    val path = paths.firstOrNull() ?: return null
    val name = path.substringAfterLast('/').ifBlank { path }
    val target = fileLineNumbers[path]?.let { "$name:$it" } ?: name
    return if (paths.size > 1) "$target +${paths.size - 1}" else target
}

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
    onSkipChoices: ((ToolCall, List<AskQuestionResponseItemDto>) -> Unit)? = null,
    detailMode: ToolCallDetailMode = ToolCallDetailMode.FULL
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

    val mode = if (isSystemNotice) ToolCallDetailMode.FULL else detailMode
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
    val expansionScope = if (mode == ToolCallDetailMode.FULL) "" else mode.name
    val defaultExpanded = mode == ToolCallDetailMode.LOGS ||
        (mode == ToolCallDetailMode.FULL && !isFailed && LocalChatDisplayMode.current == ai.antigem.domain.model.ChatDisplayMode.DETAILED)
    val isExpanded = ToolCallExpansionCache.isExpanded(toolCall, default = defaultExpanded, scope = expansionScope)
    val isSuccess = !isFailed && (state == ExecutionState.SUCCESS ||
        (state == ExecutionState.UNKNOWN && toolCall.exitCode == 0))

    val runPhase = AgentRunPhase.fromToolCategory(
        toolCall.toolType.toSemanticCategory(toolCall.name, toolCall.command)
    )
    val isObserve = isObserveToolCall(toolCall)
    val isSubagent = !isObserve && isSubagentToolCall(toolCall)
    val actionLabel = stringResource(when {
        isObserve -> R.string.agclio_chat_tool_action_background_observe
        isSubagent -> R.string.agclio_chat_tool_action_subagent
        isBash -> bashActionResource(toolCall.command, toolCall.name)
        isMcp -> R.string.agclio_chat_tool_action_mcp
        isEditFile -> R.string.agclio_chat_tool_action_edit
        isViewFile -> R.string.agclio_chat_tool_action_read
        isListDir -> R.string.agclio_chat_tool_action_directory_view
        isFind || isGrep -> R.string.agclio_chat_tool_action_code_search
        isSearch -> R.string.agclio_chat_tool_action_web_search
        isReader -> R.string.agclio_chat_tool_action_page_read
        isGenImg -> R.string.agclio_chat_tool_action_image_generation
        isMath -> R.string.agclio_chat_tool_action_calculation
        isSystemNotice -> R.string.agclio_chat_tool_action_system_event
        else -> R.string.agclio_chat_tool_action_tool
    })
    val actionPrefix = when {
        isQueued -> stringResource(R.string.agclio_execution_state_queued)
        isWaitingInput -> stringResource(R.string.agclio_execution_state_waiting_input)
        isPendingApproval && isMcp -> stringResource(R.string.agclio_chat_tool_approve_mcp)
        isPendingApproval -> stringResource(R.string.agclio_chat_tool_approve_command)
        isRunning && isObserve -> stringResource(R.string.agclio_chat_tool_action_background_observing)
        isSuccess && isObserve -> stringResource(R.string.agclio_chat_tool_action_background_observed)
        isRunning && isSystemNotice -> stringResource(R.string.agclio_chat_tool_action_system_event_in_progress)
        isSuccess && isSystemNotice -> stringResource(R.string.agclio_chat_tool_action_system_event_completed)
        isRunning -> stringResource(R.string.agclio_chat_tool_action_in_progress, actionLabel)
        isSuccess -> stringResource(R.string.agclio_chat_tool_action_completed, actionLabel)
        isCanceled -> stringResource(R.string.agclio_execution_state_canceled)
        isTerminated -> stringResource(R.string.agclio_chat_tool_action_terminated, stringResource(runPhase.compactLabelResource()))
        isRejected -> stringResource(R.string.agclio_chat_tool_action_rejected, stringResource(runPhase.compactLabelResource()))
        isFailed -> stringResource(R.string.agclio_chat_tool_action_failed, stringResource(runPhase.compactLabelResource()))
        else -> stringResource(R.string.agclio_chat_tool_generic_prefix)
    }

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
    val reportedTitle = toolCall.actionTitle?.trim()?.lineSequence()?.firstOrNull()?.takeIf { it.isNotBlank() }
    val locationSummary = toolCall.reportedLocationSummary()
    val semanticTitle = actionPrefix
    val highlighted = isPendingApproval || isWaitingInput || isImageOutput
    val container = if (highlighted) modifier
        .clip(RoundedCornerShape(AgclioDesign.radii.cardGroup))
        .background(dsGroupedCardColor()) else modifier
    Column(container.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                    .clickable { ToolCallExpansionCache.setExpanded(toolCall, !isExpanded, scope = expansionScope) }
                    .heightIn(min = if (highlighted) AgclioDesign.sizes.touchTarget else AgclioDesign.sizes.agentExecutionCompactRow)
                    .padding(horizontal = AgclioDesign.spacing.sm, vertical = if (attention) AgclioDesign.spacing.xxs else 0.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                val actionIcon = toolActionIcon(toolCall.toolType, isSystemNotice = isSystemNotice)
                val leadingIcon = when (visualState) {
                    ExecutionState.RUNNING, ExecutionState.SUCCESS -> actionIcon
                    else -> executionStateIcon(visualState) ?: actionIcon
                }
                Box(Modifier.size(AgclioDesign.sizes.agentExecutionIcon), contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = leadingIcon,
                        contentDescription = null,
                        tint = statusColor,
                        modifier = Modifier
                            .size(AgclioDesign.sizes.agentExecutionIcon)
                            .agentIconShimmer(active = isRunning && !LocalSuppressChildExecutionShimmer.current, color = statusColor)
                    )
                }

                Spacer(modifier = Modifier.width(AgclioDesign.spacing.sm))

                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = semanticTitle,
                            modifier = Modifier
                                .weight(1f, fill = false)
                                .agentLabelShimmer(
                                    active = isRunning && !LocalSuppressChildExecutionShimmer.current,
                                    color = actionColor
                                ),
                            style = if (attention) AgclioDesign.typography.sectionTitle else AgclioDesign.typography.rowSubtitle,
                            color = actionColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (mode.showOutput && isRunning && toolCall.output.isNotBlank() && !isImageOutput) {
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

                    val toolName = shortDiagnosticTitle(toolCall.name).orEmpty()
                    val commandTitle = shortDiagnosticTitle(toolCall.command)
                    val genericToolTitle = toolName.takeIf { it.isNotBlank() && it != "ACP" }
                    val summary = if (isFailed && !isSystemNotice) {
                        commandTitle ?: genericToolTitle.orEmpty()
                    } else when (mode) {
                        ToolCallDetailMode.LOGS -> toolName
                        ToolCallDetailMode.STEPS -> when {
                            isPendingApproval || isWaitingInput || isImageOutput -> commandTitle ?: toolName
                            reportedTitle != null && semanticTitle == reportedTitle -> locationSummary.orEmpty()
                            locationSummary != null && semanticTitle == actionPrefix -> locationSummary
                            toolCall.interactionType == "acp" && reportedTitle == null && genericToolTitle != null -> genericToolTitle
                            toolCall.toolType == ToolType.UNKNOWN && genericToolTitle != null -> genericToolTitle
                            else -> ""
                        }
                        ToolCallDetailMode.FULL -> when {
                            isSystemNotice -> shortDiagnosticTitle(toolCall.output) ?: commandTitle ?: toolName
                            attention -> commandTitle ?: toolName
                            else -> ""
                        }
                    }
                    if (summary.isNotBlank()) {
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = summary,
                            fontFamily = if (mode.showInput && !isSystemNotice && technicalCommand) FontFamily.Monospace else FontFamily.Default,
                            style = AgclioDesign.typography.rowSubtitle,
                            color = if (mode.showInput && !isSystemNotice && technicalCommand) contentColors.inlineCodeMuted else MaterialTheme.colorScheme.onSurfaceVariant,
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
        if (mode.showOutput && isImageOutput && !isRunning && (toolCall.output.isNotBlank() || isSuccess)) {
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
        ai.antigem.ui.designsystem.DsExpandableContent(isExpanded) {
            val exitCode = toolCall.exitCode
            val showNonZeroExit = exitCode != null && exitCode != 0 && !state.isActive && !isRejected && !isCanceled && !isTerminated
            val distinctFilePaths = toolCall.filePaths.distinct().filter { it.isNotBlank() }
            val useUnifiedBashBlock = isBash && mode.showInput
            val useCompactFileDetail = (isViewFile || isEditFile || isListDir) && mode.showInput && distinctFilePaths.isNotEmpty()
            val showEmptyOutputNotice = state.isActive || isFailed || isPendingApproval || isWaitingInput || !mode.showInput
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

            if (useUnifiedBashBlock) {
                ai.antigem.ui.designsystem.DsInsetBlock(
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
                                    text = "exit $exitCode",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = contentColors.error,
                                    modifier = Modifier.padding(top = 2.dp)
                                )
                            }
                            val copyPayload = buildString {
                                append(toolCall.command.trim())
                                if (mode.showOutput && toolCall.output.isNotBlank()) {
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
                        if (mode.showOutput && (toolCall.output.isNotEmpty() || showEmptyOutputNotice)) {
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
                    if (mode.showOutput && toolCall.output.isNotBlank()) {
                        ai.antigem.ui.designsystem.DsInsetBlock(modifier = Modifier.fillMaxWidth()) {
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
                    ai.antigem.ui.designsystem.DsHairlineDivider(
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
                        val hideRedundantCodeHeader = mode.showInput && commandHasCodeBlock
                        val commandPrefix = when {
                            !mode.showInput -> stringResource(R.string.agclio_execution_tool_output)
                            commandHasCodeBlock -> stringResource(R.string.agclio_execution_tool_input)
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
                        if (!hideRedundantCodeHeader) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = if (isViewFile || isEditFile || isListDir || isReader) rememberLinkedOutput(commandPrefix.substringBefore('\n')) else androidx.compose.ui.text.AnnotatedString(commandPrefix.substringBefore('\n')),
                                    fontFamily = if (mode.showInput && isMcp) FontFamily.Monospace else FontFamily.Default,
                                    style = AgclioDesign.typography.sectionTitle,
                                    color = if (mode.showInput && technicalCommand) behaviorColor else MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.weight(1f)
                                )
                                if (mode.showInput && toolCall.command.isNotBlank() && !commandHasCodeBlock) {
                                    MessageContentActionBar(text = toolCall.command, copyLabel = R.string.code_block_copy_code, fillWidth = false)
                                } else if (!mode.showInput && toolCall.output.isNotBlank()) {
                                    MessageContentActionBar(text = toolCall.output,
                                        quoteText = if (!isImageOutput) "${toolCall.name}: ${toolCall.command}\n${toolCall.output}" else null,
                                        copyLabel = R.string.agent_tool_call_card_copy_output, fillWidth = false)
                                }
                            }
                        }

                        if (mode.showInput) {
                            if (commandHasCodeBlock) {
                                CodeBlock(toolCall.command, language = toolCommandLanguage(toolCall.command, isBash), readOnly = true, plainText = !isBash)
                            }
                            val input = toolCall.inputRaw?.takeIf { it.isNotBlank() && it != toolCall.command }
                            if (input != null) {
                                Spacer(modifier = Modifier.height(AgclioDesign.spacing.xs))
                                var showInput by remember(toolCall.id) { mutableStateOf(false) }
                                ai.antigem.ui.designsystem.DsDisclosureHeader(
                                    title = stringResource(R.string.agclio_execution_tool_input),
                                    expanded = showInput, onToggle = { showInput = !showInput }, compact = true
                                )
                                ai.antigem.ui.designsystem.DsExpandableContent(showInput) {
                                    val json = input.trimStart().let { it.startsWith("{") || it.startsWith("[") }
                                    CodeBlock(input, language = if (json) "json" else "text", readOnly = true, plainText = !json)
                                }
                            }
                            distinctFilePaths.forEach { path ->
                                ai.antigem.ui.designsystem.DsCompactRow(
                                    title = path.substringAfterLast('/').ifBlank { path },
                                    subtitle = toolCall.fileLineNumbers[path]?.let { "$path:$it" } ?: path,
                                    titleColor = contentColors.linkMuted,
                                    onClick = { links.onOpenFile(path) },
                                    leading = { Icon(DsRoundedIcons.File, null, tint = contentColors.linkMuted, modifier = Modifier.size(DsRoundedIcons.fileTreeSize)) },
                                    trailing = { Icon(DsRoundedIcons.Right, null, modifier = Modifier.size(DsRoundedIcons.popoverSize)) }
                                )
                            }
                        }
                        if (mode.showOutput && (toolCall.output.isNotEmpty() || showEmptyOutputNotice)) {
                            if (mode.showInput) {
                                Spacer(Modifier.height(AgclioDesign.spacing.sm))
                                ai.antigem.ui.designsystem.DsHairlineDivider()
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

/** Keep shell wrappers intact; only explicit Python here-docs select Python syntax. */
internal fun toolCommandLanguage(command: String, shell: Boolean): String = when {
    !shell -> "text"
    Regex("""(?im)\bpython(?:3(?:\.\d+)?)?\s+(?:-\s*)?<<-?\s*['"]?\w+""").containsMatchIn(command) -> "python"
    else -> "bash"
}

private val OBSERVE_TOOL_NAMES = setOf(
    "command_status", "read_terminal", "bashoutput", "taskoutput",
    "monitor", "schedulewakeup", "sleep", "wait_agent", "wait"
)

private val SUBAGENT_TOOL_NAMES = setOf(
    "task", "agent", "spawn_agent", "invoke_subagent", "browser_subagent", "subagent"
)

fun isObserveToolCall(toolCall: ToolCall): Boolean {
    val name = toolCall.name.trim().lowercase()
    if (name in OBSERVE_TOOL_NAMES || name.contains("monitor") || name.contains("wakeup")) return true
    return toolCall.toolType == ToolType.BASH &&
        bashActionResource(toolCall.command, toolCall.name) == R.string.agclio_chat_tool_action_background_observe
}

fun isSubagentToolCall(toolCall: ToolCall): Boolean {
    val name = toolCall.name.trim().lowercase()
    return name in SUBAGENT_TOOL_NAMES || name.contains("subagent") || name.contains("collabagent")
}

/** Maps common shell commands to the shared, localized action description. */
fun bashActionResource(command: String, toolName: String = ""): Int {
    val normalizedTool = toolName.trim().lowercase()
    if (normalizedTool in OBSERVE_TOOL_NAMES || normalizedTool.contains("monitor") || normalizedTool.contains("wakeup")) {
        return R.string.agclio_chat_tool_action_background_observe
    }
    val firstLine = command.lineSequence()
        .map { it.trim() }
        .firstOrNull { it.isNotBlank() && !it.startsWith("#") }
        .orEmpty()
    if (firstLine.isBlank()) return R.string.agclio_chat_tool_action_command
    val core = firstLine
        .replace(Regex("""^(?:cd\s+\S+\s*&&\s*|set\s+-[a-zA-Z]+\s*&&\s*|export\s+\S+\s*&&\s*)+"""), "")
        .replace(Regex("""^(?:env\s+)?(?:[A-Za-z_][A-Za-z0-9_]*=\S+\s+)+"""), "")
        .replace(Regex("""^timeout\s+(?:--\S+\s+|-\S+\s+)*\S+\s+"""), "")
        .trim()
        .lowercase()
    return when {
        Regex("""^(sleep|watch|wait)\b""").containsMatchIn(core) ||
            core.startsWith("command status") ||
            Regex("""\btail\s+.*(-f|--follow)\b""").containsMatchIn(core) ||
            Regex("""\badb\s+logcat\b""").containsMatchIn(core) ||
            Regex("""\b(docker(?:\s+compose)?\s+logs|journalctl)\b.*(-f|--follow)""").containsMatchIn(core) ->
            R.string.agclio_chat_tool_action_background_observe
        Regex("""(^|\s)(\.?/?gradlew?|mvn|cargo\s+build|npm\s+run\s+build|yarn\s+build|pnpm\s+build|cmake|make|xcodebuild)\b""").containsMatchIn(core) &&
            !Regex("""\b(test|check|lint|ktlint)\b""").containsMatchIn(core) -> R.string.agclio_chat_tool_action_project_build
        Regex("""\b(pytest|jest|vitest|cargo\s+test|go\s+test|(?:npm|yarn|pnpm)\s+test|connectedandroidtest|testdebugunittest)\b""").containsMatchIn(core) ||
            (core.contains("gradle") && Regex("""\b(test|check)\b""").containsMatchIn(core)) -> R.string.agclio_chat_tool_action_test_run
        Regex("""^(npm|yarn|pnpm|pip|pip3|uv|brew|apt|apt-get|cargo)\s+(install|add|sync|update|upgrade)\b""").containsMatchIn(core) ->
            R.string.agclio_chat_tool_action_dependency_install
        Regex("""^git\s+push\b""").containsMatchIn(core) -> R.string.agclio_chat_tool_action_code_push
        Regex("""^git\s+(pull|fetch|clone)\b""").containsMatchIn(core) -> R.string.agclio_chat_tool_action_code_sync
        Regex("""^git\s+(commit|merge|rebase|cherry-pick|apply|format-patch)\b""").containsMatchIn(core) -> R.string.agclio_chat_tool_action_change_commit
        Regex("""^git\s+(status|diff|log|show|branch)\b""").containsMatchIn(core) ||
            Regex("""^(eslint|ktlint|detekt|ruff|mypy|tsc|prettier|checkstyle|flake8|golangci-lint)\b""").containsMatchIn(core) ||
            (core.contains("gradle") && Regex("""\b(lint|ktlint)\b""").containsMatchIn(core)) -> R.string.agclio_chat_tool_action_code_inspect
        Regex("""^(rg|grep|ag|ack|find|fd)\b""").containsMatchIn(core) -> R.string.agclio_chat_tool_action_code_search
        Regex("""^(cat|head|tail|nl|wc|stat|bat)\b""").containsMatchIn(core) ||
            Regex("""^sed\s+-n\b""").containsMatchIn(core) -> R.string.agclio_chat_tool_action_read
        Regex("""^(ls|ll|la|tree|du|pwd)\b""").containsMatchIn(core) -> R.string.agclio_chat_tool_action_directory_view
        Regex("""^adb\b""").containsMatchIn(core) -> R.string.agclio_chat_tool_action_device_debug
        Regex("""^(curl|wget|gh)\b""").containsMatchIn(core) -> R.string.agclio_chat_tool_action_network_request
        else -> R.string.agclio_chat_tool_action_command
    }
}
