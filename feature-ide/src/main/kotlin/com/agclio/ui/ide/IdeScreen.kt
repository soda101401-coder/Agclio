package com.agclio.ui.ide

import com.agclio.data.daemon.IdeApiClient
import com.agclio.data.daemon.IdeDaemonManager
import com.agclio.data.daemon.OpenTab
import com.agclio.data.daemon.TabDiskUpdateResult
import com.agclio.data.files.FileKind
import com.agclio.data.files.FileKinds
import com.agclio.data.ide.RunConfigManager
import com.agclio.data.ide.RunConfiguration
import com.agclio.data.local.LocalPtySession
import com.agclio.domain.model.Conversation
import com.agclio.theme.AppColors
import com.agclio.ui.designsystem.dsMaterialSource
import com.agclio.ui.designsystem.DsExpandableContent
import android.content.Context
import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Scaffold
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.agclio.ui.designsystem.rememberRouteMotionSettled
import kotlinx.coroutines.delay
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

private val EmptyConversationsFlow: StateFlow<List<Conversation>> = MutableStateFlow(emptyList())

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun IdeScreen(
    conversations: StateFlow<List<Conversation>> = EmptyConversationsFlow,
    onProjectChanged: (String) -> Unit = {},
    isVisible: Boolean = true,
    onNavigateToChat: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()

    val allProjects by IdeDaemonManager.projects.collectAsStateWithLifecycle()
    val activeProject by IdeDaemonManager.activeProject.collectAsStateWithLifecycle()
    val openTabs by remember {
        IdeDaemonManager.openTabs
            .map { tabs ->
                tabs.map { tab ->
                    tab.copy(
                        content = "",
                        originalContent = "",
                        diskContentOnConflict = ""
                    )
                }
            }
            .distinctUntilChanged()
    }.collectAsStateWithLifecycle(
        initialValue = IdeDaemonManager.openTabs.value.map { tab ->
            tab.copy(content = "", originalContent = "", diskContentOnConflict = "")
        }
    )
    val activeTabPath by IdeDaemonManager.activeTabPath.collectAsStateWithLifecycle()
    val activeTab by remember(activeTabPath) {
        IdeDaemonManager.openTabs
            .map { tabs -> tabs.find { it.path == activeTabPath } }
            .distinctUntilChanged()
    }.collectAsStateWithLifecycle(
        initialValue = IdeDaemonManager.openTabs.value.find { it.path == activeTabPath }
    )
    val sourceLocation by IdeDaemonManager.sourceLocation.collectAsStateWithLifecycle()
    val commitReference by IdeDaemonManager.commitReference.collectAsStateWithLifecycle()

    var isWordWrap by remember { mutableStateOf(false) }
    var showFileManager by remember { mutableStateOf(false) }
    var saveAsDialogTab by remember { mutableStateOf<OpenTab?>(null) }
    var closeAfterSaveAs by remember { mutableStateOf(false) }
    var tabToClose by remember { mutableStateOf<OpenTab?>(null) }
    var conflictDialogTab by remember { mutableStateOf<OpenTab?>(null) }
    var autoUpdateNotification by remember { mutableStateOf<String?>(null) }
    var currentEditorView by remember { mutableStateOf<CodeEditorView?>(null) }
    val resumeOwner = EditorWorkspaceResume(activeProject, isVisible, activeTabPath, currentEditorView)
    var canUndo by remember { mutableStateOf(false) }
    var canRedo by remember { mutableStateOf(false) }
    var showFindBar by remember { mutableStateOf(false) }
    var findQuery by remember { mutableStateOf("") }
    var isCaseSensitive by remember { mutableStateOf(false) }
    var searchMatchCount by remember { mutableIntStateOf(0) }
    var currentMatchIndex by remember { mutableIntStateOf(-1) }
    val tabListState = rememberLazyListState()

    var showAddProfileDialog by remember { mutableStateOf(false) }
    var selectedProfileName by remember { mutableStateOf<String?>(null) }
    // The IDE's run goes through RunManager (so the Run panel shows it too); closing the runner here still stops it
    var currentRun by remember { mutableStateOf<IdeRunSelection.Visible?>(null) }
    var pendingIdeRun by remember { mutableStateOf<Job?>(null) }
    val allRuns by com.agclio.data.run.RunManager.runs.collectAsStateWithLifecycle()
    val projectPath = activeProject?.path
    val shownConnection = com.agclio.data.local.RustPublicServices.editorConnectionScope()
    val launchedHere = currentRun?.takeIf { it.projectPath == projectPath &&
        it.workspaceKey == resumeOwner?.key && it.connection == shownConnection }?.run
    val shownRun = launchedHere?.let { launch -> allRuns.firstOrNull { it.session === launch.session && it.id == launch.id } }
        ?: resumeOwner?.let { IdeRunSelection.previous(it, allRuns) }
    val runnerSession: LocalPtySession? = shownRun?.session
    fun closeIdeRun() {
        pendingIdeRun?.cancel()
        pendingIdeRun = null
        shownRun?.let {
            IdeRunSelection.forget(it)
            com.agclio.data.run.RunManager.remove(it.id)
        }
        currentRun = null
    }
    var runnerHeightFraction by remember { mutableFloatStateOf(0.5f) }
    var isRunnerMaximized by remember { mutableStateOf(true) }
    var lastExecutedProfile by remember { mutableStateOf<RunConfiguration?>(null) }

    // Ready-made commands for the project's kind (Flutter, React Native, Gradle, npm…), as in the Run panel's Suggested
    var suggestedRuns by remember { mutableStateOf<List<Pair<String, com.agclio.data.run.RunTemplate>>>(emptyList()) }
    LaunchedEffect(activeProject?.path) {
        val path = activeProject?.path
        suggestedRuns = if (path.isNullOrBlank()) emptyList() else
            com.agclio.data.run.RunTemplates.detect(context, path).flatMap { g -> g.templates.map { g.kind to it } }
    }

    fun executeRun(profile: RunConfiguration) {
        lastExecutedProfile = profile
        val projectPath = activeProject?.path ?: ""
        val rawCmd = profile.command ?: ""
        val resolvedCmd = if (rawCmd.isNotBlank()) {
            RunConfigManager.resolveVariables(rawCmd, activeTabPath, projectPath)
        } else {
            val fallback = activeTabPath?.let { RunConfigManager.getDefaultRunnerForFile(it, projectPath) }
            RunConfigManager.resolveVariables(fallback?.command ?: "bash", activeTabPath, projectPath)
        }
        val resolvedCwd = RunConfigManager.resolveWorkingDir(profile.cwd, activeTabPath, projectPath)

        closeIdeRun()
        val project = activeProject?.path
        val owner = resumeOwner
        pendingIdeRun = coroutineScope.launch(start = CoroutineStart.UNDISPATCHED) {
            val run = try {
                val ownedWorkspace = if (owner != null && project != null) kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    owner.key.takeIf { com.agclio.data.local.LocalEditorWorkspace.capture(context, project) == owner &&
                        owner.ownsDirectory(context, resolvedCwd.orEmpty()) }
                } else null
                com.agclio.data.run.RunManager.start(
                    context, profile.name, RunConfigManager.commandWithOptions(resolvedCmd, profile.args, profile.env), resolvedCwd.orEmpty(), origin = "ide", editorWorkspaceKey = ownedWorkspace
                )
            } catch (c: CancellationException) {
                throw c
            } catch (_: Exception) {
                com.agclio.ui.components.AppToastHelper.showToast(
                    context.getString(com.agclio.core.resources.R.string.run_screen_a_run_failed),
                    com.agclio.ui.components.ChatToastType.ERROR
                )
                return@launch
            }
            currentRun = IdeRunSelection.Visible(project, owner?.key, shownConnection, run)
            if (owner != null && project != null) {
                val verified = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    com.agclio.data.local.LocalEditorWorkspace.capture(context, project) == owner &&
                        owner.ownsDirectory(context, run.folder)
                }
                if (verified && com.agclio.data.run.RunManager.find(run.id)?.session === run.session) {
                    IdeRunSelection.remember(owner, run)
                }
            }
        }
    }

    val findFocusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    val focusCoordinator = com.agclio.ui.components.LocalAppFocusCoordinator.current

    // Ensure off-screen native CodeEditor never holds Android View focus or IME InputConnection
    LaunchedEffect(isVisible, currentEditorView) {
        val editor = currentEditorView?.editor ?: currentEditorView ?: return@LaunchedEffect
        editor.isFocusable = isVisible
        editor.isFocusableInTouchMode = isVisible
        if (!isVisible) {
            currentEditorView?.editor?.clearFocus()
            currentEditorView?.clearFocus()
        }
    }

    DisposableEffect(focusCoordinator, showFindBar, currentEditorView) {
        focusCoordinator.registerScreen(
            mode = com.agclio.AppViewMode.IDE,
            isNativeViewHost = true,
            onRequestFocus = {
                if (showFindBar) {
                    runCatching { findFocusRequester.requestFocus(); true }.getOrDefault(false)
                } else {
                    val editor = currentEditorView?.editor ?: currentEditorView
                    if (editor != null) {
                        editor.isFocusable = true
                        editor.isFocusableInTouchMode = true
                        val ok = editor.requestFocus()
                        if (ok) {
                            val imm = editor.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                            imm?.showSoftInput(editor, InputMethodManager.SHOW_IMPLICIT)
                        }
                        ok
                    } else false
                }
            },
            onClearFocus = {
                currentEditorView?.editor?.clearFocus()
                currentEditorView?.clearFocus()
                focusManager.clearFocus(force = true)
            }
        )
        onDispose {
            focusCoordinator.unregisterScreen(com.agclio.AppViewMode.IDE)
        }
    }

    androidx.activity.compose.BackHandler(enabled = isVisible && runnerSession != null) {
        closeIdeRun()
    }

    // Auto-scroll active tab into view when activeTabPath or tabs change
    LaunchedEffect(activeTabPath, openTabs.size) {
        if (activeTabPath != null) {
            val idx = openTabs.indexOfFirst { it.path == activeTabPath }
            if (idx >= 0) {
                tabListState.animateScrollToItem(idx)
            }
        }
    }

    fun refreshProjects() {
        coroutineScope.launch {
            IdeDaemonManager.loadProjects(conversations.value)
        }
    }

    // Refresh on visible entry or app resume. Chat owns the shared reconnect subscription.
    val routeSettled by rememberRouteMotionSettled()
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(isVisible, routeSettled, lifecycleOwner, conversations) {
        if (!isVisible || !routeSettled) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            delay(60L)
            IdeDaemonManager.loadProjects(conversations.value)
        }
    }

    // Detect external edits only while the editor is actually visible.
    LaunchedEffect(isVisible, routeSettled, activeProject?.path, activeTabPath, lifecycleOwner) {
        if (!isVisible || !routeSettled) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            delay(120L)
            while (true) {
                val currentTab = IdeDaemonManager.openTabs.value.find { it.path == activeTabPath }
                if (currentTab != null && !currentTab.isDiff && !currentTab.isExternal &&
                    currentTab.editorScope != null) {
                    val disk = IdeApiClient.readFileDetailed(currentTab.path, currentTab.originalHash)
                    val editor = currentEditorView
                    if (editor != null && editor.currentFilePath() == currentTab.path && editor.hasPendingContent()) {
                        val live = editor.flushPendingContent()
                        if (live != null) {
                            IdeDaemonManager.updateTabContentImmediate(currentTab.path, live)
                        }
                    }
                    val latest = IdeDaemonManager.openTabs.value.find { it.path == currentTab.path }
                    if (disk != null && disk.category == "text" && latest != null &&
                        latest.editorScope == currentTab.editorScope && latest.homeMarker == currentTab.homeMarker &&
                        latest.originalHash == currentTab.originalHash &&
                        (disk.hash.isBlank() || disk.hash != latest.originalHash)) {
                        val res = IdeDaemonManager.updateTabFromDiskAsync(currentTab.path, disk.content, disk.hash)
                        if (res == TabDiskUpdateResult.AUTO_UPDATED) {
                            autoUpdateNotification = "${currentTab.name} reloaded from disk"
                        }
                    }
                }
                delay(3000)
            }
        }
    }

    // Auto-dismiss reload notification banner after 3 seconds
    LaunchedEffect(autoUpdateNotification) {
        if (autoUpdateNotification != null) {
            delay(3000)
            autoUpdateNotification = null
        }
    }

    val activeName = activeTab?.name.orEmpty()
    val isImageFile = FileKinds.of(activeName) == FileKind.IMAGE
    val isSvgFile = FileKinds.extOf(activeName) == "svg"
    var showSvgSource by remember(activeTabPath) { mutableStateOf(false) }
    val findBarVisible = showFindBar && activeTab != null && !isImageFile && !(isSvgFile && !showSvgSource)
    androidx.activity.compose.BackHandler(enabled = isVisible && findBarVisible && runnerSession == null) {
        showFindBar = false
        findQuery = ""
        currentEditorView?.stopSearch()
        searchMatchCount = 0
        currentMatchIndex = -1
        keyboardController?.hide()
    }

    var binaryWarningDialog by remember { mutableStateOf<BinaryWarningTab?>(null) }

    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    LaunchedEffect(isVisible) {
        if (!isVisible) drawerState.snapTo(DrawerValue.Closed)
    }

    com.agclio.theme.DarkWorkspaceTheme {
    com.agclio.ui.designsystem.DsMaterialHost(
        enabled = isVisible,
        sourceFill = AppColors.current.editorBg,
    ) {
    if (isVisible) commitReference?.let { reference ->
        CommitReferenceDialog(reference) { IdeDaemonManager.dismissCommitReference(reference) }
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        gesturesEnabled = isVisible && (drawerState.isOpen || runnerSession == null),
        drawerContent = {
            IdeNavigationDrawerSheet(
                drawerState = drawerState,
                activeProject = activeProject,
                allProjects = allProjects,
                isVisible = isVisible,
                coroutineScope = coroutineScope,
                onProjectChanged = onProjectChanged,
                onOpenFileManager = { showFileManager = true }
            )
        }
    ) {
        Scaffold(
            topBar = {
                IdeScreenTopBar(
                    activeTab = activeTab,
                    activeProject = activeProject,
                    hasMultipleTabs = openTabs.size > 1,
                    isImageFile = isImageFile,
                    isSvgFile = isSvgFile,
                    showSvgSource = showSvgSource,
                    onToggleSvgSource = { showSvgSource = !showSvgSource },
                    isWordWrap = isWordWrap,
                    onToggleWordWrap = { isWordWrap = !isWordWrap },
                    onOpenFindBar = { showFindBar = true },
                    currentEditorView = currentEditorView,
                    onRequestSaveAs = { tab ->
                        closeAfterSaveAs = false
                        saveAsDialogTab = tab
                    },
                    onConflictDetected = { conflictDialogTab = it },
                    onToggleDrawer = {
                        coroutineScope.launch {
                            if (drawerState.isClosed) drawerState.open() else drawerState.close()
                        }
                    },
                    coroutineScope = coroutineScope
                )
            },
            containerColor = AppColors.current.editorBg,
            // Navigation bars + IME, so the dark editor extends behind the gesture pill and the soft keyboard doesn't cover it
            contentWindowInsets = WindowInsets.statusBars.union(WindowInsets.navigationBars).union(WindowInsets.displayCutout).let { base -> if (isVisible) base.union(WindowInsets.ime) else base }
        ) { paddingValues ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(paddingValues)
                    // The run terminal pads navigation bars/IME itself; don't let it add the bar twice
                    .consumeWindowInsets(paddingValues)
            ) {
                // Code Editor & Tabs Area
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .dsMaterialSource(visible = isVisible)
                        .background(com.agclio.theme.AppColors.current.editorBg)
                ) {
                    // Open File Tabs Bar
                    DsExpandableContent(expanded = openTabs.size > 1) {
                        IdeOpenTabsBar(
                            openTabs = openTabs,
                            activeTabPath = activeTabPath,
                            tabListState = tabListState,
                            onCloseTab = { tab ->
                                if (currentEditorView?.currentFilePath() == tab.path) {
                                    currentEditorView?.flushPendingContent()?.let { live ->
                                        IdeDaemonManager.updateTabContentImmediate(tab.path, live)
                                    }
                                }
                                val latest = IdeDaemonManager.openTabs.value.find { it.path == tab.path } ?: tab
                                if (latest.isModified) {
                                    tabToClose = latest
                                } else {
                                    IdeDaemonManager.closeTab(tab.path)
                                }
                            }
                        )
                    }

                    // Interactive Find in File Bar
                    DsExpandableContent(expanded = findBarVisible) {
                        IdeFindInFileBar(
                            findQuery = findQuery,
                            onFindQueryChange = { findQuery = it },
                            isCaseSensitive = isCaseSensitive,
                            onCaseSensitiveChange = { isCaseSensitive = it },
                            searchMatchCount = searchMatchCount,
                            currentMatchIndex = currentMatchIndex,
                            findFocusRequester = findFocusRequester,
                            currentEditorView = currentEditorView,
                            onResetSearchCounts = {
                                searchMatchCount = 0
                                currentMatchIndex = -1
                            },
                            onClose = {
                                showFindBar = false
                                findQuery = ""
                                currentEditorView?.stopSearch()
                                searchMatchCount = 0
                                currentMatchIndex = -1
                            }
                        )
                    }

                    IdeEditorContentArea(
                        activeTab = activeTab,
                        activeProject = activeProject,
                        isImageFile = isImageFile,
                        isSvgFile = isSvgFile,
                        showSvgSource = showSvgSource,
                        onShowSvgSource = { showSvgSource = true },
                        isWordWrap = isWordWrap,
                        isVisible = isVisible,
                        sourceLocation = sourceLocation,
                        showFindBar = showFindBar,
                        findQuery = findQuery,
                        isCaseSensitive = isCaseSensitive,
                        autoUpdateNotification = autoUpdateNotification,
                        currentEditorView = currentEditorView,
                        onEditorViewChange = { currentEditorView = it },
                        onUndoRedoStateChange = { u, r ->
                            canUndo = u
                            canRedo = r
                        },
                        onSearchResultChange = { count, idx ->
                            searchMatchCount = count
                            currentMatchIndex = idx
                        },
                        onOpenConflictDialog = { conflictDialogTab = it },
                        coroutineScope = coroutineScope,
                        openTabs = openTabs
                    )
                }

                IdeScreenDialogs(
                    tabToClose = tabToClose,
                    onDismissTabToClose = { tabToClose = null },
                    onRequestSaveAsForClose = { target ->
                        closeAfterSaveAs = true
                        saveAsDialogTab = target
                    },
                    conflictDialogTab = conflictDialogTab,
                    onConflictDialogTabChange = { conflictDialogTab = it },
                    showFileManager = showFileManager,
                    onDismissFileManager = { showFileManager = false },
                    saveAsDialogTab = saveAsDialogTab,
                    closeAfterSaveAs = closeAfterSaveAs,
                    onClearSaveAsDialog = {
                        closeAfterSaveAs = false
                        saveAsDialogTab = null
                    },
                    binaryWarningDialog = binaryWarningDialog,
                    onDismissBinaryWarning = { binaryWarningDialog = null },
                    showAddProfileDialog = showAddProfileDialog,
                    onDismissAddProfileDialog = { showAddProfileDialog = false },
                    activeProject = activeProject,
                    activeTabPath = activeTabPath,
                    currentEditorView = currentEditorView,
                    drawerState = drawerState,
                    coroutineScope = coroutineScope,
                    onProjectChanged = onProjectChanged,
                    onRefreshProjects = { refreshProjects() },
                    onSelectProfileName = { selectedProfileName = it }
                )

                // In-IDE Full Working Isolated Terminal Overlay (Bottom Sheet / Maximize)
                runnerSession?.let { session ->
                    val retryProfile = lastExecutedProfile?.takeIf { launchedHere?.session === session }
                    IdeRunnerTerminalOverlay(
                        session = session,
                        isVisible = isVisible,
                        isRunnerMaximized = isRunnerMaximized,
                        runnerHeightFraction = runnerHeightFraction,
                        onRunnerMaximizedChange = { isRunnerMaximized = it },
                        onRunnerHeightFractionChange = { runnerHeightFraction = it },
                        onRetry = retryProfile?.let { profile -> { executeRun(profile) } },
                        onClose = { closeIdeRun() }
                    )
                }
            }
        }
    }
    }
    }
}

data class BinaryWarningTab(
    val path: String,
    val name: String,
    val content: String,
    val mimeType: String
)
