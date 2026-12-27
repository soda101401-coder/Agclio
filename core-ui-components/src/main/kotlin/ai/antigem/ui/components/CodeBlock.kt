package ai.antigem.ui.components

import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsTopBarIconButton
import ai.antigem.ui.designsystem.DsPageFrame
import ai.antigem.ui.designsystem.DsTopBar
import ai.antigem.ui.designsystem.DsTopBarActionCapsule
import ai.antigem.ui.designsystem.DsTopBarCapsuleAction
import ai.antigem.ui.designsystem.LocalPageHeaderHeight

import ai.antigem.core.resources.R
import ai.antigem.ui.designsystem.DsFullScreenDialog
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsIconKind
import androidx.compose.animation.animateContentSize
import androidx.compose.ui.res.stringResource
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.webkit.WebView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import ai.antigem.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun CodeBlock(
    code: String,
    language: String = "",
    modifier: Modifier = Modifier,
    readOnly: Boolean = false,
    plainText: Boolean = false,
    showInlineCopy: Boolean = true
) {
    val context = LocalContext.current
    val isDark = isAppInDarkTheme()
    val chatStyle = LocalChatVisualStyle.current.tokens()
    val shape = RoundedCornerShape(AgclioDesign.radii.md)
    val borderAlpha = chatStyle?.codeBorder ?: 0.10f
    var isCopied by remember { mutableStateOf(false) }
    var selectedTab by remember { mutableStateOf(0) } // 0 = Code, 1 = Preview
    var reloadKey by remember { mutableStateOf(0) }
    var isFullscreen by remember { mutableStateOf(false) }

    val stablePrefix = remember(code) {
        val endIdx = code.indexOf('\n').let { if (it in 0..120) it else minOf(code.length, 120) }
        code.substring(0, endIdx)
    }
    val codeKey = remember(stablePrefix, language) {
        "${stablePrefix.hashCode()}_${language}"
    }
    var isExpanded by remember(codeKey) {
        mutableStateOf(CodeBlockExpansionCache.isExpanded(codeKey, default = false))
    }
    val isPreviewable = remember(code, language, readOnly) {
        !readOnly && isPreviewableCode(code, language)
    }
    val previewCache = LocalChatWebViewCache.current
    val previewSlot = keptWebViewSlot("code_preview_$codeKey")
    val previewSession = remember(isPreviewable, context, previewCache, previewSlot) {
        if (isPreviewable) InteractiveWebPreviewSession(context, previewCache, previewSlot) else null
    }
    val layerController = rememberHtmlLayerEditorController()
    DisposableEffect(previewSession) {
        onDispose {
            layerController.clearHost()
            previewSession?.close()
        }
    }
    val openFullscreen = {
        previewSession?.fullscreen = true
        isFullscreen = true
    }
    val closeFullscreen = {
        layerController.setEditMode(false)
        previewSession?.fullscreen = false
        isFullscreen = false
    }
    val toggleExpand = {
        if (readOnly) openFullscreen() else {
            val next = !isExpanded
            isExpanded = next
            CodeBlockExpansionCache.setExpanded(codeKey, next)
        }
    }

    val palette = remember(isDark, chatStyle) { SyntaxPalette.current() }
    val cachedCode = if (readOnly) {
        val rawSummary = remember(code) { summarizeCode(AnnotatedString(code)) }
        val visibleCode = if (isFullscreen) code else rawSummary.previewText.text
        val fileLinkHandler = LocalFileLinkHandler.current
        val linkColor = chatContentColors().linkMuted
        val cacheKeyLang = if (plainText) "__linked_output__" else language
        val syncHit = remember(visibleCode, cacheKeyLang, palette, plainText, fileLinkHandler, linkColor) {
            if (plainText) {
                CodeBlockCache.peekLinked(visibleCode, fileLinkHandler, linkColor)
            } else {
                CodeBlockCache.peek(visibleCode, language, palette)
            }
        }
        val plainFallback = remember(visibleCode, rawSummary.lineCount, rawSummary.isLongCode) {
            summarizeCode(AnnotatedString(visibleCode)).copy(
                lineCount = rawSummary.lineCount,
                isLongCode = rawSummary.isLongCode
            )
        }
        val asyncReadOnly by produceState(
            initialValue = syncHit ?: plainFallback,
            visibleCode, language, palette, plainText, fileLinkHandler, linkColor, rawSummary.lineCount, rawSummary.isLongCode
        ) {
            val hit = if (plainText) {
                CodeBlockCache.peekLinked(visibleCode, fileLinkHandler, linkColor)
            } else {
                CodeBlockCache.peek(visibleCode, language, palette)
            }
            if (hit != null) {
                value = hit.copy(lineCount = rawSummary.lineCount, isLongCode = rawSummary.isLongCode)
            } else {
                val computed = withContext(Dispatchers.Default) {
                    val formatted = if (plainText) {
                        linkifyOutput(visibleCode, fileLinkHandler, linkColor)
                    } else {
                        highlightSourceCode(visibleCode, language, palette)
                    }
                    summarizeCode(formatted).copy(lineCount = rawSummary.lineCount, isLongCode = rawSummary.isLongCode)
                }
                value = computed
                if (plainText) {
                    CodeBlockCache.putLinked(visibleCode, fileLinkHandler, linkColor, computed)
                } else {
                    CodeBlockCache.put(visibleCode, language, palette, computed)
                }
            }
        }
        (syncHit ?: asyncReadOnly).copy(lineCount = rawSummary.lineCount, isLongCode = rawSummary.isLongCode)
    } else {
        val syncHit = remember(code, language, palette) { CodeBlockCache.peek(code, language, palette) }
        val latestCode by rememberUpdatedState(code)
        val asyncCode by produceState(
            syncHit ?: remember { summarizeCode(AnnotatedString(code)) },
            language,
            palette
        ) {
            var cacheJob: Job? = null
            snapshotFlow { latestCode }
                .conflate()
                .collect { targetCode ->
                    cacheJob?.cancel()
                    val hit = CodeBlockCache.peek(targetCode, language, palette)
                    if (hit != null) {
                        value = hit
                    } else {
                        val computed = withContext(Dispatchers.Default) {
                            summarizeCode(highlightSourceCode(targetCode, language, palette))
                        }
                        value = computed
                        // Persist only after streaming stabilizes to avoid thrashing the LRU cache.
                        cacheJob = launch {
                            delay(250L)
                            CodeBlockCache.put(targetCode, language, palette, computed)
                        }
                    }
                }
        }
        syncHit ?: asyncCode
    }
    val lineCount = cachedCode.lineCount
    val isLongCode = cachedCode.isLongCode

    val isShellCode = remember(language, readOnly) {
        !readOnly && language.lowercase().trim() in setOf("bash", "sh", "shell", "zsh", "console", "shellsession", "terminal")
    }
    var showRunDialog by remember { mutableStateOf(false) }

    LaunchedEffect(isCopied) {
        if (isCopied) {
            delay(2500)
            isCopied = false
        }
    }



    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = AgclioDesign.spacing.sm)
            .clip(shape)
            .background(AppColors.codeBg)
            .then(if (borderAlpha > 0f) Modifier.border(AgclioDesign.borders.hairline, AppColors.codeText.copy(alpha = borderAlpha), shape) else Modifier)
    ) {
        // Header Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(AppColors.codeBg.copy(alpha = 0.95f))
                .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.xs),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Language Badge + Line count
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
            ) {
                Text(
                    text = language.ifEmpty { "code" }.uppercase(),
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Bold,
                    color = AppColors.codeText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                if (lineCount > 1) {
                    Text(
                        text = stringResource(R.string.code_block_lines, lineCount.toString()),
                        fontSize = 10.5.sp,
                        color = AppColors.codeText.copy(alpha = 0.7f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Spacer(modifier = Modifier.width(AgclioDesign.spacing.xs))

            // Interactive Switcher: [Code | Preview] when previewable
            if (isPreviewable) {
                CodePreviewSelector(
                    selected = selectedTab,
                    onSelect = { selectedTab = it },
                    onCodeSurface = true
                )

                Spacer(modifier = Modifier.width(6.dp))

                // In Preview Mode: Reload button
                if (selectedTab == 1) {
                    DsIconButton(
                        icon = DsRoundedIcons.Refresh,
                        label = stringResource(R.string.code_block_reload_preview),
                        onClick = { reloadKey++ },
                        tint = AppColors.codeText.copy(alpha = 0.7f),
                        iconSize = DsRoundedIcons.messageSize,
                        modifier = Modifier.size(28.dp)
                    )
                }
            }

            // Fullscreen Button (always present for all code blocks and preview modes)
            DsIconButton(
                icon = DsRoundedIcons.Fullscreen,
                label = stringResource(R.string.code_block_fullscreen),
                onClick = openFullscreen,
                tint = AppColors.codeText.copy(alpha = 0.7f),
                iconSize = DsRoundedIcons.messageSize,
                modifier = Modifier.size(28.dp)
            )

            // Expand / Collapse toggle for long code
            if (isLongCode && selectedTab == 0 && !readOnly) {
                DsIconButton(
                    icon = if (isExpanded) DsRoundedIcons.Up else DsRoundedIcons.Down,
                    label = if (isExpanded) stringResource(R.string.code_block_collapse_code_block) else stringResource(R.string.code_block_expand_full_height),
                    onClick = { toggleExpand() },
                    tint = if (isExpanded) AppColors.codeText else AppColors.codeText.copy(alpha = 0.7f),
                    iconSize = DsRoundedIcons.messageSize,
                    modifier = Modifier.size(28.dp)
                )
            }

            // Execution details can provide one shared copy action below their content.
            if (showInlineCopy) DsIconButton(
                icon = if (isCopied) DsRoundedIcons.Check else DsIconKind.Copy.vector,
                label = if (isCopied) stringResource(R.string.code_block_copied) else stringResource(R.string.code_block_copy_code),
                onClick = {
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    val clip = ClipData.newPlainText("Copied Code", code)
                    clipboard.setPrimaryClip(clip)
                    isCopied = true
                    AppToastHelper.showToast("代码已复制到剪贴板", ChatToastType.SUCCESS)
                },
                tint = if (isCopied) QuotaGreen else AppColors.codeText.copy(alpha = 0.7f),
                iconSize = DsRoundedIcons.messageSize,
                modifier = Modifier.size(28.dp)
            )

            // Run Button (shell code only): edit the command, then run it in a terminal over the chat
            if (isShellCode) {
                DsIconButton(
                    icon = DsRoundedIcons.Play,
                    label = stringResource(R.string.chat_command_run_dialog_run_in_terminal),
                    onClick = { showRunDialog = true },
                    tint = AppColors.codeText,
                    iconSize = DsRoundedIcons.messageSize,
                    modifier = Modifier.size(28.dp)
                )
            }
        }

        DsHairlineDivider(color = AppColors.codeText.copy(alpha = 0.08f))

        // Body Content (keep AndroidView(WebView) out of AnimatedContent)
        val activeTab = if (isPreviewable) selectedTab else 0
        if (activeTab == 1 && isPreviewable && previewSession != null) {
            // Live Interactive Preview Runner
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 220.dp, max = 450.dp)
                    .background(MaterialTheme.colorScheme.surface)
            ) {
                HtmlPreviewWebView(
                    session = previewSession,
                    code = code,
                    isDark = isDark,
                    reloadKey = reloadKey,
                    fill = false,
                    active = !isFullscreen,
                    controller = layerController
                )
            }
        } else {
            // Ultra-fast windowed syntax-highlighted code rendering (0.5ms layout, zero frame drops)
            val displayText = if ((!readOnly && isExpanded) || !isLongCode) cachedCode.fullText else cachedCode.previewText
            val horizontalScroll = rememberScrollState()

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .animateContentSize(AppMotion.Springs.disclosureSize(AgclioDesign.reducedMotion))
            ) {
            Row(modifier = Modifier.fillMaxWidth()) {
                // Line numbers are presentation only, outside the code selection and clipboard.
                if ((!plainText && readOnly) || chatStyle?.technicalGrid == true) {
                    val numbers = remember(displayText) {
                        (1..(displayText.text.count { it == '\n' } + 1)).joinToString("\n")
                    }
                    Text(
                        text = numbers,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.5.sp,
                        lineHeight = 19.sp,
                        textAlign = TextAlign.End,
                        softWrap = false,
                        color = AppColors.codeText.copy(alpha = 0.45f),
                        modifier = Modifier.padding(start = 10.dp, end = 4.dp, top = 12.dp, bottom = 12.dp)
                    )
                }
                // Rebuilt on expand/collapse so a live selection can't point at swapped-out text
                key(isExpanded) {
                    androidx.compose.foundation.text.selection.SelectionContainer(modifier = Modifier.weight(1f)) {
                        Text(
                            text = displayText,
                            color = AppColors.codeText,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.5.sp,
                            lineHeight = 19.sp,
                            softWrap = false,
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(horizontalScroll)
                                .padding(horizontal = 14.dp, vertical = 12.dp)
                        )
                    }
                }
            }

            // Subtle Expand/Collapse footer for long code blocks
            if (isLongCode) {
                val footerTextColor = AppColors.current.codeText.copy(alpha = 0.78f)
                DsHairlineDivider(color = AppColors.current.codeText.copy(alpha = 0.08f))
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { toggleExpand() },
                    color = AppColors.current.codeBg.copy(alpha = 0.85f)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 7.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val hiddenLines = (lineCount - CODE_PREVIEW_LINES).coerceAtLeast(1)
                        Text(
                            text = if (isExpanded && !readOnly) stringResource(R.string.code_block_collapse_code_block_2) else stringResource(R.string.code_block_show_all_lines_more, lineCount.toString(), hiddenLines.toString()),
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = footerTextColor
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Icon(
                            imageVector = if (isExpanded && !readOnly) DsRoundedIcons.Up else DsRoundedIcons.Down,
                            contentDescription = null,
                            tint = footerTextColor,
                            modifier = Modifier.size(14.dp)
                        )
                    }
                }
            }
            }
        }
    }

    // Fullscreen Code & Interactive Artifact Modal
    if (showRunDialog) {
        CodeBlockHooks.commandRunDialog?.invoke(
            code.trimEnd().lines().joinToString("\n") { it.removePrefix("$ ") }
        ) { showRunDialog = false }
    }

    if (isFullscreen) {
        DsFullScreenDialog(
            onDismissRequest = closeFullscreen,
            systemBarSurfaceColor = MaterialTheme.colorScheme.background
        ) {
            val studioScope = rememberCoroutineScope()
            var showExportSheet by remember { mutableStateOf(false) }

            LaunchedEffect(selectedTab) {
                if (selectedTab != 1) {
                    layerController.setEditMode(false)
                    showExportSheet = false
                }
            }

            DsPageFrame(
                containerColor = MaterialTheme.colorScheme.background,
                overlayHeader = true,
                header = {
                    DsTopBar(
                        title = if (selectedTab == 1 && isPreviewable) {
                            stringResource(R.string.code_block_preview, language.uppercase())
                        } else {
                            language.ifEmpty { "Code" }.uppercase()
                        },
                        navigationIcon = DsRoundedIcons.Close,
                        navigationDescription = stringResource(R.string.accounts_ui_close),
                        onNavigateBack = closeFullscreen,
                        centerContent = if (isPreviewable) {
                            {
                                CodePreviewSelector(
                                    selected = selectedTab,
                                    onSelect = { selectedTab = it },
                                    onCodeSurface = false
                                )
                            }
                        } else null,
                        containerColor = MaterialTheme.colorScheme.background,
                        actions = {
                            var modalCopied by remember { mutableStateOf(false) }
                            LaunchedEffect(modalCopied) {
                                if (modalCopied) {
                                    delay(2000)
                                    modalCopied = false
                                }
                            }
                            val copyCode: () -> Unit = {
                                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                val clip = ClipData.newPlainText("Copied Code", code)
                                clipboard.setPrimaryClip(clip)
                                modalCopied = true
                                AppToastHelper.showToast("代码已复制到剪贴板", ChatToastType.SUCCESS)
                            }
                            val copyDesc = stringResource(R.string.code_block_copy_code)
                            val copyTint = if (modalCopied) QuotaGreen else MaterialTheme.colorScheme.onSurface
                            val copyIcon = if (modalCopied) DsRoundedIcons.Check else DsIconKind.Copy.vector

                            if (isPreviewable && selectedTab == 1) {
                                val layersDesc = stringResource(R.string.code_block_studio_layers_action)
                                val exportDesc = stringResource(R.string.code_block_studio_export_action)
                                val reloadDesc = stringResource(R.string.browser_screen_reload)
                                val layersTint = if (layerController.editMode) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                }
                                DsTopBarActionCapsule(
                                    actions = listOf(
                                        DsTopBarCapsuleAction(
                                            icon = DsRoundedIcons.Runtime,
                                            contentDescription = layersDesc,
                                            tint = layersTint,
                                            onClick = {
                                                val enabled = layerController.toggleEditMode()
                                                if (enabled) {
                                                    AppToastHelper.showToast(
                                                        context.getString(R.string.code_block_studio_edit_enabled_toast),
                                                        ChatToastType.INFO
                                                    )
                                                }
                                            }
                                        ),
                                        DsTopBarCapsuleAction(
                                            icon = DsRoundedIcons.Upload,
                                            contentDescription = exportDesc,
                                            onClick = { showExportSheet = true }
                                        ),
                                        DsTopBarCapsuleAction(
                                            icon = DsRoundedIcons.Refresh,
                                            contentDescription = reloadDesc,
                                            onClick = { reloadKey++ }
                                        )
                                    )
                                )
                            } else {
                                DsTopBarIconButton(
                                    icon = copyIcon,
                                    contentDescription = copyDesc,
                                    onClick = copyCode,
                                    contentColor = copyTint
                                )
                            }
                        }
                    )
                }
            ) {
                val headerHeight = LocalPageHeaderHeight.current
                val fullscreenTab = if (isPreviewable) selectedTab else 0
                if (fullscreenTab == 1 && isPreviewable && previewSession != null) {
                    // Fullscreen WebView preview with lightweight layer editor dock
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(top = headerHeight)
                            .background(MaterialTheme.colorScheme.surface)
                    ) {
                        HtmlPreviewWebView(
                            session = previewSession,
                            code = code,
                            isDark = isDark,
                            reloadKey = reloadKey,
                            fill = true,
                            controller = layerController
                        )
                        HtmlLayerEditDock(
                            controller = layerController,
                            modifier = Modifier.align(Alignment.BottomCenter)
                        )
                    }
                    if (showExportSheet) {
                        HtmlPreviewExportSheet(
                            onDismiss = { showExportSheet = false },
                            onExportPng = {
                                showExportSheet = false
                                studioScope.launch {
                                    layerController.exportPngToGallery(context).fold(
                                        onSuccess = {
                                            AppToastHelper.showToast(
                                                context.getString(R.string.code_block_studio_png_saved),
                                                ChatToastType.SUCCESS
                                            )
                                        },
                                        onFailure = {
                                            AppToastHelper.showToast(
                                                context.getString(R.string.code_block_studio_png_failed),
                                                ChatToastType.ERROR
                                            )
                                        }
                                    )
                                }
                            },
                            onExportPdf = {
                                showExportSheet = false
                                val jobTitle = context.getString(R.string.code_block_studio_pdf_job_title)
                                layerController.printToPdf(context, jobTitle).onFailure {
                                    AppToastHelper.showToast(
                                        context.getString(R.string.code_block_studio_pdf_failed),
                                        ChatToastType.ERROR
                                    )
                                }
                            },
                            onCopyHtml = {
                                showExportSheet = false
                                studioScope.launch {
                                    val exported = layerController.exportCurrentHtml(code)
                                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    clipboard.setPrimaryClip(ClipData.newPlainText("HTML Preview", exported))
                                    AppToastHelper.showToast(
                                        context.getString(R.string.code_block_studio_html_copied),
                                        ChatToastType.SUCCESS
                                    )
                                }
                            }
                        )
                    }
                } else {
                    // Fullscreen Code view with line numbers gutter
                    val modalVerticalScroll = rememberScrollState()
                    val modalHorizontalScroll = rememberScrollState()
                    val lineNumbersText = remember(lineCount) {
                        (1..lineCount).joinToString("\n")
                    }

                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(AppColors.codeBg)
                            .verticalScroll(modalVerticalScroll)
                    ) {
                        Spacer(modifier = Modifier.height(headerHeight))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(IntrinsicSize.Min)
                        ) {
                            // Line numbers gutter
                            Text(
                                text = lineNumbersText,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.5.sp,
                                lineHeight = 20.sp,
                                color = ai.antigem.theme.AppColors.editorMuted,
                                textAlign = TextAlign.End,
                                modifier = Modifier
                                    .padding(start = 12.dp, end = 10.dp, top = 14.dp, bottom = 14.dp)
                                    .widthIn(min = 28.dp)
                            )

                            // Vertical divider line
                            Box(
                                modifier = Modifier
                                    .width(1.dp)
                                    .fillMaxHeight()
                                    .background(AppColors.codeText.copy(alpha = 0.08f))
                            )

                            // Syntax-highlighted code
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .horizontalScroll(modalHorizontalScroll)
                                    .padding(horizontal = 14.dp, vertical = 14.dp)
                            ) {
                                androidx.compose.foundation.text.selection.SelectionContainer {
                                    Text(
                                        text = cachedCode.fullText,
                                        color = AppColors.codeText,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 12.5.sp,
                                        lineHeight = 20.sp,
                                        softWrap = false
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

const val CODE_PREVIEW_LINES = 10

data class CachedCodeBlock(
    val fullText: AnnotatedString,
    val previewText: AnnotatedString,
    val lineCount: Int,
    val isLongCode: Boolean
)

object CodeBlockCache {
    private data class CacheKey(val code: String, val language: String, val palette: SyntaxPalette)
    private data class LinkedCacheKey(val code: String, val handlerHash: Int, val color: Color)
    private val cache = android.util.LruCache<CacheKey, CachedCodeBlock>(400)
    private val linkedCache = android.util.LruCache<LinkedCacheKey, CachedCodeBlock>(160)

    fun prewarm(code: String, language: String) {
        getOrCompute(code, language)
    }

    fun trimMemory(maxEntries: Int = 64) {
        cache.trimToSize(maxEntries)
        linkedCache.trimToSize(maxEntries.coerceAtMost(32))
    }

    fun peek(code: String, language: String, palette: SyntaxPalette = SyntaxPalette.current()): CachedCodeBlock? {
        return cache.get(CacheKey(code, CodeSyntax.normalize(language), palette))
    }

    fun put(code: String, language: String, palette: SyntaxPalette = SyntaxPalette.current(), value: CachedCodeBlock) {
        cache.put(CacheKey(code, CodeSyntax.normalize(language), palette), value)
    }

    internal fun peekLinked(code: String, handler: FileLinkHandler, color: Color): CachedCodeBlock? {
        return linkedCache.get(LinkedCacheKey(code, handler.hashCode(), color))
    }

    internal fun putLinked(code: String, handler: FileLinkHandler, color: Color, value: CachedCodeBlock) {
        linkedCache.put(LinkedCacheKey(code, handler.hashCode(), color), value)
    }

    fun getOrCompute(code: String, language: String, palette: SyntaxPalette = SyntaxPalette.current()): CachedCodeBlock {
        val key = CacheKey(code, CodeSyntax.normalize(language), palette)
        val hit = cache.get(key)
        if (hit != null) return hit
        val cached = summarizeCode(highlightSourceCode(code, language, palette))
        cache.put(key, cached)
        return cached
    }
}

internal fun summarizeCode(full: AnnotatedString): CachedCodeBlock {
    val raw = full.text
    var lines = 1
    var endOfPreview = raw.length
    for (i in raw.indices) {
        if (raw[i] == '\n') {
            lines++
            if (lines == CODE_PREVIEW_LINES + 1) endOfPreview = i
        }
    }
    val isLong = lines > CODE_PREVIEW_LINES
    val preview = if (isLong) full.subSequence(0, endOfPreview) else full
    return CachedCodeBlock(full, preview, lines, isLong)
}
