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
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Functions
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import ai.antigem.data.remote.HubMediaResolver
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

    var resolvedImageUri by remember(toolCall.output) {
        mutableStateOf(if (isImageOutput && toolCall.output.isNotBlank()) HubMediaResolver.getResolvedUriSync(context, toolCall.output) else "")
    }
    var isResolvingImage by remember(toolCall.output) {
        mutableStateOf(isImageOutput && toolCall.output.isNotBlank() && !HubMediaResolver.isLocalOrCached(context, toolCall.output))
    }
    var showFullScreenViewer by remember { mutableStateOf(false) }

    LaunchedEffect(toolCall.output, isImageOutput) {
        if (isImageOutput && toolCall.output.isNotBlank()) {
            if (!HubMediaResolver.isLocalOrCached(context, toolCall.output)) {
                isResolvingImage = true
                val res = HubMediaResolver.resolveMediaUri(context, toolCall.output)
                if (res.isNotBlank()) resolvedImageUri = res
                isResolvingImage = false
            } else {
                resolvedImageUri = HubMediaResolver.getResolvedUriSync(context, toolCall.output)
                isResolvingImage = false
            }
        }
    }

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
    val actionPrefix = when {
        isQueued -> "等待执行"
        isWaitingInput -> "等待回复"
        isPendingApproval && isMcp -> "批准 MCP："
        isPendingApproval -> "批准命令："
        isRunning && isSearch -> "正在搜索网页…"
        isRunning && isReader -> "正在抓取页面…"
        isRunning && isMath -> "正在计算数学…"
        isRunning && isViewFile -> "正在读取文件…"
        isRunning && isEditFile -> "正在编辑文件…"
        isRunning && isListDir -> "正在列出目录…"
        isRunning && (isFind || isGrep) -> "正在搜索代码…"
        isRunning && isGenImg -> "正在生成图片…"
        isRunning && isMcp -> "正在执行 MCP 工具…"
        isRunning && isSystemNotice -> "系统事件…"
        isRunning && runPhase == AgentRunPhase.TESTING_BUILDING -> "测试 / 构建"
        isRunning && isBash -> "执行命令"
        isRunning -> "执行工具"

        isSuccess && isSystemNotice -> "通知"
        isSuccess && isSearch -> "网页搜索"
        isSuccess && isReader -> "读取页面"
        isSuccess && isMath -> "已计算数学"
        isSuccess && isViewFile -> "读取文件"
        isSuccess && isEditFile -> "已编辑文件"
        isSuccess && isListDir -> "已列出目录"
        isSuccess && (isFind || isGrep) -> "已搜索代码"
        isSuccess && isGenImg -> "已生成图片"
        isSuccess && isMcp -> "MCP 工具"
        isSuccess && runPhase == AgentRunPhase.TESTING_BUILDING -> "已测试 / 构建"
        isSuccess && isBash -> "已执行命令"
        isSuccess -> "已执行工具"

        isCanceled -> "已取消"
        isTerminated -> "已停止：${runPhase.compactLabel()}"
        isRejected -> "已拒绝：${runPhase.compactLabel()}"
        isFailed -> "失败：${runPhase.compactLabel()}"
        else -> "工具："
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

    val rotation by AppMotion.disclosureRotation(isExpanded)

    val statusColor = contentColors.executionResultColor(visualState, behaviorColor, neutralColor)

    val attention = isPendingApproval || isWaitingInput || isTerminated || isRejected || isImageOutput
    val reportedTitle = toolCall.actionTitle?.trim()?.lineSequence()?.firstOrNull()?.takeIf { it.isNotBlank() }
    val locationSummary = toolCall.reportedLocationSummary()
    val semanticTitle = if (mode != ToolCallDetailMode.LOGS && !attention && !isFailed && !isCanceled && !isSystemNotice) {
        reportedTitle ?: locationSummary?.let { "$actionPrefix · $it" } ?: actionPrefix
    } else actionPrefix
    val highlighted = isPendingApproval || isWaitingInput || isImageOutput
    val container = if (highlighted) modifier
        .clip(RoundedCornerShape(AntiGemDesign.radii.cardGroup))
        .background(dsGroupedCardColor()) else modifier
    Column(container.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(AntiGemDesign.radii.sm))
                    .clickable { ToolCallExpansionCache.setExpanded(toolCall, !isExpanded, scope = expansionScope) }
                    .heightIn(min = if (highlighted) AntiGemDesign.sizes.touchTarget else AntiGemDesign.sizes.agentExecutionCompactRow)
                    .padding(horizontal = AntiGemDesign.spacing.sm, vertical = if (attention) AntiGemDesign.spacing.xxs else 0.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                val statusIcon = executionStateIcon(visualState)
                Box(Modifier.size(AntiGemDesign.iconSizes.sm), contentAlignment = Alignment.Center) {
                    if (isRunning) AgentWorkingGlyph(runPhase = runPhase)
                    else if (statusIcon != null) {
                        Icon(statusIcon, contentDescription = null, tint = statusColor)
                    }
                }

                Spacer(modifier = Modifier.width(AntiGemDesign.spacing.sm))

                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = semanticTitle,
                            modifier = Modifier.weight(1f, fill = false),
                            style = if (attention) AntiGemDesign.typography.sectionTitle else AntiGemDesign.typography.rowSubtitle,
                            color = actionColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (mode.showOutput && isRunning && toolCall.output.isNotBlank() && !isImageOutput) {
                            Spacer(Modifier.width(AntiGemDesign.spacing.xs))
                            Text("实时输出", style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        val cardDurationMs = toolCall.durationMs
                        if (cardDurationMs != null && cardDurationMs > 0) {
                            Spacer(modifier = Modifier.width(AntiGemDesign.spacing.xs))
                            Text(
                                text = formatDuration(cardDurationMs),
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f)
                            )
                        }
                        if (isTerminated) {
                            Spacer(modifier = Modifier.width(AntiGemDesign.spacing.xs))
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
                    val summary = if (isFailed && !isSystemNotice) "" else when (mode) {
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
                            reportedTitle != null && semanticTitle == reportedTitle -> locationSummary.orEmpty()
                            locationSummary != null && semanticTitle == actionPrefix -> locationSummary
                            toolCall.interactionType == "acp" && reportedTitle == null && genericToolTitle != null -> genericToolTitle
                            toolCall.toolType == ToolType.UNKNOWN && genericToolTitle != null -> genericToolTitle
                            else -> ""
                        }
                    }
                    if (summary.isNotBlank()) {
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = summary,
                            fontFamily = if (mode.showInput && !isSystemNotice && technicalCommand) FontFamily.Monospace else FontFamily.Default,
                            style = AntiGemDesign.typography.rowSubtitle,
                            color = if (mode.showInput && !isSystemNotice && technicalCommand) contentColors.inlineCodeMuted else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                // Pristine Circular Terminate (Stop) Button while Running
                if (isRunning && onTerminate != null && isBash) {
                    Spacer(modifier = Modifier.width(AntiGemDesign.spacing.sm))
                    DsIconButton(
                        icon = DsRoundedIcons.Stop,
                        label = stringResource(R.string.agent_tool_call_card_stop_command),
                        onClick = { onTerminate(toolCall) },
                        tint = contentColors.error,
                        iconSize = DsRoundedIcons.messageSize
                    )
                }

                Spacer(modifier = Modifier.width(AntiGemDesign.spacing.xs))
                Icon(
                    imageVector = DsRoundedIcons.Right,
                    contentDescription = if (isExpanded) stringResource(R.string.agent_tool_call_card_collapse) else stringResource(R.string.agent_tool_call_card_expand),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                    modifier = Modifier
                        .size(AntiGemDesign.sizes.agentExecutionIcon)
                        .rotate(rotation)
                )
            }

        // Always-visible Image Preview for Generate Image tool (once generated)
        if (mode.showOutput && isImageOutput && !isRunning && (toolCall.output.isNotBlank() || isSuccess)) {
            val displayUri = resolvedImageUri.ifBlank { toolCall.output }
            val coilData: Any? = remember(displayUri, resolvedImageUri) {
                    val memKey = HubMediaResolver.normalizeKey(toolCall.output)
                    val cachedBytes = HubMediaResolver.getImageBytes(memKey)
                    when {
                        cachedBytes != null -> cachedBytes
                        displayUri.startsWith("data:image/") -> {
                            try {
                                val b64 = displayUri.substringAfter("base64,")
                                if (b64.isNotBlank()) {
                                    android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
                                } else null
                            } catch (_: Exception) { displayUri }
                        }
                        displayUri.startsWith("file://") -> {
                            val f = java.io.File(displayUri.removePrefix("file://"))
                            if (f.exists() && f.canRead()) f else displayUri
                        }
                        displayUri.isNotBlank() -> {
                            val f = java.io.File(displayUri)
                            if (f.exists() && f.canRead()) f else displayUri
                        }
                        else -> null
                    }
                }
                Surface(
                    shape = RoundedCornerShape(AntiGemDesign.radii.sm),
                    color = dsGroupedCanvasColor(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = AntiGemDesign.spacing.md, top = AntiGemDesign.spacing.xs, bottom = AntiGemDesign.spacing.xs)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(AntiGemDesign.spacing.md),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(AntiGemDesign.radii.sm))
                                .background(dsGroupedCardColor())
                                .clickable {
                                    if (displayUri.isNotBlank()) showFullScreenViewer = true
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            if (isResolvingImage) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(180.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = stringResource(R.string.agent_tool_call_card_loading_image),
                                        style = AntiGemDesign.typography.rowSubtitle,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            } else {
                                AsyncImage(
                                    model = ImageRequest.Builder(context)
                                        .data(coilData)
                                        .crossfade(true)
                                        .build(),
                                    contentDescription = toolCall.command,
                                    contentScale = ContentScale.Fit,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 140.dp, max = 340.dp)
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(AntiGemDesign.spacing.xs))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = stringResource(R.string.agent_tool_call_card_tap_image_to_enlarge_double_tap_zoom),
                                style = AntiGemDesign.typography.rowSubtitle,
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
                                        imageSource = displayUri,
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
            Column {
                ai.antigem.ui.designsystem.DsHairlineDivider(
                    modifier = Modifier.padding(horizontal = AntiGemDesign.spacing.md)
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(AntiGemDesign.spacing.md)
                ) {
                    // Technical failure metadata belongs to the expanded detail, not the compact status row.
                    if (isFailed && !isSystemNotice && toolCall.name.isNotBlank()) {
                        Text(
                            text = toolCall.name,
                            style = AntiGemDesign.typography.rowSubtitle,
                            color = neutralColor,
                            fontFamily = FontFamily.Monospace
                        )
                        Spacer(Modifier.height(AntiGemDesign.spacing.xs))
                    }
                    val exitCode = toolCall.exitCode
                    if (exitCode != null && !state.isActive && !isRejected && !isCanceled && !isTerminated) {
                        Text(
                            text = stringResource(R.string.agent_tool_call_card_exit, exitCode.toString()),
                            style = MaterialTheme.typography.labelSmall,
                            color = if (exitCode == 0) neutralColor else contentColors.error
                        )
                        Spacer(Modifier.height(AntiGemDesign.spacing.xs))
                    }
                    // Use existing expanded content labels and code headers for actions, never an extra footer.
                    val commandHasCodeBlock = '\n' in toolCall.command || toolCall.command.length > 120
                    val commandPrefix = when {
                        !mode.showInput -> stringResource(R.string.agclio_execution_tool_output)
                        commandHasCodeBlock -> stringResource(R.string.agclio_execution_tool_input)
                        isSystemNotice -> "通知：${toolCall.command}"
                        isSearch -> "搜索词：\"${toolCall.command}\""
                        isReader -> "URL：${toolCall.command}"
                        isMath -> "CAS 表达式：${toolCall.command}"
                        isViewFile -> "文件：${toolCall.command}"
                        isEditFile -> "文件：${toolCall.command}"
                        isListDir -> "目录：${toolCall.command}"
                        isGrep -> "Grep：${toolCall.command}"
                        isFind -> "查找：${toolCall.command}"
                        isGenImg -> "提示词：${toolCall.command}"
                        isMcp -> "MCP：${toolCall.command}"
                        else -> if (isBash) "$ ${toolCall.command}" else toolCall.command
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = if (isViewFile || isEditFile || isListDir || isReader) rememberLinkedOutput(commandPrefix.substringBefore('\n')) else androidx.compose.ui.text.AnnotatedString(commandPrefix.substringBefore('\n')),
                            fontFamily = if (mode.showInput && (isBash || isMcp)) FontFamily.Monospace else FontFamily.Default,
                            style = AntiGemDesign.typography.sectionTitle,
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

                    if (mode.showInput) {
                        if (commandHasCodeBlock) {
                            CodeBlock(toolCall.command, language = toolCommandLanguage(toolCall.command, isBash), readOnly = true, plainText = !isBash)
                        }
                        Spacer(modifier = Modifier.height(AntiGemDesign.spacing.xs))
                        val input = toolCall.inputRaw?.takeIf { it.isNotBlank() && it != toolCall.command }
                        if (input != null) {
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
                        toolCall.filePaths.distinct().filter { it.isNotBlank() }.forEach { path ->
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
                    val showEmptyOutputNotice = state.isActive || isFailed || isPendingApproval || isWaitingInput || !mode.showInput
                    if (mode.showOutput && (toolCall.output.isNotEmpty() || showEmptyOutputNotice)) {
                        if (mode.showInput) {
                            Spacer(Modifier.height(AntiGemDesign.spacing.sm))
                            ai.antigem.ui.designsystem.DsHairlineDivider()
                            Spacer(Modifier.height(AntiGemDesign.spacing.sm))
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
                            val emptyMessage = when {
                                isQueued -> "等待执行"
                                isPendingApproval -> "等待审批"
                                isWaitingInput -> "等待回复"
                                isRunning -> "等待工具返回输出…"
                                isCanceled -> "已取消，未返回输出"
                                isTerminated -> "已停止，未返回输出"
                                isRejected -> "已拒绝，未返回输出"
                                isFailed -> "执行失败，未返回输出"
                                else -> "未返回输出"
                            }
                            Text(
                                text = emptyMessage,
                                style = AntiGemDesign.typography.codeBlock,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            val sourceLanguage = if (isViewFile) toolCall.filePaths.singleOrNull()?.let(CodeSyntax::fileLanguage) else null
                            if (sourceLanguage != null || toolCall.output.count { it == '\n' } >= CODE_PREVIEW_LINES || toolCall.output.length > 600) {
                                CodeBlock(toolCall.output, language = sourceLanguage ?: "log", readOnly = true, plainText = sourceLanguage == null, showInlineCopy = false)
                            } else {
                                androidx.compose.foundation.text.selection.SelectionContainer {
                                    Text(text = rememberLinkedOutput(toolCall.output), style = AntiGemDesign.typography.codeBlock,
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

    if (showFullScreenViewer) {
        val displayUri = resolvedImageUri.ifBlank { toolCall.output }
        FullScreenImageDialog(
            imageUrl = displayUri,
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
