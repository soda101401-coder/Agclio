package ai.antigem.ui.files

import ai.antigem.core.resources.R
import ai.antigem.data.daemon.ProjectItem
import ai.antigem.data.files.*
import ai.antigem.ui.designsystem.DsEdge
import ai.antigem.ui.designsystem.DsMaterialHost
import ai.antigem.ui.designsystem.LocalMaterialPageActive
import ai.antigem.ui.designsystem.DsFullScreenDialog
import ai.antigem.ui.designsystem.animatedProgress
import ai.antigem.ui.designsystem.dsEdgeMaterial
import ai.antigem.ui.designsystem.dsMaterialSource
import ai.antigem.ui.designsystem.rememberDsScrollDockCollapseState
import ai.antigem.ui.designsystem.rememberRouteMotionSettled
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsSegmentedContent
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/** Files picked with Copy / Cut, shared by every explorer (copy in the Files screen, paste in a picker). */
object ExplorerClipboard {
    val entries = mutableStateListOf<ExplorerEntry>()
    var move by mutableStateOf(false)
    /** Which side they are on (this phone, or the bridge's machine): pasting on the other side copies across. */
    var side by mutableStateOf(ExplorerSide.BRIDGE)
    private var connection: String? = null
    private var homeMarker: String? = null

    fun isCurrent(): Boolean = side == ExplorerSide.PHONE ||
        (connection == ai.antigem.data.local.RustPublicServices.editorConnectionScope() &&
            homeMarker == ai.antigem.data.local.RustPublicServices.homeMutationMarker(entries.map { it.path }))

    fun set(list: List<ExplorerEntry>, move: Boolean, side: ExplorerSide = ExplorerSide.BRIDGE) {
        entries.clear()
        entries.addAll(list)
        this.move = move
        this.side = side
        connection = if (side == ExplorerSide.BRIDGE) ai.antigem.data.local.RustPublicServices.editorConnectionScope() else null
        homeMarker = if (side == ExplorerSide.BRIDGE) ai.antigem.data.local.RustPublicServices.homeMutationMarker(list.map { it.path }) else null
    }

    fun clear() { entries.clear(); connection = null; homeMarker = null }
}

/** The side the explorer on screen shows (thumbnails and dialogs read files from it). */
val LocalExplorerSide = staticCompositionLocalOf { ExplorerSide.BRIDGE }

/**
 * The file explorer. One component serves the Files screen and every picker:
 * - [onConfirmFolder]: a "choose this folder" bar (open as project, pick a destination, import shared files here)
 * - [onPickFile]: tapping a file picks it
 * - [onPickFiles]: tapping a file picks it; a long press selects several, picked together with [pickFilesLabel]
 * - [onSave]: a file name field and a "Save here" bar
 * - [onOpenedInIde] / [onOpenFolderInIde]: the IDE options, and what happens after a file or folder is opened there
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FileExplorer(
    stateKey: String,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    initialPath: String? = null,
    isVisible: Boolean = true,
    inDialog: Boolean = false,
    title: String? = null,
    confirmLabel: String = stringResource(R.string.workspace_file_choose_folder),
    onConfirmFolder: ((String) -> Unit)? = null,
    onPickFile: ((ExplorerEntry) -> Unit)? = null,
    onPickFiles: ((List<ExplorerEntry>) -> Unit)? = null,
    pickFilesLabel: String = stringResource(R.string.workspace_file_pick),
    saveFileName: String? = null,
    onSave: ((folder: String, name: String) -> Unit)? = null,
    onOpenedInIde: (() -> Unit)? = null,
    onOpenFolderInIde: ((String) -> Unit)? = null,
    onProjectCreated: ((ProjectItem) -> Unit)? = null,
    showClipboard: Boolean = true,
    /** Server mode: a "This phone" tab next to the bridge machine's files (copy and move between them). */
    allowPhoneTab: Boolean = false,
    initialSide: ExplorerSide = ExplorerSide.BRIDGE,
    /** Like [onConfirmFolder], with the side the chosen folder is on (a destination picker with both tabs). */
    onConfirmFolderAt: ((String, ExplorerSide) -> Unit)? = null,
    allowHomeDestination: Boolean = false
) {
    val dialogSnackbar = if (inDialog) remember { SnackbarHostState() } else null
    val activeSnackbar = dialogSnackbar ?: ai.antigem.ui.components.LocalSnackbarHostState.current
    val config = FileExplorerConfig(
        stateKey = stateKey,
        onClose = onClose,
        modifier = modifier,
        initialPath = initialPath,
        isVisible = isVisible,
        inDialog = inDialog,
        title = title,
        confirmLabel = confirmLabel,
        onConfirmFolder = onConfirmFolder,
        onPickFile = onPickFile,
        onPickFiles = onPickFiles,
        pickFilesLabel = pickFilesLabel,
        saveFileName = saveFileName,
        onSave = onSave,
        onOpenedInIde = onOpenedInIde,
        onOpenFolderInIde = onOpenFolderInIde,
        onProjectCreated = onProjectCreated,
        showClipboard = showClipboard,
        allowPhoneTab = allowPhoneTab,
        initialSide = initialSide,
        onConfirmFolderAt = onConfirmFolderAt,
        allowHomeDestination = allowHomeDestination,
    )
    CompositionLocalProvider(ai.antigem.ui.components.LocalSnackbarHostState provides activeSnackbar) {
        FileExplorerBody(config)
    }
}

private data class FileExplorerConfig(
    val stateKey: String,
    val onClose: () -> Unit,
    val modifier: Modifier,
    val initialPath: String?,
    val isVisible: Boolean,
    val inDialog: Boolean,
    val title: String?,
    val confirmLabel: String,
    val onConfirmFolder: ((String) -> Unit)?,
    val onPickFile: ((ExplorerEntry) -> Unit)?,
    val onPickFiles: ((List<ExplorerEntry>) -> Unit)?,
    val pickFilesLabel: String,
    val saveFileName: String?,
    val onSave: ((folder: String, name: String) -> Unit)?,
    val onOpenedInIde: (() -> Unit)?,
    val onOpenFolderInIde: ((String) -> Unit)?,
    val onProjectCreated: ((ProjectItem) -> Unit)?,
    val showClipboard: Boolean,
    val allowPhoneTab: Boolean,
    val initialSide: ExplorerSide,
    val onConfirmFolderAt: ((String, ExplorerSide) -> Unit)?,
    val allowHomeDestination: Boolean,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FileExplorerBody(config: FileExplorerConfig) {
    val stateKey = config.stateKey
    val onClose = config.onClose
    val modifier = config.modifier
    val isVisible = config.isVisible
    val inDialog = config.inDialog
    val title = config.title
    val confirmLabel = config.confirmLabel
    val pickFilesLabel = config.pickFilesLabel
    val state = rememberFileExplorerState(
        stateKey = config.stateKey,
        initialPath = config.initialPath,
        inDialog = config.inDialog,
        allowPhoneTab = config.allowPhoneTab,
        initialSide = config.initialSide,
        allowHomeDestination = config.allowHomeDestination,
        showClipboard = config.showClipboard,
        saveFileName = config.saveFileName,
        onClose = config.onClose,
        onConfirmFolder = config.onConfirmFolder,
        onPickFile = config.onPickFile,
        onPickFiles = config.onPickFiles,
        onSave = config.onSave,
        onOpenedInIde = config.onOpenedInIde,
        onOpenFolderInIde = config.onOpenFolderInIde,
        onProjectCreated = config.onProjectCreated,
        onConfirmFolderAt = config.onConfirmFolderAt
    )

    val routeSettled by rememberRouteMotionSettled()
    val openingRequestedFolder = ExplorerNav.request.value?.first == stateKey
    LaunchedEffect(isVisible, routeSettled) {
        if (!isVisible || !routeSettled) return@LaunchedEffect
        // The explicit jump owns this entry, even if its effect has consumed the request already.
        if (openingRequestedFolder || ExplorerNav.request.value?.first == stateKey) return@LaunchedEffect
        if (!state.loaded) {
            if (!state.load(state.path, null) && state.path != "~") {
                // the remembered folder is gone: start at home and say why
                val missing = state.path
                if (state.load("~", null)) state.snack(state.context.getString(R.string.workspace_file_missing_home, missing))
            }
        } else {
            state.reload()
        }
    }

    // "Show in Files" and similar requests from elsewhere in the app
    val navRequest by ExplorerNav.request.collectAsStateWithLifecycle()
    LaunchedEffect(navRequest) {
        val (key, target) = navRequest ?: return@LaunchedEffect
        if (key != stateKey) return@LaunchedEffect
        ExplorerNav.consume()
        if (state.searching) state.closeSearch()
        val targetSide = if (
            !ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint() &&
            !ai.antigem.data.local.RustPublicServices.isManagedFilePath(target) &&
            (target.startsWith("/storage/") || target.startsWith("/sdcard/"))
        ) ExplorerSide.PHONE else ExplorerSide.BRIDGE
        if (state.side != targetSide) {
            val t = state.tabs.indexOfFirst { it.side == targetSide }
            if (state.multiTab && t >= 0) { state.activeTab = t; state.saveTabs() }
            state.side = targetSide; state.history.clear(); state.loaded = false
        }
        state.dockPage = FileDockPage.HOME
        if (!state.loaded) state.path = target
        val from = if (state.loaded) state.path else null
        // consume() just changed navRequest, which cancels this effect: load in the explorer's own scope
        state.scope.launch {
            if (state.load(target, pushFrom = from)) return@launch
            state.snack(state.context.getString(R.string.workspace_file_cannot_open, target))
            // nothing shown yet: fall back to home instead of an empty screen
            if (!state.loaded && target != "~") state.load("~", null)
        }
    }

    val listingSettings = state.settings
    val foldersFirst = state.pickingFolder || listingSettings.foldersFirst
    val sortSettings = remember(listingSettings.sortBy, listingSettings.descending, foldersFirst, listingSettings.showHidden) {
        listingSettings.copy(foldersFirst = foldersFirst)
    }
    // Keep the previous sorted list on frame 0 while recomputing off the main thread.
    val shown by produceState<List<ExplorerEntry>>(
        initialValue = emptyList(),
        state.entries,
        sortSettings
    ) {
        val entriesSnapshot = state.entries.toList()
        value = withContext(Dispatchers.Default) {
            arrange(entriesSnapshot, sortSettings)
        }
    }
    val visible: List<ExplorerEntry> by produceState(
        initialValue = shown,
        state.searching,
        state.deep,
        state.deepResults,
        state.query,
        shown
    ) {
        when {
            state.searching && state.deep -> value = state.deepResults.orEmpty()
            state.searching && state.query.isNotBlank() -> {
                val needle = state.query.trim()
                val snapshot = shown
                delay(100L)
                value = withContext(Dispatchers.Default) {
                    snapshot.filter { it.name.contains(needle, ignoreCase = true) }
                }
            }
            else -> value = shown
        }
    }
    val crumbs = remember(state.path, state.home) { crumbsFor(state.path, state.home) }
    val folderName = crumbs.lastOrNull()?.label ?: state.path

    BackHandler(enabled = isVisible && (state.isProjectsPage || state.selecting || state.searching || state.history.isNotEmpty() || inDialog)) {
        when {
            state.isProjectsPage -> state.dockPage = FileDockPage.HOME
            state.selecting -> state.selected.clear()
            state.searching -> state.closeSearch()
            state.goBack() -> Unit
            else -> onClose()
        }
    }

    val dockLockedExpanded = !state.showFloatingBottomDock || state.selecting || state.searching
    val dockCollapse = rememberDsScrollDockCollapseState(lockedExpanded = dockLockedExpanded)
    val dockCollapseProgress by dockCollapse.animatedProgress(lockedExpanded = dockLockedExpanded)
    LaunchedEffect(state.path, state.side, state.dockPage) {
        dockCollapse.expand()
    }

    val materialVisible = LocalMaterialPageActive.current ?: isVisible
    DsMaterialHost(enabled = materialVisible) {
        SubcomposeLayout(
            modifier = modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
        ) { constraints ->
            val layoutWidth = constraints.maxWidth
            val layoutHeight = constraints.maxHeight
            val looseConstraints = constraints.copy(minWidth = 0, minHeight = 0)

            val topPlaceables = subcompose(FileExplorerSlot.TopBar) {
                Box(modifier = Modifier.fillMaxWidth()) {
                    FileExplorerTopBar(
                        state = state,
                        title = title,
                        pickFilesLabel = pickFilesLabel,
                        visible = visible,
                        crumbs = crumbs,
                        folderName = folderName,
                        isVisible = materialVisible
                    )
                }
            }.map { it.measure(looseConstraints) }
            val topOverlayHeight = (topPlaceables.maxOfOrNull { it.height } ?: 0).toDp()

            val bottomPlaceables = subcompose(FileExplorerSlot.BottomBar) {
                Box(modifier = Modifier.fillMaxWidth()) {
                    val hasFloatingBottomSurface = state.showFloatingBottomDock ||
                        (state.selecting && state.onPickFiles == null) ||
                        (state.onConfirmFolder != null && !state.selecting)
                    if (hasFloatingBottomSurface) {
                        Box(
                            modifier = Modifier
                                .matchParentSize()
                                .dsEdgeMaterial(
                                    base = MaterialTheme.colorScheme.background,
                                    edge = DsEdge.Bottom,
                                    backdrop = materialVisible,
                                    solidFraction = 0f
                                )
                        )
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .navigationBarsPadding()
                            .displayCutoutPadding()
                            .imePadding()
                    ) {
                        if (inDialog) {
                            ai.antigem.ui.components.AppNotificationSnackbarHost(state = state.snackbar)
                        }
                        FileExplorerBottomBar(
                            state = state,
                            folderName = folderName,
                            confirmLabel = confirmLabel,
                            dockCollapseProgress = { dockCollapseProgress },
                            onExpandDock = { dockCollapse.expand() }
                        )
                    }
                }
            }.map { it.measure(looseConstraints) }
            val bottomOverlayHeight = (bottomPlaceables.maxOfOrNull { it.height } ?: 0).toDp()

            val contentPlaceables = subcompose(FileExplorerSlot.Content) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .nestedScroll(dockCollapse.connection)
                        .dsMaterialSource(materialVisible)
                ) {
                    ai.antigem.ui.designsystem.DsClearMaterialBackdrop {
                        CompositionLocalProvider(LocalExplorerSide provides state.side) {
                            val activeDockPage = if (state.isProjectsPage) FileDockPage.PROJECTS else FileDockPage.HOME
                            DsSegmentedContent(
                                selected = activeDockPage,
                                indexOf = { it.ordinal },
                                modifier = Modifier.fillMaxSize(),
                                label = "file_explorer_dock_page"
                            ) { page ->
                                if (page == FileDockPage.PROJECTS) {
                                    FileExplorerProjectsPage(
                                        state = state,
                                        topOverlayPadding = topOverlayHeight,
                                        bottomOverlayPadding = bottomOverlayHeight,
                                        onOpenPath = { targetPath ->
                                            state.dockPage = FileDockPage.HOME
                                            if (targetPath.trimEnd('/') != state.path.trimEnd('/')) {
                                                state.go(targetPath)
                                            }
                                        },
                                        modifier = Modifier.fillMaxSize()
                                    )
                                } else {
                                    FileExplorerContent(
                                        state = state,
                                        topOverlayPadding = topOverlayHeight,
                                        bottomOverlayPadding = bottomOverlayHeight,
                                        visible = visible,
                                        folderName = folderName,
                                        modifier = Modifier.fillMaxSize()
                                    )
                                }
                            }
                        }
                    }
                }
            }.map { it.measure(constraints) }

            layout(layoutWidth, layoutHeight) {
                contentPlaceables.forEach { it.placeRelative(0, 0, zIndex = 0f) }
                topPlaceables.forEach { it.placeRelative((layoutWidth - it.width) / 2, 0, zIndex = 1f) }
                bottomPlaceables.forEach {
                    it.placeRelative((layoutWidth - it.width) / 2, layoutHeight - it.height, zIndex = 1f)
                }
            }
        }
    }

    FileExplorerOverlays(state = state, folderName = folderName)
}

/** [FileExplorer] as a full-screen dialog, for pickers opened from other screens. */
@Composable
fun FileExplorerDialog(
    stateKey: String,
    onDismiss: () -> Unit,
    initialPath: String? = null,
    title: String? = null,
    confirmLabel: String = stringResource(R.string.workspace_file_choose_folder),
    onConfirmFolder: ((String) -> Unit)? = null,
    onPickFile: ((ExplorerEntry) -> Unit)? = null,
    onPickFiles: ((List<ExplorerEntry>) -> Unit)? = null,
    pickFilesLabel: String = stringResource(R.string.workspace_file_pick),
    saveFileName: String? = null,
    onSave: ((folder: String, name: String) -> Unit)? = null,
    onOpenedInIde: (() -> Unit)? = null,
    onOpenFolderInIde: ((String) -> Unit)? = null,
    onProjectCreated: ((ProjectItem) -> Unit)? = null,
    showClipboard: Boolean = true,
    allowPhoneTab: Boolean = false,
    initialSide: ExplorerSide = ExplorerSide.BRIDGE,
    onConfirmFolderAt: ((String, ExplorerSide) -> Unit)? = null,
    allowHomeDestination: Boolean = false
) {
    DsFullScreenDialog(
        onDismissRequest = onDismiss,
        systemBarSurfaceColor = MaterialTheme.colorScheme.background
    ) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            FileExplorer(
                stateKey = stateKey,
                onClose = onDismiss,
                initialPath = initialPath,
                inDialog = true,
                title = title,
                confirmLabel = confirmLabel,
                onConfirmFolder = onConfirmFolder,
                onPickFile = onPickFile,
                onPickFiles = onPickFiles,
                pickFilesLabel = pickFilesLabel,
                saveFileName = saveFileName,
                onSave = onSave,
                onOpenedInIde = onOpenedInIde,
                onOpenFolderInIde = onOpenFolderInIde,
                onProjectCreated = onProjectCreated,
                showClipboard = showClipboard,
                allowPhoneTab = allowPhoneTab,
                initialSide = initialSide,
                onConfirmFolderAt = onConfirmFolderAt,
                allowHomeDestination = allowHomeDestination
            )
        }
    }
}

private enum class FileExplorerSlot { TopBar, BottomBar, Content }
