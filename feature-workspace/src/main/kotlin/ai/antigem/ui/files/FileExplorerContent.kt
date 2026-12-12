package ai.antigem.ui.files

import ai.antigem.core.resources.R
import ai.antigem.data.files.*
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.bounceWhenNotScrollable
import ai.antigem.ui.components.rememberStoragePermission
import ai.antigem.ui.designsystem.DsActivityIndicator
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsEmptyStateKind
import ai.antigem.ui.designsystem.DsFloatingPopover
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsProgressRing
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.dsGroupedCardColor
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.material3.Icon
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

@Composable
internal fun FileExplorerContent(
    state: FileExplorerState,
    padding: PaddingValues,
    visible: List<ExplorerEntry>,
    folderName: String
) {
    val context = state.context
    val settings = state.settings
    val cutPaths = state.cutPaths

    Box(Modifier.fillMaxSize().padding(padding)) {
        val storageGranted by rememberStoragePermission()
        val storageOk = state.side != ExplorerSide.PHONE || storageGranted
        var previousStorageAccess by remember(state.side) { mutableStateOf(storageOk) }
        LaunchedEffect(storageOk) {
            if (storageOk && !previousStorageAccess) state.reload(silent = false)
            previousStorageAccess = storageOk
        }
        when {
            !storageOk -> EmptyState(
                DsRoundedIcons.Device, "允许访问这台手机的文件",
                "Agclio 需要「所有文件访问权限」才能显示和复制这台手机的存储内容。"
            ) {
                DsButton(
                    text = stringResource(R.string.app_permissions_dialog_allow),
                    onClick = { ai.antigem.data.local.AppStoragePermissionManager.requestStoragePermission(context) }
                )
            }
            !state.loaded && state.loadError == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                DsLoadingRow(label = stringResource(R.string.explorer_dialogs_reading))
            }
            !state.loaded -> EmptyState(DsRoundedIcons.FolderOpen, "无法打开当前目录", state.loadError ?: "") {
                DsButton(
                    text = stringResource(R.string.file_explorer_go_home),
                    onClick = { state.scope.launch { state.loadError = null; state.load("~", null) } },
                    kind = DsButtonKind.SECONDARY
                )
            }
            state.searching && state.deep && state.deepLoading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                DsLoadingRow(label = stringResource(R.string.file_explorer_searching_all_subfolders_of, folderName.toString()))
            }
            state.searching && state.deep && state.deepSearchError != null -> Box(
                Modifier.fillMaxWidth().padding(AgclioDesign.spacing.md)
            ) {
                DsHintBanner(text = state.deepSearchError.orEmpty(), tone = DsStatusTone.DANGER)
            }
            state.searching && visible.isEmpty() && state.query.isNotBlank() -> EmptyState(
                DsRoundedIcons.SearchOff, "没有匹配项",
                if (state.deep) "在 $folderName 下面没有名为「${state.query}」的内容。" else "这个文件夹里没有内容。按键盘上的搜索键可以在所有子文件夹里查找。",
                kind = DsEmptyStateKind.SEARCH
            )
            visible.isEmpty() && !state.searching -> EmptyState(
                DsRoundedIcons.FolderOpen,
                if (state.entries.isEmpty()) "这个文件夹是空的" else "这里只有隐藏文件",
                if (state.entries.isEmpty()) "点 + 新建文件或文件夹。" else "在菜单里打开「显示隐藏文件」就能看到它们。"
            )
            else -> Box(Modifier.fillMaxSize()) {
                // iOS bounce at both ends, also when the folder fits on screen. Pull-to-refresh rides on it:
                // pulling down past the top only bounces, until the pull passes refreshPullPx; letting go then refreshes.
                val listBounce = ai.antigem.ui.components.rememberBouncyOverscrollEffect()
                val refreshPullPx = with(LocalDensity.current) { 72.dp.toPx() }
                val currentRefreshing by rememberUpdatedState(state.refreshing)
                val currentReload by rememberUpdatedState { state.reload(silent = false) }
                DisposableEffect(listBounce, refreshPullPx) {
                    listBounce.onPullReleased = { dy -> if (dy >= refreshPullPx && !currentRefreshing) currentReload() }
                    onDispose { listBounce.onPullReleased = null }
                }
                val folders = visible.count { it.isDir }
                val files = visible.size - folders
                val summary = buildString {
                    append(if (folders == 1) "1 个文件夹" else "$folders 个文件夹")
                    append("  ·  ")
                    append(if (files == 1) "1 个文件" else "$files 个文件")
                    val bytes = visible.filter { !it.isDir }.sumOf { it.size }
                    if (bytes > 0) append("  ·  ${FileKinds.formatSize(bytes)}")
                    if (state.searching && state.deep && state.deepTruncated) append("  ·  还有更多结果未显示")
                }
                val rowClick: (ExplorerEntry) -> Unit = { e -> if (state.selecting) state.toggle(e) else state.openEntry(e) }
                val rowLong: (ExplorerEntry) -> Unit = { e -> state.toggle(e) }
                // FileExplorerBottomBar already applies navigationBarsPadding() into Scaffold's `padding`; only add nav bar inset if bottom padding is 0
                val extraNavBottom = if (padding.calculateBottomPadding() > 0.dp) 0.dp else WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
                val listBottomPadding = (if (state.showFloatingBottomDock) 100.dp else 24.dp) + extraNavBottom
                if (settings.grid) {
                    val gridState = rememberLazyGridState()
                    val gridCanScroll by remember(gridState) { derivedStateOf { gridState.canScrollForward || gridState.canScrollBackward } }
                    LaunchedEffect(gridState.canScrollBackward) { state.contentScrolled = gridState.canScrollBackward }
                    LazyVerticalGrid(
                        columns = GridCells.Adaptive(108.dp),
                        state = gridState,
                        contentPadding = PaddingValues(start = 8.dp, end = 8.dp, top = 6.dp, bottom = listBottomPadding),
                        modifier = Modifier.fillMaxSize().bounceWhenNotScrollable(!gridCanScroll, listBounce),
                        userScrollEnabled = gridCanScroll,
                        overscrollEffect = listBounce
                    ) {
                        // one continuous grid: folders come first through the sort order, no section headers
                        items(visible, key = { it.path }) { e ->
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
                    LaunchedEffect(rowsState.canScrollBackward) { state.contentScrolled = rowsState.canScrollBackward }
                    LazyColumn(
                        Modifier.fillMaxSize().bounceWhenNotScrollable(!rowsCanScroll, listBounce),
                        state = rowsState,
                        contentPadding = PaddingValues(top = 4.dp, bottom = listBottomPadding),
                        userScrollEnabled = rowsCanScroll,
                        overscrollEffect = listBounce
                    ) {
                        // one continuous list: folders come first through the sort order, no section headers
                        items(visible, key = { it.path }) { e ->
                            EntryRow(
                                e, state.selected.containsKey(e.path), state.selecting, settings.thumbnails,
                                dimmed = state.pickingFolder && !e.isDir, cut = e.path in cutPaths,
                                subtitleOverride = if (state.searching && state.deep) e.path.removePrefix(state.path).trim('/').substringBeforeLast('/', "").let { rel -> if (rel.isBlank()) entrySubtitle(e) else stringResource(R.string.workspace_file_search_in, rel) } else null,
                                onClick = { rowClick(e) }, onLongClick = { rowLong(e) }, onMore = { state.actionsFor = e }
                            )
                        }
                        item(key = "summary") { SummaryFooter(summary) }
                    }
                }

                // Refresh indicator isolated in its own child composable so pull-frame offsetY reads never recompose the list.
                PullRefreshIndicator(
                    listBounce = listBounce,
                    refreshPullPx = refreshPullPx,
                    refreshing = state.refreshing,
                    modifier = Modifier.align(Alignment.TopCenter)
                )
            }
        }
        if (state.showFloatingBottomDock) {
            val dockHeight = 58.dp
            Row(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                DsFloatingPopover(
                    modifier = Modifier.height(dockHeight),
                    cornerRadius = 999.dp,
                    contentPadding = PaddingValues(4.dp),
                    backdrop = true
                ) {
                    Row(
                        modifier = Modifier.fillMaxHeight(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        if (state.phoneTab) {
                            val bridgeSelected = state.side == ExplorerSide.BRIDGE
                            val phoneSelected = state.side == ExplorerSide.PHONE
                            val switchFloatingSide: (ExplorerSide) -> Unit = { target ->
                                if (target != state.side && state.busy == null) {
                                    if (state.showTabs) {
                                        val existing = state.tabs.indexOfFirst { it.side == target }
                                        if (existing >= 0) state.openTab(existing) else state.addTab(target)
                                    } else {
                                        state.switchSide(target)
                                    }
                                }
                            }
                            FloatingExplorerTab(
                                icon = if (state.isRemote) DsRoundedIcons.Monitor else DsRoundedIcons.Terminal,
                                label = bridgeTabName(context),
                                selected = bridgeSelected,
                                enabled = state.busy == null,
                                onClick = { switchFloatingSide(ExplorerSide.BRIDGE) }
                            )
                            FloatingExplorerTab(
                                icon = DsRoundedIcons.Device,
                                label = phoneTabName(context),
                                selected = phoneSelected,
                                enabled = state.busy == null,
                                onClick = { switchFloatingSide(ExplorerSide.PHONE) }
                            )
                        } else {
                            val atHome = state.path == state.home || state.path == "~"
                            FloatingExplorerTab(
                                icon = DsRoundedIcons.Home,
                                label = stringResource(R.string.workspace_file_home),
                                selected = atHome,
                                enabled = state.busy == null,
                                onClick = { if (!atHome) state.go("~") }
                            )
                            FloatingExplorerTab(
                                icon = DsRoundedIcons.Folder,
                                label = stringResource(R.string.agy_cloud_ui_projects),
                                selected = !atHome,
                                enabled = state.busy == null,
                                onClick = {
                                    state.placesOpen = true
                                    state.scope.launch { state.roots = state.src().roots().second }
                                }
                            )
                        }
                    }
                }
                DsFloatingPopover(
                    modifier = Modifier.size(dockHeight),
                    cornerRadius = 999.dp,
                    contentPadding = PaddingValues(0.dp),
                    backdrop = true
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .clip(CircleShape)
                            .clickable(role = androidx.compose.ui.semantics.Role.Button) { state.searching = true },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = DsRoundedIcons.Search,
                            contentDescription = stringResource(R.string.browser_screen_search),
                            tint = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(22.dp)
                        )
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
