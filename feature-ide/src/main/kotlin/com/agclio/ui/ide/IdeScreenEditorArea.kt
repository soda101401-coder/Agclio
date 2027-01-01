package com.agclio.ui.ide

import androidx.compose.foundation.border
import com.agclio.ui.designsystem.DsSquircleShape
import com.agclio.core.resources.R
import com.agclio.data.daemon.GitApiClient
import com.agclio.data.daemon.IdeApiClient
import com.agclio.data.daemon.IdeDaemonManager
import com.agclio.data.daemon.OpenTab
import com.agclio.data.daemon.ProjectItem
import com.agclio.data.daemon.IdeDaemonManager.SourceLocation
import com.agclio.data.local.LocalPtySession
import com.agclio.theme.AgclioDesign
import com.agclio.theme.isAppInDarkTheme
import com.agclio.ui.designsystem.dsFloatingControlElevation
import androidx.compose.ui.graphics.RectangleShape
import com.agclio.theme.AppColors
import com.agclio.theme.AppMotion
import com.agclio.ui.components.LocalTerminalContent
import com.agclio.ui.designsystem.DsCompactSearchField
import com.agclio.ui.designsystem.DsEmptyState
import com.agclio.ui.designsystem.DsExpandableContent
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsIconButton
import com.agclio.ui.designsystem.DsHairlineDivider
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSurfaceRimTier
import com.agclio.ui.designsystem.dsSurfaceInnerRim
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.designsystem.dsSoftSelectedFill
import android.content.Context
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.zIndex
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

@Composable
internal fun IdeOpenTabsBar(
    openTabs: List<OpenTab>,
    activeTabPath: String?,
    tabListState: LazyListState,
    onCloseTab: (OpenTab) -> Unit
) {
    com.agclio.theme.DarkWorkspaceTheme {
        LazyRow(
            state = tabListState,
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 42.dp)
                .background(com.agclio.theme.AppColors.current.editorPanel)
        ) {
            items(openTabs, key = { it.path }) { tab ->
                val isSelected = tab.path == activeTabPath
                val tabShape = DsSquircleShape(AgclioDesign.radii.md)
                Box(
                    modifier = Modifier
                        .heightIn(min = 34.dp)
                        .clip(tabShape)
                        .background(if (isSelected) dsSoftSelectedFill() else Color.Transparent)
                        .then(
                            if (isSelected) Modifier.border(
                                AgclioDesign.borders.hairline,
                                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
                                tabShape
                            ) else Modifier
                        )
                        .clickable { IdeDaemonManager.setActiveTabPath(tab.path) },
                    contentAlignment = Alignment.Center
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (tab.isDiff) {
                            Icon(
                                imageVector = DsRoundedIcons.Diff,
                                contentDescription = null,
                                tint = AppColors.current.editorInfoText,
                                modifier = Modifier.size(13.dp)
                            )
                            Spacer(modifier = Modifier.width(5.dp))
                        } else if (tab.isReadOnly) {
                            Icon(
                                imageVector = DsRoundedIcons.Lock,
                                contentDescription = stringResource(R.string.ide_screen_read_only),
                                tint = com.agclio.theme.AppColors.current.warning.copy(alpha = 0.85f),
                                modifier = Modifier.size(12.dp)
                            )
                            Spacer(modifier = Modifier.width(5.dp))
                        }
                        Text(
                            text = tab.name,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (isSelected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (tab.isModified) {
                            Spacer(modifier = Modifier.width(6.dp))
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.primary)
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        DsIconButton(
                            icon = DsRoundedIcons.Close,
                            label = stringResource(R.string.floating_terminal_inspector_close_tab),
                            onClick = {
                                onCloseTab(tab)
                            },
                            modifier = Modifier.size(24.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                            iconSize = DsRoundedIcons.fileTreeSize
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun IdeFindInFileBar(
    findQuery: String,
    onFindQueryChange: (String) -> Unit,
    isCaseSensitive: Boolean,
    onCaseSensitiveChange: (Boolean) -> Unit,
    searchMatchCount: Int,
    currentMatchIndex: Int,
    findFocusRequester: FocusRequester,
    currentEditorView: CodeEditorView?,
    onResetSearchCounts: () -> Unit,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val composeView = LocalView.current
    val keyboardController = LocalSoftwareKeyboardController.current

    LaunchedEffect(Unit) {
        currentEditorView?.editor?.clearFocus()
        currentEditorView?.clearFocus()
        composeView.requestFocus()
        for (i in 0 until 5) {
            delay(50)
            try {
                findFocusRequester.requestFocus()
                keyboardController?.show()
                break
            } catch (_: Exception) {}
        }
        try {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(composeView, InputMethodManager.SHOW_IMPLICIT)
        } catch (_: Exception) {}
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .dsFloatingControlElevation(shape = RectangleShape, isDark = isAppInDarkTheme())
            .background(com.agclio.theme.AppColors.current.editorPanel)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            DsCompactSearchField(
                value = findQuery,
                onValueChange = { newQuery ->
                    onFindQueryChange(newQuery)
                    currentEditorView?.search(newQuery, isCaseSensitive)
                },
                placeholder = stringResource(R.string.ide_screen_find_in_file_2),
                clearDescription = stringResource(R.string.custom_system_prompt_dialog_clear),
                modifier = Modifier.weight(1f),
                inputModifier = Modifier.focusRequester(findFocusRequester),
                onRequestFocus = {
                    findFocusRequester.requestFocus()
                    keyboardController?.show()
                },
                onClear = {
                    onFindQueryChange("")
                    currentEditorView?.stopSearch()
                    onResetSearchCounts()
                },
                onSearch = { currentEditorView?.findNext() },
                containerColor = AppColors.current.editorLine,
                textColor = AppColors.current.editorText,
                mutedColor = AppColors.current.editorMuted,
                cursorColor = AppColors.current.editorText,
                textStyle = TextStyle(fontSize = 13.sp, fontFamily = FontFamily.Monospace)
            )

            // Match Count Indicator
            if (findQuery.isNotEmpty()) {
                val matchText = if (searchMatchCount > 0) {
                    "${if (currentMatchIndex >= 0) currentMatchIndex + 1 else 0}/$searchMatchCount"
                } else {
                    stringResource(R.string.ide_screen_no_matches)
                }
                Text(
                    text = matchText,
                    color = if (searchMatchCount > 0) AppColors.current.editorMuted else com.agclio.theme.AppColors.current.danger,
                    fontSize = 11.5.sp,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.padding(horizontal = 4.dp)
                )
            }

            // Previous Match
            DsIconButton(
                icon = DsRoundedIcons.Up,
                label = stringResource(R.string.ide_screen_previous_match),
                onClick = { currentEditorView?.findPrevious() },
                modifier = Modifier.size(32.dp),
                tint = if (searchMatchCount > 0) AppColors.current.editorText else AppColors.current.editorMuted.copy(alpha = 0.5f),
                iconSize = 18.dp,
                enabled = searchMatchCount > 0
            )

            // Next Match
            DsIconButton(
                icon = DsRoundedIcons.Down,
                label = stringResource(R.string.ide_screen_next_match),
                onClick = { currentEditorView?.findNext() },
                modifier = Modifier.size(32.dp),
                tint = if (searchMatchCount > 0) AppColors.current.editorText else AppColors.current.editorMuted.copy(alpha = 0.5f),
                iconSize = 18.dp,
                enabled = searchMatchCount > 0
            )

            DsIconButton(
                icon = DsRoundedIcons.CaseSensitive,
                label = stringResource(R.string.ide_screen_match_case),
                onClick = {
                    val newCase = !isCaseSensitive
                    onCaseSensitiveChange(newCase)
                    currentEditorView?.search(findQuery, newCase)
                },
                modifier = Modifier.size(32.dp).semantics { selected = isCaseSensitive },
                tint = if (isCaseSensitive) AppColors.current.editorInfoText else AppColors.current.editorMuted,
                iconSize = 20.dp
            )

            // Close Find Bar
            DsIconButton(
                icon = DsRoundedIcons.Close,
                label = stringResource(R.string.ide_screen_close_find),
                onClick = {
                    onClose()
                    keyboardController?.hide()
                },
                modifier = Modifier.size(32.dp),
                tint = AppColors.current.editorMuted,
                iconSize = DsRoundedIcons.fileTreeSize
            )
        }
    }
}

@Composable
internal fun ColumnScope.IdeEditorContentArea(
    activeTab: OpenTab?,
    activeProject: ProjectItem?,
    isImageFile: Boolean,
    isSvgFile: Boolean,
    showSvgSource: Boolean,
    onShowSvgSource: () -> Unit,
    isWordWrap: Boolean,
    isVisible: Boolean,
    sourceLocation: SourceLocation?,
    showFindBar: Boolean,
    findQuery: String,
    isCaseSensitive: Boolean,
    autoUpdateNotification: String?,
    currentEditorView: CodeEditorView?,
    onEditorViewChange: (CodeEditorView?) -> Unit,
    onUndoRedoStateChange: (Boolean, Boolean) -> Unit,
    onSearchResultChange: (Int, Int) -> Unit,
    onOpenConflictDialog: (OpenTab) -> Unit,
    coroutineScope: CoroutineScope,
    openTabs: List<OpenTab> = emptyList()
) {
    val historicalReadFailure = stringResource(R.string.agclio_git_workbench_diff_failed)
    // Auto-Reload Info Banner
    var lastAutoUpdateText by remember { mutableStateOf("") }
    if (autoUpdateNotification != null) lastAutoUpdateText = autoUpdateNotification
    DsExpandableContent(expanded = autoUpdateNotification != null) {
        DsHintBanner(
            text = autoUpdateNotification ?: lastAutoUpdateText,
            icon = DsRoundedIcons.Refresh,
            tone = DsStatusTone.SUCCESS,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
        )
    }

    // Read-Only Warning Banner
    DsExpandableContent(expanded = activeTab != null && activeTab.isReadOnly && !activeTab.isDiff) {
        DsHintBanner(
            text = stringResource(R.string.ide_screen_historical_revision_read_only),
            icon = DsRoundedIcons.Lock,
            tone = DsStatusTone.WARNING,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
        )
    }

    // Disk Conflict Warning Banner
    DsExpandableContent(expanded = activeTab != null && activeTab.diskConflict) {
        activeTab?.let { tab ->
            DsHintBanner(
                text = stringResource(R.string.ide_screen_file_modified_on_disk_externally),
                icon = DsRoundedIcons.Warning,
                tone = DsStatusTone.WARNING,
                actionLabel = stringResource(R.string.ide_screen_resolve),
                onAction = { onOpenConflictDialog(tab) },
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
            )
        }
    }

    // Editor / Asset Viewer / Diff Content Area
    if (activeTab != null) {
        if (activeTab.isDiff) {
            val diffTabs = openTabs.filter { it.isDiff }
            val currentDiffIdx = diffTabs.indexOfFirst { it.path == activeTab.path }
            val nextDiffTab = if (currentDiffIdx >= 0) diffTabs.getOrNull(currentDiffIdx + 1) else null
            UnifiedDiffViewer(
                filePath = activeTab.diffFile ?: activeTab.path,
                rawDiff = activeTab.content,
                isStaged = activeTab.isStagedDiff,
                commitHash = activeTab.commitHash,
                isAgentDiff = activeTab.agentEventId != null,
                reviewScope = activeTab.diffReviewWorkspace?.takeIf(String::isNotBlank)?.let { projectPath ->
                    val source = activeTab.agentEventId?.let { "agent:$it" }
                        ?: activeTab.commitHash?.let { "commit:$it" }
                        ?: if (activeTab.isStagedDiff) "index" else "working"
                    DiffReviewTarget(
                        scope = diffReviewHash(activeTab.diffReviewConnection.orEmpty(), projectPath),
                        identity = source,
                        conversationId = activeTab.diffReviewOrigin
                    )
                },
                onNextFile = nextDiffTab?.let { next ->
                    { IdeDaemonManager.setActiveTabPath(next.path) }
                },
                nextFileLabel = nextDiffTab?.name,
                onOpenCurrentFile = {
                    coroutineScope.launch {
                        val projPath = activeProject?.path ?: ""
                        val rawFilePath = activeTab.diffFile ?: activeTab.path
                        val fullFilePath = if (File(rawFilePath).isAbsolute) {
                            rawFilePath
                        } else if (projPath.isNotBlank()) {
                            File(projPath, rawFilePath).absolutePath
                        } else {
                            rawFilePath
                        }
                        val content = IdeApiClient.readFile(fullFilePath)
                        if (content == null) {
                            com.agclio.ui.components.AppToastHelper.showToast(fullFilePath, com.agclio.ui.components.ChatToastType.ERROR)
                            return@launch
                        }
                        IdeDaemonManager.openOrSelectTab(
                            path = fullFilePath,
                            name = File(fullFilePath).name,
                            content = content,
                            isReadOnly = false
                        )
                    }
                },
                onOpenHistoricalFile = {
                    coroutineScope.launch {
                        val projPath = activeProject?.path ?: return@launch
                        val rawFilePath = activeTab.diffFile ?: activeTab.path
                        val fullFilePath = if (File(rawFilePath).isAbsolute) {
                            rawFilePath
                        } else {
                            File(projPath, rawFilePath).absolutePath
                        }
                        val relPath = if (File(rawFilePath).isAbsolute && projPath.isNotBlank()) {
                            File(rawFilePath).relativeToOrSelf(File(projPath)).path
                        } else {
                            rawFilePath
                        }
                        val commitHash = activeTab.commitHash
                        if (commitHash != null) {
                            val content = GitApiClient.getCommitFileContent(projPath, commitHash, relPath) ?: run {
                                com.agclio.ui.components.AppToastHelper.showToast(historicalReadFailure, com.agclio.ui.components.ChatToastType.ERROR)
                                return@launch
                            }
                            val tabPath = "commit:$commitHash:$fullFilePath"
                            val tabName = "${File(fullFilePath).name} (${commitHash.take(7)})"
                            if (IdeDaemonManager.openTabs.value.any { it.path == tabPath && it.isReadOnly }) {
                                IdeDaemonManager.updateTabFromDiskAsync(tabPath, content)
                            }
                            IdeDaemonManager.openOrSelectTab(
                                path = tabPath,
                                name = tabName,
                                content = content,
                                isReadOnly = true
                            )
                        } else {
                            val content = GitApiClient.getCommitFileContent(projPath, "HEAD", relPath) ?: run {
                                com.agclio.ui.components.AppToastHelper.showToast(historicalReadFailure, com.agclio.ui.components.ChatToastType.ERROR)
                                return@launch
                            }
                            val tabPath = "revision:HEAD:$fullFilePath"
                            val tabName = "${File(fullFilePath).name} (HEAD)"
                            if (IdeDaemonManager.openTabs.value.any { it.path == tabPath && it.isReadOnly }) {
                                IdeDaemonManager.updateTabFromDiskAsync(tabPath, content)
                            }
                            IdeDaemonManager.openOrSelectTab(
                                path = tabPath,
                                name = tabName,
                                content = content,
                                isReadOnly = true
                            )
                        }
                    }
                },
                onClose = {
                    IdeDaemonManager.closeTab(activeTab.path)
                },
                modifier = Modifier
                    .fillMaxSize()
                    .weight(1f)
            )
        } else if (isImageFile || (isSvgFile && !showSvgSource)) {
            ImageAssetViewer(
                filePath = activeTab.path,
                fileName = activeTab.name,
                modifier = Modifier
                    .fillMaxSize()
                    .weight(1f),
                onToggleXmlSource = if (isSvgFile) onShowSvgSource else null,
                localFile = activeTab.isExternal,
                homeMarker = activeTab.homeMarker,
                editorScope = activeTab.editorScope
            )
        } else {
            // the editor follows the app theme's IDE colors (re-applied when the theme changes)
            val editorThemeColors = com.agclio.ui.ide.EditorThemeColors.fromAppTheme()
            val latestOnEditorViewChange by rememberUpdatedState(onEditorViewChange)
            val latestOnUndoRedoStateChange by rememberUpdatedState(onUndoRedoStateChange)
            val latestOnSearchResultChange by rememberUpdatedState(onSearchResultChange)
            val latestCurrentEditorView by rememberUpdatedState(currentEditorView)
            val editorPool = remember { CodeEditorViewPool(maxSize = 3) }

            Box(Modifier.fillMaxWidth().weight(1f)) {
            AndroidView<FrameLayout>(
                factory = { ctx ->
                    FrameLayout(ctx).apply {
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    }
                },
                update = { container ->
                    val view = editorPool.acquire(
                        path = activeTab.path,
                        context = container.context,
                        theme = editorThemeColors
                    ) { created ->
                        created.onFileContentChangeListener = { editedPath, newText ->
                            if (!created.isReadOnly) {
                                IdeDaemonManager.updateTabContent(editedPath, newText)
                            }
                        }
                        created.onUndoRedoStateListener = { canUndo, canRedo ->
                            latestOnUndoRedoStateChange(canUndo, canRedo)
                        }
                        created.onSearchResultListener = { count, idx ->
                            latestOnSearchResultChange(count, idx)
                        }
                    }

                    val existingChild = container.getChildAt(0) as? CodeEditorView
                    if (existingChild !== view) {
                        existingChild?.flushPendingContent()
                        if (existingChild?.hasFocus() == true) {
                            existingChild.editor.clearFocus()
                            existingChild.clearFocus()
                        }
                        container.removeAllViews()
                        (view.parent as? ViewGroup)?.removeView(view)
                        container.addView(
                            view,
                            FrameLayout.LayoutParams(
                                FrameLayout.LayoutParams.MATCH_PARENT,
                                FrameLayout.LayoutParams.MATCH_PARENT
                            )
                        )
                    }

                    if (latestCurrentEditorView !== view) {
                        latestOnEditorViewChange(view)
                    }
                    view.applyThemeColors(editorThemeColors)
                    view.editor.isFocusable = isVisible
                    view.editor.isFocusableInTouchMode = isVisible
                    view.isFocusable = isVisible
                    view.isFocusableInTouchMode = isVisible
                    if (!isVisible && view.hasFocus()) {
                        view.clearFocus()
                    }
                    view.isWordWrapEnabled = isWordWrap
                    view.isReadOnly = activeTab.isReadOnly
                    view.setFile(activeTab.path, activeTab.name, activeTab.content)
                    val location = sourceLocation?.takeIf { isVisible && it.path == activeTab.path }
                    if (location != null) {
                        IdeDaemonManager.consumeSourceLocation(location)
                        view.editor.post {
                            if (IdeDaemonManager.activeTabPath.value == location.path) {
                                val line = (location.line - 1).coerceIn(0, (view.editor.lineCount - 1).coerceAtLeast(0))
                                val lineLength = view.getText().lineSequence().elementAtOrNull(line)?.length ?: 0
                                view.editor.setSelection(line, (location.column - 1).coerceIn(0, lineLength))
                                view.editor.ensureSelectionVisible()
                            }
                        }
                    }
                    latestOnUndoRedoStateChange(view.canUndo(), view.canRedo())
                    if (showFindBar && findQuery.isNotEmpty()) {
                        view.search(findQuery, isCaseSensitive)
                    }
                },
                onRelease = { container ->
                    (container.getChildAt(0) as? CodeEditorView)?.flushPendingContent()
                    container.removeAllViews()
                    editorPool.releaseAll()
                    latestOnEditorViewChange(null)
                },
                modifier = Modifier.fillMaxSize()
            )
                IdeLspOverlay(activeTab, activeProject, currentEditorView, isVisible,
                    modifier = Modifier.align(Alignment.BottomEnd))
            }
        }
    } else {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .weight(1f),
            contentAlignment = Alignment.Center
        ) {
            DsEmptyState(
                icon = DsRoundedIcons.Code,
                title = stringResource(R.string.ide_screen_select_a_file_from_the_sidebar_to)
            )
        }
    }
}

private class CodeEditorViewPool(private val maxSize: Int = 3) {
    private val pool = LinkedHashMap<String, CodeEditorView>(maxSize, 0.75f, true)

    fun acquire(
        path: String,
        context: Context,
        theme: EditorThemeColors,
        onCreate: (CodeEditorView) -> Unit
    ): CodeEditorView {
        pool[path]?.let { return it }
        if (pool.size >= maxSize) {
            val iterator = pool.entries.iterator()
            if (iterator.hasNext()) {
                val evicted = iterator.next().value
                iterator.remove()
                evicted.flushPendingContent()
                (evicted.parent as? ViewGroup)?.removeView(evicted)
                evicted.release()
            }
        }
        return CodeEditorView(context, theme).also { created ->
            onCreate(created)
            pool[path] = created
        }
    }

    fun releaseAll() {
        for (view in pool.values) {
            view.flushPendingContent()
            (view.parent as? ViewGroup)?.removeView(view)
            view.release()
        }
        pool.clear()
    }
}

@Composable
internal fun IdeRunnerTerminalOverlay(
    session: LocalPtySession,
    isVisible: Boolean,
    isRunnerMaximized: Boolean,
    runnerHeightFraction: Float,
    onRunnerMaximizedChange: (Boolean) -> Unit,
    onRunnerHeightFractionChange: (Float) -> Unit,
    onRetry: (() -> Unit)?,
    onClose: () -> Unit
) {
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .zIndex(100f),
        contentAlignment = Alignment.BottomCenter
    ) {
        val density = LocalDensity.current
        val reducedMotion = AgclioDesign.reducedMotion
        val maxHeightPx = constraints.maxHeight.toFloat()
        var isDragging by remember { mutableStateOf(false) }
        val targetHeightFraction = if (isRunnerMaximized) 1.0f else runnerHeightFraction.coerceIn(0.2f, 1.0f)
        val animatedHeightFraction by animateFloatAsState(
            targetValue = targetHeightFraction,
            animationSpec = if (isDragging) snap() else AppMotion.Springs.disclosureFloat(reducedMotion),
            label = "runner_height_fraction"
        )
        val topCornerRadius by animateDpAsState(
            targetValue = if (isRunnerMaximized) 0.dp else 14.dp,
            animationSpec = if (isDragging) snap() else AppMotion.Springs.runnerCornerSettle(reducedMotion),
            label = "runner_corner_radius"
        )
        val panelHeightDp = with(density) { (maxHeightPx * animatedHeightFraction).toDp() }

        val runnerShape = RoundedCornerShape(topStart = topCornerRadius, topEnd = topCornerRadius)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(panelHeightDp)
                .clip(runnerShape)
                .background(com.agclio.theme.AppColors.current.editorBg)
                .dsSurfaceInnerRim(
                    shape = runnerShape,
                    tier = DsSurfaceRimTier.TACTILE,
                    enabled = !isRunnerMaximized
                )
        ) {
            androidx.compose.foundation.layout.Column(modifier = Modifier.fillMaxSize()) {
                if (isRunnerMaximized) {
                    DsHairlineDivider(color = com.agclio.theme.AppColors.current.editorText.copy(alpha = 0.14f))
                }
                LocalTerminalContent(
                customSession = session,
                isVisible = isVisible,
                showFloatingPill = false,
                backgroundColor = com.agclio.theme.AppColors.current.terminalBg,
                isMaximized = isRunnerMaximized,
                applyImePadding = false,
                onToggleMaximize = {
                    isDragging = false
                    if (isRunnerMaximized) {
                        onRunnerMaximizedChange(false)
                        if (runnerHeightFraction >= 0.95f || runnerHeightFraction <= 0.2f) {
                            onRunnerHeightFractionChange(0.5f)
                        }
                    } else {
                        onRunnerMaximizedChange(true)
                    }
                },
                onDragDelta = { dragAmount ->
                    isDragging = true
                    val currentPx = if (isRunnerMaximized) maxHeightPx else maxHeightPx * runnerHeightFraction
                    val newPx = (currentPx - dragAmount).coerceIn(maxHeightPx * 0.2f, maxHeightPx)
                    val fraction = (newPx / maxHeightPx).coerceIn(0.2f, 1.0f)
                    if (dragAmount < 0 && fraction >= 0.98f) {
                        onRunnerMaximizedChange(true)
                        onRunnerHeightFractionChange(1.0f)
                    } else {
                        onRunnerMaximizedChange(false)
                        onRunnerHeightFractionChange(fraction)
                    }
                },
                onRetry = onRetry,
                onClose = onClose
            )
            }
        }
    }
}
