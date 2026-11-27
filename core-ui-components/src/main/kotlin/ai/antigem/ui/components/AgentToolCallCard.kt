package ai.antigem.ui.components

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.theme.AppMotion
import ai.antigem.theme.LocalReducedMotion

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.animation.*
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.Reply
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
import ai.antigem.domain.model.ToolType
import ai.antigem.theme.*
import ai.antigem.ui.designsystem.dsGroupedCardColor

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
    val quoteHandler = LocalAgentQuoteHandler.current
    val isExpanded = ToolCallExpansionCache.isExpanded(toolCall, default = false)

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

    val isPendingApproval = toolCall.status == "PENDING_APPROVAL"
    val isRunning = toolCall.status == "RUNNING"
    val isTerminated = toolCall.status == "TERMINATED"
    val isRejected = toolCall.status == "REJECTED"
    val isSuccess = toolCall.status == "SUCCESS" || (toolCall.status != "FAILED" && !isTerminated && !isRejected && !isPendingApproval && toolCall.exitCode == 0)
    val isFailed = toolCall.status == "FAILED" || (toolCall.exitCode != null && toolCall.exitCode != 0 && !isTerminated && !isRejected)

    val actionPrefix = when {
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
        isRunning -> "正在 Termux 中执行…"

        isSuccess && isSystemNotice -> "系统："
        isSuccess && isSearch -> "网页搜索"
        isSuccess && isReader -> "读取页面"
        isSuccess && isMath -> "已计算数学"
        isSuccess && isViewFile -> "读取文件"
        isSuccess && isEditFile -> "已编辑文件"
        isSuccess && isListDir -> "已列出目录"
        isSuccess && (isFind || isGrep) -> "已搜索代码"
        isSuccess && isGenImg -> "已生成图片"
        isSuccess && isMcp -> "MCP 工具"
        isSuccess -> "已运行 bash"

        isTerminated -> "已停止："
        isRejected -> "已拒绝："
        isFailed -> "失败："
        else -> "工具："
    }

    val actionColor = when {
        isPendingApproval -> AppColors.warning
        isRunning -> MaterialTheme.colorScheme.onSurfaceVariant
        isSuccess -> MaterialTheme.colorScheme.onSurface
        isTerminated || isFailed -> AppColors.danger
        isRejected -> MaterialTheme.colorScheme.onSurfaceVariant
        else -> MaterialTheme.colorScheme.onSurface
    }

    val reducedMotion = LocalReducedMotion.current
    val rotation by animateFloatAsState(
        targetValue = if (isExpanded) 90f else 0f,
        animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion),
        label = "tool_chevron_rotation"
    )

    val dotColor = when {
        isPendingApproval -> AppColors.warning
        isRunning -> MaterialTheme.colorScheme.onSurface
        isTerminated || isFailed -> AppColors.danger
        isRejected -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
        else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp)
    ) {
        // Unified 16dp soft surface card with hairline border
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = dsGroupedCardColor(),
            border = BorderStroke(
                AntiGemDesign.borders.hairline,
                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
            ),
            tonalElevation = 0.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { ToolCallExpansionCache.setExpanded(toolCall, !isExpanded) }
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(dotColor)
                )

                Spacer(modifier = Modifier.width(10.dp))

                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = actionPrefix,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            color = if (isFailed || isTerminated) ai.antigem.theme.AppColors.danger else MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        val cardDurationMs = toolCall.durationMs
                        if (cardDurationMs != null && cardDurationMs > 0) {
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = formatDuration(cardDurationMs),
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f)
                            )
                        }
                        if (isTerminated) {
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = stringResource(R.string.agent_tool_call_card_stopped),
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.Medium,
                                color = ai.antigem.theme.AppColors.danger
                            )
                        } else if (toolCall.exitCode != null && toolCall.exitCode != 0 && !isRunning && !isPendingApproval && !isRejected) {
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = stringResource(R.string.agent_tool_call_card_exit, toolCall.exitCode.toString()),
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.Medium,
                                color = ai.antigem.theme.AppColors.danger
                            )
                        }
                    }

                    if (toolCall.command.isNotBlank()) {
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = toolCall.command,
                            fontFamily = if (isBash || isMcp || isViewFile || isEditFile) FontFamily.Monospace else FontFamily.Default,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Normal,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                // Pristine Circular Terminate (Stop) Button while Running
                if (isRunning && onTerminate != null && isBash) {
                    Spacer(modifier = Modifier.width(8.dp))
                    Box(
                        modifier = Modifier
                            .size(24.dp)
                            .clip(CircleShape)
                            .background(ai.antigem.theme.AppColors.danger.copy(alpha = 0.16f))
                            .clickable(
                                role = androidx.compose.ui.semantics.Role.Button,
                                onClick = { onTerminate(toolCall) }
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = DsRoundedIcons.Stop,
                            contentDescription = stringResource(R.string.agent_tool_call_card_stop_command),
                            tint = ai.antigem.theme.AppColors.danger,
                            modifier = Modifier.size(13.dp)
                        )
                    }
                }

                Spacer(modifier = Modifier.width(6.dp))
                Icon(
                    imageVector = DsRoundedIcons.Right,
                    contentDescription = if (isExpanded) stringResource(R.string.agent_tool_call_card_collapse) else stringResource(R.string.agent_tool_call_card_expand),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                    modifier = Modifier
                        .size(16.dp)
                        .rotate(rotation)
                )
            }
        }

        // Always-visible Image Preview for Generate Image tool (once generated)
        if (isImageOutput && !isRunning && (toolCall.output.isNotBlank() || isSuccess)) {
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
                    shape = RoundedCornerShape(8.dp),
                    color = ai.antigem.theme.AppColors.terminalBg,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, top = 4.dp, bottom = 4.dp)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(10.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(ai.antigem.theme.AppColors.editorBg)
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
                                        fontSize = 12.sp,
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

                        Spacer(modifier = Modifier.height(6.dp))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = stringResource(R.string.agent_tool_call_card_tap_image_to_enlarge_double_tap_zoom),
                                fontSize = 11.sp,
                                color = Color.Gray,
                                modifier = Modifier.weight(1f)
                            )

                            IconButton(
                                onClick = { showFullScreenViewer = true },
                                modifier = Modifier.size(26.dp)
                            ) {
                                Icon(
                                    imageVector = DsRoundedIcons.Fullscreen,
                                    contentDescription = stringResource(R.string.agent_tool_call_card_full_view),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(16.dp)
                                )
                            }

                            val snackbarHostState = LocalSnackbarHostState.current
                            val coroutineScope = rememberCoroutineScope()
                            IconButton(
                                onClick = {
                                    ImageDownloadHelper.downloadImage(
                                        context = context,
                                        imageSource = displayUri,
                                        title = toolCall.command,
                                        coroutineScope = coroutineScope,
                                        snackbarHostState = snackbarHostState
                                    )
                                },
                                modifier = Modifier.size(26.dp)
                            ) {
                                Icon(
                                    imageVector = DsRoundedIcons.Download,
                                    contentDescription = stringResource(R.string.agent_tool_call_card_download_image),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }
                }
            }

        // Expanded Terminal / Tool Output
        AnimatedVisibility(
            visible = isExpanded,
            enter = AppMotion.Transitions.expand(reducedMotion),
            exit = AppMotion.Transitions.collapse(reducedMotion)
        ) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = ai.antigem.theme.AppColors.terminalBg,
                border = BorderStroke(
                    AntiGemDesign.borders.hairline,
                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp, bottom = 2.dp)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(10.dp)
                ) {
                    // Command Bar with copy
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val commandPrefix = when {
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
                        Text(
                            text = commandPrefix,
                            fontFamily = if (isBash || isMcp) FontFamily.Monospace else FontFamily.Default,
                            fontWeight = FontWeight.Bold,
                            fontSize = 11.5.sp,
                            color = AppColors.primary,
                            modifier = Modifier.weight(1f)
                        )

                        val headerDurationMs = toolCall.durationMs
                        if (headerDurationMs != null && headerDurationMs > 0) {
                            Text(
                                text = "⏱️ ${formatDuration(headerDurationMs)}",
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                                modifier = Modifier.padding(horizontal = 6.dp)
                            )
                        }

                        if (quoteHandler != null && toolCall.output.isNotBlank() && !isImageOutput) {
                            ai.antigem.ui.designsystem.DsIconButton(
                                icon = Icons.AutoMirrored.Filled.Reply,
                                label = stringResource(R.string.agclio_gesture_quote),
                                onClick = { quoteHandler("${toolCall.name}: ${toolCall.command}\n${toolCall.output}") },
                                modifier = Modifier.size(32.dp), iconSize = 16.dp
                            )
                        }
                        IconButton(
                            onClick = {
                                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                val clip = ClipData.newPlainText("Tool Output", toolCall.output)
                                clipboard.setPrimaryClip(clip)
                                AppToastHelper.showToast("输出已复制", ChatToastType.SUCCESS)
                            },
                            modifier = Modifier.size(24.dp)
                        ) {
                            Icon(
                                imageVector = DsRoundedIcons.Copy,
                                contentDescription = stringResource(R.string.agent_tool_call_card_copy_output),
                                tint = Color.Gray,
                                modifier = Modifier.size(13.dp)
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(6.dp))
                    val input = toolCall.inputRaw?.takeIf { it.isNotBlank() && it != toolCall.command }
                    if (input != null) {
                        var showInput by remember(toolCall.id) { mutableStateOf(false) }
                        ai.antigem.ui.designsystem.DsDisclosureHeader(
                            title = stringResource(R.string.agclio_execution_tool_input),
                            expanded = showInput, onToggle = { showInput = !showInput }, compact = true
                        )
                        ai.antigem.ui.designsystem.DsExpandableContent(showInput) {
                            androidx.compose.foundation.text.selection.SelectionContainer {
                                Text(input, fontFamily = FontFamily.Monospace,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = AppColors.editorText,
                                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()))
                            }
                        }
                    }
                    toolCall.filePaths.distinct().filter { it.isNotBlank() }.forEach { path ->
                        ai.antigem.ui.designsystem.DsCompactRow(
                            title = path.substringAfterLast('/').ifBlank { path },
                            subtitle = path,
                            onClick = { links.onOpenFile(path) },
                            leading = { Icon(DsRoundedIcons.File, null) },
                            trailing = { Icon(DsRoundedIcons.Right, null) }
                        )
                    }
                    Text(stringResource(R.string.agclio_execution_tool_output), style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (toolCall.output.isEmpty()) {
                        val emptyMessage = when {
                            isRunning && isViewFile -> "正在读取文件内容…"
                            isRunning && isEditFile -> "正在应用文件修改…"
                            isRunning && isListDir -> "正在扫描目录…"
                            isRunning && (isFind || isGrep) -> "Searching..."
                            isRunning && isGenImg -> "正在生成图片…"
                            isRunning && isMcp -> "正在执行 MCP 工具…"
                            isRunning && isBash -> "正在 Termux 中运行…"
                            isRunning -> "Processing..."
                            isPendingApproval -> "(Waiting for approval)"
                            isViewFile -> "(File inspected by model)"
                            isEditFile -> "(File modification completed)"
                            isListDir -> "(Directory contents scanned)"
                            isFind || isGrep -> "(Search completed - no output)"
                            isGenImg -> "(Image generation completed)"
                            isMcp -> "(MCP tool executed - no output)"
                            else -> "(No output returned)"
                        }
                        Text(
                            text = emptyMessage,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            color = Color.Gray
                        )
                    } else {
                        Text(
                            text = toolCall.output,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            lineHeight = 16.sp,
                            color = ai.antigem.theme.AppColors.editorText,
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState())
                        )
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
