package ai.antigem.ui.files

import ai.antigem.core.resources.R
import ai.antigem.data.files.*
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import androidx.compose.animation.AnimatedContent
import ai.antigem.ui.components.bounceWhenNotScrollable
import ai.antigem.ui.components.rememberStoragePermission
import ai.antigem.ui.designsystem.DsActivityIndicator
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsEmptyStateKind
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsProgressRing
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.dsGroupedCardColor
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

@Composable
internal fun FileExplorerContent(
    state: FileExplorerState,
    topOverlayPadding: Dp,
    bottomOverlayPadding: Dp,
    visible: List<ExplorerEntry>,
    folderName: String,
    modifier: Modifier = Modifier
) {
    val context = state.context
    val settings = state.settings
    val cutPaths = state.cutPaths

    Box(modifier.fillMaxSize()) {
        val storageGranted by rememberStoragePermission()
        val storageOk = state.side != ExplorerSide.PHONE || storageGranted
        var previousStorageAccess by remember(state.side) { mutableStateOf(storageOk) }
        LaunchedEffect(storageOk) {
            if (storageOk && !previousStorageAccess) state.reload(silent = false)
            previousStorageAccess = storageOk
        }
        val stateContentModifier = Modifier
            .fillMaxSize()
            .padding(top = topOverlayPadding, bottom = bottomOverlayPadding)
        val reducedMotion = AgclioDesign.reducedMotion
        val normalizedPath = state.path.trimEnd('/').ifBlank { "/" }
        val gateState = when {
            !storageOk -> 0
            !state.loaded && state.loadError == null -> 1
            !state.loaded -> 2
            else -> 3
        }
        DsMorphingContent(
            targetState = gateState,
            modifier = Modifier.fillMaxSize(),
            label = "file_explorer_gate_state"
        ) { phase ->
            when (phase) {
                0 -> Box(stateContentModifier) {
                    EmptyState(
                        DsRoundedIcons.Device, stringResource(R.string.agclio_file_ui_allow_access),
                        stringResource(R.string.agclio_file_ui_allow_access_detail)
                    ) {
                        DsButton(
                            text = stringResource(R.string.app_permissions_dialog_allow),
                            onClick = { ai.antigem.data.local.AppStoragePermissionManager.requestStoragePermission(context) }
                        )
                    }
                }
                1 -> Box(stateContentModifier, contentAlignment = Alignment.Center) {
                    DsLoadingRow(label = stringResource(R.string.explorer_dialogs_reading))
                }
                2 -> Box(stateContentModifier) {
                    EmptyState(DsRoundedIcons.FolderOpen, stringResource(R.string.agclio_file_ui_cannot_open_directory), state.loadError ?: "") {
                        DsButton(
                            text = stringResource(R.string.file_explorer_go_home),
                            onClick = { state.scope.launch { state.loadError = null; state.load("~", null) } },
                            kind = DsButtonKind.SECONDARY
                        )
                    }
                }
                else -> AnimatedContent(
                    targetState = normalizedPath,
                    transitionSpec = {
                        AppMotion.Transitions.horizontalPush(
                            forward = state.navigationForward,
                            reducedMotion = reducedMotion,
                        )
                    },
                    modifier = Modifier.fillMaxSize(),
                    label = "file_explorer_directory_push"
                ) { targetPath ->
                    val isCurrentPath = targetPath == normalizedPath
                    val paneVisibleState = remember(targetPath) { mutableStateOf(visible) }
                    val paneFolderNameState = remember(targetPath) { mutableStateOf(folderName) }
                    val paneEmptyEntriesState = remember(targetPath) { mutableStateOf(state.entries.isEmpty()) }
                    if (isCurrentPath) {
                        paneVisibleState.value = visible
                        paneFolderNameState.value = folderName
                        paneEmptyEntriesState.value = state.entries.isEmpty()
                    }
                    val paneVisible = paneVisibleState.value
                    val paneFolderName = paneFolderNameState.value
                    val paneEntriesEmpty = paneEmptyEntriesState.value
                    val dirContentState = when {
                        isCurrentPath && state.searching && state.deep && state.deepLoading -> 0
                        isCurrentPath && state.searching && state.deep && state.deepSearchError != null -> 1
                        isCurrentPath && state.searching && paneVisible.isEmpty() && state.query.isNotBlank() -> 2
                        paneVisible.isEmpty() && !(isCurrentPath && state.searching) -> 3
                        else -> 4
                    }
                    DsMorphingContent(
                        targetState = dirContentState,
                        modifier = Modifier.fillMaxSize(),
                        label = "file_explorer_content_state"
                    ) { viewState ->
                        when (viewState) {
                            0 -> Box(stateContentModifier, contentAlignment = Alignment.Center) {
                                DsLoadingRow(label = stringResource(R.string.file_explorer_searching_all_subfolders_of, paneFolderName.toString()))
                            }
                            1 -> Box(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(top = topOverlayPadding)
                                    .padding(AgclioDesign.spacing.md)
                            ) {
                                DsHintBanner(text = state.deepSearchError.orEmpty(), tone = DsStatusTone.DANGER)
                            }
                            2 -> Box(stateContentModifier) {
                                EmptyState(
                                    DsRoundedIcons.SearchOff, stringResource(R.string.agclio_file_ui_no_matches),
                                    if (state.deep) stringResource(R.string.agclio_file_ui_deep_no_matches, paneFolderName, state.query) else stringResource(R.string.agclio_file_ui_search_tip),
                                    kind = DsEmptyStateKind.SEARCH
                                )
                            }
                            3 -> Box(stateContentModifier) {
                                EmptyState(
                                    DsRoundedIcons.FolderOpen,
                                    if (paneEntriesEmpty) stringResource(R.string.agclio_file_ui_folder_empty) else stringResource(R.string.agclio_file_ui_only_hidden),
                                    if (paneEntriesEmpty) stringResource(R.string.agclio_file_ui_create_tip) else stringResource(R.string.agclio_file_ui_hidden_tip)
                                )
                            }
                            else -> Box(Modifier.fillMaxSize()) {
                                // iOS bounce at both ends, also when the folder fits on screen. Pull-to-refresh rides on it:
                                // pulling down past the top only bounces, until the pull passes refreshPullPx; letting go then refreshes.
                                val listBounce = ai.antigem.ui.components.rememberBouncyOverscrollEffect()
                                val refreshPullPx = with(LocalDensity.current) { 72.dp.toPx() }
                                val currentRefreshing by rememberUpdatedState(state.refreshing)
                                val currentReload by rememberUpdatedState { state.reload(silent = false) }
                                DisposableEffect(listBounce, refreshPullPx, isCurrentPath) {
                                    if (isCurrentPath) {
                                        listBounce.onPullReleased = { dy -> if (dy >= refreshPullPx && !currentRefreshing) currentReload() }
                                    }
                                    onDispose { listBounce.onPullReleased = null }
                                }
                                val (folders, bytes) = remember(paneVisible) {
                                    var folderCount = 0
                                    var fileBytes = 0L
                                    for (entry in paneVisible) {
                                        if (entry.isDir) folderCount++ else fileBytes += entry.size
                                    }
                                    folderCount to fileBytes
                                }
                                val files = paneVisible.size - folders
                                val summary = buildString {
                                    append(pluralStringResource(R.plurals.agclio_file_ui_folders, folders, folders))
                                    append("  ·  ")
                                    append(pluralStringResource(R.plurals.agclio_file_ui_files, files, files))
                                    if (bytes > 0) append("  ·  ${FileKinds.formatSize(bytes)}")
                                    if (isCurrentPath && state.searching && state.deep && state.deepTruncated) append(stringResource(R.string.agclio_file_ui_more_results))
                                }
                                val rowClick: (ExplorerEntry) -> Unit = { e -> if (state.selecting) state.toggle(e) else state.openEntry(e) }
                                val rowLong: (ExplorerEntry) -> Unit = { e -> state.toggle(e) }
                                val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
                                val listBottomPadding = maxOf(bottomOverlayPadding, navBottom) + 16.dp
                                DsMorphingContent(
                                    targetState = settings.grid,
                                    modifier = Modifier.fillMaxSize(),
                                    label = "file_explorer_layout_mode"
                                ) { isGrid ->
                                    if (isGrid) {
                                        val gridState = rememberLazyGridState()
                                        val gridCanScroll by remember(gridState) { derivedStateOf { gridState.canScrollForward || gridState.canScrollBackward } }
                                        LaunchedEffect(gridState.canScrollBackward, isCurrentPath) {
                                            if (isCurrentPath) state.contentScrolled = gridState.canScrollBackward
                                        }
                                        LazyVerticalGrid(
                                            columns = GridCells.Adaptive(108.dp),
                                            state = gridState,
                                            contentPadding = PaddingValues(start = 8.dp, end = 8.dp, top = topOverlayPadding + 6.dp, bottom = listBottomPadding),
                                            modifier = Modifier.fillMaxSize().bounceWhenNotScrollable(!gridCanScroll, listBounce),
                                            userScrollEnabled = gridCanScroll,
                                            overscrollEffect = listBounce
                                        ) {
                                            // one continuous grid: folders come first through the sort order, no section headers
                                            items(paneVisible, key = { it.path }) { e ->
                                                EntryTile(
                                                    e, state.selected.containsKey(e.path), state.selecting, settings.thumbnails,
                                                    dimmed = state.pickingFolder && !e.isDir, cut = e.path in cutPaths,
                                                    onClick = { rowClick(e) }, onLongClick = { rowLong(e) }
                                                )
                                            }
                                            item(span = { GridItemSpan(maxLineSpan) }, key = "summary") { SummaryFooter(summary) }
                                        }
                                    } else {
                                        val rowsState = rememberLazyListState()
                                        val rowsCanScroll by remember(rowsState) { derivedStateOf { rowsState.canScrollForward || rowsState.canScrollBackward } }
                                        LaunchedEffect(rowsState.canScrollBackward, isCurrentPath) {
                                            if (isCurrentPath) state.contentScrolled = rowsState.canScrollBackward
                                        }
                                        LazyColumn(
                                            Modifier.fillMaxSize().bounceWhenNotScrollable(!rowsCanScroll, listBounce),
                                            state = rowsState,
                                            contentPadding = PaddingValues(top = topOverlayPadding + 4.dp, bottom = listBottomPadding),
                                            userScrollEnabled = rowsCanScroll,
                                            overscrollEffect = listBounce
                                        ) {
                                            // one continuous list: folders come first through the sort order, no section headers
                                            items(paneVisible, key = { it.path }) { e ->
                                                EntryRow(
                                                    e, state.selected.containsKey(e.path), state.selecting, settings.thumbnails,
                                                    dimmed = state.pickingFolder && !e.isDir, cut = e.path in cutPaths,
                                                    subtitleOverride = if (isCurrentPath && state.searching && state.deep) e.path.removePrefix(state.path).trim('/').substringBeforeLast('/', "").let { rel -> if (rel.isBlank()) entrySubtitle(e) else stringResource(R.string.workspace_file_search_in, rel) } else null,
                                                    onClick = { rowClick(e) }, onLongClick = { rowLong(e) }, onMore = { state.actionsFor = e }
                                                )
                                            }
                                            item(key = "summary") { SummaryFooter(summary) }
                                        }
                                    }
                                }

                                // Refresh indicator isolated in its own child composable so pull-frame offsetY reads never recompose the list.
                                if (isCurrentPath) {
                                    PullRefreshIndicator(
                                        listBounce = listBounce,
                                        refreshPullPx = refreshPullPx,
                                        refreshing = state.refreshing,
                                        modifier = Modifier
                                            .align(Alignment.TopCenter)
                                            .padding(top = topOverlayPadding)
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

@Composable
private fun PullRefreshIndicator(
    listBounce: ai.antigem.ui.components.BouncyOverscrollEffect,
    refreshPullPx: Float,
    refreshing: Boolean,
    modifier: Modifier = Modifier
) {
    val showIndicator by remember(listBounce, refreshing) {
        derivedStateOf { refreshing || listBounce.offsetY > 1f }
    }
    val pullArmed by remember(listBounce, refreshPullPx) {
        derivedStateOf { listBounce.offsetY >= refreshPullPx }
    }
    val haptics = LocalHapticFeedback.current
    LaunchedEffect(pullArmed) {
        if (pullArmed) haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
    }

    if (showIndicator) {
        val pullFraction by remember(listBounce, refreshPullPx) {
            derivedStateOf { (listBounce.offsetY / refreshPullPx).coerceIn(0f, 1f) }
        }
        Box(
            modifier = modifier
                .graphicsLayer {
                    val size = 36.dp.toPx()
                    val centered = (listBounce.offsetY - size) / 2f
                    translationY = if (refreshing) maxOf(12.dp.toPx(), centered) else centered
                    val shown = if (refreshing) 1f else pullFraction
                    alpha = shown
                    scaleX = 0.6f + 0.4f * shown
                    scaleY = 0.6f + 0.4f * shown
                }
                .size(36.dp)
                .shadow(3.dp, CircleShape)
                .clip(CircleShape)
                .background(dsGroupedCardColor())
        ) {
            Box(contentAlignment = Alignment.Center) {
                if (refreshing) {
                    DsActivityIndicator(Modifier.size(20.dp), strokeWidth = 2.5.dp)
                } else {
                    DsProgressRing(
                        progress = pullFraction,
                        diameter = 20.dp,
                        strokeWidth = 2.5.dp,
                        color = if (pullArmed) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
internal fun SummaryFooter(text: String) {
    Text(
        text,
        fontSize = 12.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
        modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp),
        textAlign = androidx.compose.ui.text.style.TextAlign.Center
    )
}
