package ai.antigem.ui.ide

import ai.antigem.data.files.FileKind
import ai.antigem.data.files.FileKinds

import ai.antigem.ui.components.ChatToastType

import ai.antigem.ui.components.AppToastHelper

import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsWorkspaceTopBar

import ai.antigem.theme.AppColors

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import android.content.Context
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.automirrored.filled.WrapText
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.daemon.GitApiClient
import ai.antigem.data.daemon.IdeApiClient
import ai.antigem.data.daemon.OpenTab
import ai.antigem.data.daemon.ProjectItem
import ai.antigem.data.daemon.IdeDaemonManager
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.components.LocalTerminalContent
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsCheckbox
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsCompactSearchField
import ai.antigem.ui.designsystem.DsPresetChip
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.dsSoftSelectedFill
import ai.antigem.data.local.LocalPtySession
import androidx.compose.ui.zIndex
import java.io.File

import ai.antigem.data.daemon.mergeProjects
import ai.antigem.domain.model.Conversation
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

import androidx.compose.ui.platform.LocalContext
import ai.antigem.data.daemon.FileSaveResult

import kotlinx.coroutines.delay

import ai.antigem.data.daemon.TabDiskUpdateResult
import androidx.compose.ui.draw.clip
import ai.antigem.data.ide.RunConfigManager
import ai.antigem.data.ide.RunConfiguration

private val EmptyConversationsFlow: StateFlow<List<Conversation>> = MutableStateFlow(emptyList())

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun IdeScreen(
    conversations: StateFlow<List<Conversation>> = EmptyConversationsFlow,
    onProjectChanged: (String) -> Unit = {},
    isVisible: Boolean = true,
    onNavigateToChat: () -> Unit,
    onExecuteRunCommand: (command: String) -> Unit = {},
    onNavigateToTerminal: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()

    val conversationList by conversations.collectAsState()
    val allProjects by IdeDaemonManager.projects.collectAsState()
    val activeProject by IdeDaemonManager.activeProject.collectAsState()
    val openTabs by IdeDaemonManager.openTabs.collectAsState()
    val activeTabPath by IdeDaemonManager.activeTabPath.collectAsState()
    val sourceLocation by IdeDaemonManager.sourceLocation.collectAsState()
    val commitReference by IdeDaemonManager.commitReference.collectAsState()

    var isWordWrap by remember { mutableStateOf(false) }
    var showFileManager by remember { mutableStateOf(false) }
    var saveAsDialogTab by remember { mutableStateOf<OpenTab?>(null) }
    var closeAfterSaveAs by remember { mutableStateOf(false) }
    var tabToClose by remember { mutableStateOf<OpenTab?>(null) }
    var conflictDialogTab by remember { mutableStateOf<OpenTab?>(null) }
    var autoUpdateNotification by remember { mutableStateOf<String?>(null) }
    var currentEditorView by remember { mutableStateOf<CodeEditorView?>(null) }
    var canUndo by remember { mutableStateOf(false) }
    var canRedo by remember { mutableStateOf(false) }
    var showFindBar by remember { mutableStateOf(false) }
    var findQuery by remember { mutableStateOf("") }
    var isCaseSensitive by remember { mutableStateOf(false) }
    var searchMatchCount by remember { mutableIntStateOf(0) }
    var currentMatchIndex by remember { mutableIntStateOf(-1) }
    val tabListState = rememberLazyListState()

    var showRunMenu by remember { mutableStateOf(false) }
    var showAddProfileDialog by remember { mutableStateOf(false) }
    var selectedProfileName by remember { mutableStateOf<String?>(null) }
    var runConfigurations by remember { mutableStateOf<List<RunConfiguration>>(emptyList()) }
    // The IDE's run goes through RunManager (so the Run panel shows it too); closing the runner here still stops it
    var ideRunId by remember { mutableStateOf<String?>(null) }
    val allRuns by ai.antigem.data.run.RunManager.runs.collectAsState()
    val runnerSession: LocalPtySession? = allRuns.find { it.id == ideRunId }?.session
    fun closeIdeRun() {
        ideRunId?.let { ai.antigem.data.run.RunManager.remove(it) }
        ideRunId = null
    }
    var runnerHeightFraction by remember { mutableFloatStateOf(0.5f) }
    var isRunnerMaximized by remember { mutableStateOf(true) }
    var lastExecutedProfile by remember { mutableStateOf<RunConfiguration?>(null) }

    fun refreshRunConfigurations() {
        val projPath = activeProject?.path
        if (!projPath.isNullOrBlank()) {
            runConfigurations = RunConfigManager.loadConfigurations(projPath)
        } else {
            runConfigurations = emptyList()
        }
    }

    LaunchedEffect(activeProject?.path, openTabs.size) {
        refreshRunConfigurations()
    }

    // Ready-made commands for the project's kind (Flutter, React Native, Gradle, npm…), as in the Run panel's Suggested
    var suggestedRuns by remember { mutableStateOf<List<Pair<String, ai.antigem.data.run.RunTemplate>>>(emptyList()) }
    LaunchedEffect(activeProject?.path) {
        val path = activeProject?.path
        suggestedRuns = if (path.isNullOrBlank()) emptyList() else
            ai.antigem.data.run.RunTemplates.detect(context, path).flatMap { g -> g.templates.map { g.kind to it } }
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
        ideRunId = ai.antigem.data.run.RunManager.start(
            context, profile.name, RunConfigManager.commandWithOptions(resolvedCmd, profile.args, profile.env), resolvedCwd.orEmpty(), origin = "ide"
        ).id
    }

    val findFocusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current
    val composeView = LocalView.current
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    val focusCoordinator = ai.antigem.ui.components.LocalAppFocusCoordinator.current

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
            mode = ai.antigem.AppViewMode.IDE,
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
            focusCoordinator.unregisterScreen(ai.antigem.AppViewMode.IDE)
        }
    }

    androidx.activity.compose.BackHandler(enabled = isVisible && runnerSession != null) {
        closeIdeRun()
    }

    androidx.activity.compose.BackHandler(enabled = isVisible && showFindBar && runnerSession == null) {
        showFindBar = false
        findQuery = ""
        currentEditorView?.stopSearch()
        searchMatchCount = 0
        currentMatchIndex = -1
        keyboardController?.hide()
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
            val projs = IdeDaemonManager.loadProjects(conversationList)
            val current = IdeDaemonManager.activeProject.value
            if (current == null && projs.isNotEmpty()) {
                IdeDaemonManager.setActiveProject(projs.first())
            }
        }
    }

    // Refresh project registry when the editor becomes visible
    LaunchedEffect(isVisible) {
        if (isVisible) {
            refreshProjects()
        }
    }

    // React immediately whenever daemon reconnects in the background
    LaunchedEffect(Unit) {
        IdeDaemonManager.serverReconnectedEvent.collect {
            refreshProjects()
        }
    }

    // Detect external edits only while the editor is actually visible.
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(isVisible, activeProject?.path, activeTabPath, lifecycleOwner) {
        if (!isVisible) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                val currentTab = IdeDaemonManager.openTabs.value.find { it.path == activeTabPath }
                if (currentTab != null && !currentTab.isDiff && !currentTab.isExternal &&
                    currentTab.editorScope != null) {
                    val disk = IdeApiClient.readFileDetailed(currentTab.path, currentTab.originalHash)
                    val latest = IdeDaemonManager.openTabs.value.find { it.path == currentTab.path }
                    if (disk != null && disk.category == "text" && latest != null &&
                        latest.editorScope == currentTab.editorScope && latest.homeMarker == currentTab.homeMarker &&
                        latest.originalHash == currentTab.originalHash &&
                        (disk.hash.isBlank() || disk.hash != latest.originalHash)) {
                        val res = IdeDaemonManager.updateTabFromDisk(currentTab.path, disk.content, disk.hash)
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

    // Recheck the project registry when the visible editor resumes.
    DisposableEffect(lifecycleOwner, isVisible) {
        val observer = LifecycleEventObserver { _, event ->
            if (isVisible && event == Lifecycle.Event.ON_RESUME) {
                refreshProjects()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    val activeTab = openTabs.find { it.path == activeTabPath }
    val activeName = activeTab?.name.orEmpty()
    val isImageFile = FileKinds.of(activeName) == FileKind.IMAGE
    val isSvgFile = FileKinds.extOf(activeName) == "svg"
    var showSvgSource by remember(activeTabPath) { mutableStateOf(false) }
    var binaryWarningDialog by remember { mutableStateOf<BinaryWarningTab?>(null) }

    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    LaunchedEffect(isVisible) {
        if (!isVisible) drawerState.snapTo(DrawerValue.Closed)
    }

    if (isVisible) commitReference?.let { reference ->
        CommitReferenceDialog(reference) { IdeDaemonManager.dismissCommitReference(reference) }
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        gesturesEnabled = isVisible && (drawerState.isOpen || runnerSession == null),
        drawerContent = {
            ai.antigem.theme.DarkWorkspaceTheme {
            ModalDrawerSheet(
                drawerState = drawerState,
                drawerContainerColor = ai.antigem.theme.AppColors.editorPanel,
                drawerContentColor = ai.antigem.theme.AppColors.editorText,
                modifier = Modifier.width(300.dp)
            ) {
                // One shared file explorer; Git is loaded only when explicitly requested.
                var showGit by remember(drawerState.isOpen, activeProject?.path) { mutableStateOf(false) }
                Column(
                    Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(activeProject?.name ?: stringResource(R.string.project_sidebar_select_project),
                        style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(activeProject?.path.orEmpty(), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    DsButton(
                        text = stringResource(R.string.workspace_ide_open_project_or_file),
                        onClick = { showFileManager = true; coroutineScope.launch { drawerState.close() } },
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (!showGit) {
                        allProjects.filter { it.path != activeProject?.path }.take(8).forEach { project ->
                            DsActionItem(
                                text = { Text(project.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                leadingIcon = { Icon(DsRoundedIcons.Folder, null) },
                                onClick = {
                                    IdeDaemonManager.setActiveProject(project)
                                    onProjectChanged(project.path)
                                    showFileManager = true
                                    coroutineScope.launch { drawerState.close() }
                                }
                            )
                        }
                    }
                    if (activeProject != null) {
                        DsHairlineDivider()
                        DsActionItem(
                            text = { Text("Git") },
                            leadingIcon = { Icon(DsRoundedIcons.Branch, null) },
                            trailingIcon = { Icon(if (showGit) DsRoundedIcons.Up else DsRoundedIcons.Down, null) },
                            onClick = { showGit = !showGit }
                        )
                        if (showGit) {
                            GitSourceControlView(
                                activeProject = activeProject,
                                isVisible = isVisible,
                                onOpenFileDiff = { filePath, isStaged ->
                                    coroutineScope.launch {
                                        val projectPath = activeProject?.path ?: return@launch
                                        val result = GitApiClient.getDiff(projectPath, filePath, isStaged)
                                        IdeDaemonManager.openDiffTab(filePath, result?.diff.orEmpty(), isStaged)
                                        drawerState.close()
                                    }
                                },
                                modifier = Modifier.fillMaxWidth().weight(1f)
                            )
                        }
                    }
                }
            }
            }
        }
    ) {
        Scaffold(
            topBar = {
                DsWorkspaceTopBar(
                    navigationIcon = {
                        DsCircleIconButton(
                            icon = DsRoundedIcons.FolderOpen,
                            contentDescription = stringResource(R.string.workspace_ide_open_project_or_file),
                            onClick = { coroutineScope.launch { if (drawerState.isClosed) drawerState.open() else drawerState.close() } },
                            size = AntiGemDesign.sizes.topBarCircleButton,
                            iconSize = DsRoundedIcons.toolbarSize,
                            contentColor = MaterialTheme.colorScheme.onSurface
                        )
                    },
                    title = {
                        Text(
                            text = activeTab?.name ?: activeProject?.name ?: stringResource(R.string.workspace_ide_open_project_or_file),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            softWrap = false
                        )
                    },
                    actions = {
                        val isTextFile = activeTab != null && (!isImageFile || (isSvgFile && showSvgSource))
                        val isTextEditable = isTextFile && !activeTab.isReadOnly
                        var showMoreOptionsMenu by remember { mutableStateOf(false) }

                        // Three-Dot More Options Menu (Word Wrap, Find in file, SVG toggle)
                        if (isTextFile) {
                            Box {
                                DsIconButton(
                                    icon = DsRoundedIcons.More,
                                    label = stringResource(R.string.ide_screen_more_editor_options),
                                    onClick = { showMoreOptionsMenu = true },
                                    modifier = Modifier.size(36.dp),
                                    tint = MaterialTheme.colorScheme.onSurface,
                                    iconSize = DsRoundedIcons.toolbarSize
                                )

                                DsAnchoredPopup(
                                    expanded = showMoreOptionsMenu,
                                    onDismissRequest = { showMoreOptionsMenu = false }
                                ) {
                                    // Word Wrap with Checkbox
                                    DsActionItem(
                                        text = { Text(stringResource(R.string.ide_screen_word_wrap), fontSize = 13.sp) },
                                        leadingIcon = {
                                            Icon(
                                                imageVector = DsRoundedIcons.WrapText,
                                                contentDescription = null,
                                                modifier = Modifier.size(18.dp)
                                            )
                                        },
                                        trailingIcon = {
                                            DsCheckbox(
                                                checked = isWordWrap,
                                                onCheckedChange = null
                                            )
                                        },
                                        onClick = {
                                            isWordWrap = !isWordWrap
                                        }
                                    )

                                    // Find / Search in File
                                    DsActionItem(
                                        text = { Text(stringResource(R.string.ide_screen_find_in_file), fontSize = 13.sp) },
                                        leadingIcon = {
                                            Icon(
                                                imageVector = DsRoundedIcons.Search,
                                                contentDescription = null,
                                                modifier = Modifier.size(18.dp)
                                            )
                                        },
                                        onClick = {
                                            showMoreOptionsMenu = false
                                            showFindBar = true
                                        }
                                    )

                                    // SVG Source / Graphic Preview Toggle
                                    if (isSvgFile) {
                                        DsActionItem(
                                            text = {
                                                Text(
                                                    text = if (showSvgSource) stringResource(R.string.ide_screen_preview_svg_graphic) else stringResource(R.string.ide_screen_edit_svg_xml_source),
                                                    fontSize = 13.sp
                                                )
                                            },
                                            leadingIcon = {
                                                Icon(
                                                    imageVector = if (showSvgSource) DsRoundedIcons.Image else DsRoundedIcons.Code,
                                                    contentDescription = null,
                                                    modifier = Modifier.size(18.dp)
                                                )
                                            },
                                            onClick = {
                                                showMoreOptionsMenu = false
                                                showSvgSource = !showSvgSource
                                            }
                                        )
                                    }
                                }
                            }
                        }

                        // Undo & Redo Buttons
                        if (isTextFile) {
                            DsIconButton(
                                icon = DsRoundedIcons.Undo,
                                label = stringResource(R.string.browser_screen_undo),
                                onClick = { currentEditorView?.undo() },
                                modifier = Modifier.size(36.dp),
                                tint = MaterialTheme.colorScheme.onSurface,
                                iconSize = DsRoundedIcons.toolbarSize,
                                enabled = canUndo && isTextEditable
                            )

                            DsIconButton(
                                icon = DsRoundedIcons.Redo,
                                label = stringResource(R.string.ide_screen_redo),
                                onClick = { currentEditorView?.redo() },
                                modifier = Modifier.size(36.dp),
                                tint = MaterialTheme.colorScheme.onSurface,
                                iconSize = DsRoundedIcons.toolbarSize,
                                enabled = canRedo && isTextEditable
                            )
                        }

                        // Save Button
                        if (activeTab != null && !activeTab.isReadOnly && (!isImageFile || (isSvgFile && showSvgSource))) {
                            val isExternal = activeTab.isExternal || activeTab.path.startsWith("content://") || activeTab.path.startsWith("android.resource://")
                            DsIconButton(
                                icon = DsRoundedIcons.Save,
                                label = if (isExternal) stringResource(R.string.ide_screen_save_as) else stringResource(R.string.ide_screen_save_file),
                                onClick = {
                                    if (isExternal) {
                                        // Externally opened file has no location on the daemon server filesystem yet -> prompt where to save
                                        closeAfterSaveAs = false
                                        saveAsDialogTab = activeTab
                                    } else {
                                        // Normal project/workspace file -> direct save to its server path
                                        coroutineScope.launch {
                                            val currentContent = currentEditorView?.getText() ?: activeTab.content
                                            val result = IdeApiClient.saveFileDetailed(
                                                path = activeTab.path,
                                                content = currentContent,
                                                expectedHash = activeTab.originalHash,
                                                force = false
                                            )
                                            when (result) {
                                                is FileSaveResult.Success -> {
                                                    IdeDaemonManager.markTabSaved(activeTab.path, result.hash, currentContent)
                                                    AppToastHelper.showToast(context.getString(R.string.ide_screen_saved), ChatToastType.SUCCESS)
                                                }
                                                is FileSaveResult.Conflict -> {
                                                    conflictDialogTab = activeTab.copy(
                                                        diskConflict = true,
                                                        diskContentOnConflict = result.diskContent
                                                    )
                                                }
                                                is FileSaveResult.Error -> {
                                                    AppToastHelper.showToast(context.getString(R.string.ide_screen_save_error, result.message), ChatToastType.ERROR, longDuration = true)
                                                }
                                            }
                                        }
                                    }
                                },
                                enabled = activeTab.isModified || isExternal,
                                modifier = Modifier.size(36.dp),
                                tint = if (activeTab.isModified || isExternal) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f),
                                iconSize = DsRoundedIcons.toolbarSize
                            )
                        }

                        // Run Action Split Button & Dropdown Menu
                        Box {
                            val isCustomMode = selectedProfileName != null
                            val customProfile = if (isCustomMode) runConfigurations.find { it.name == selectedProfileName } else null

                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(AntiGemDesign.radii.md))
                                    .background(dsSoftSelectedFill())
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    DsIconButton(
                                        icon = DsRoundedIcons.Play,
                                        label = if (isCustomMode) stringResource(R.string.ide_screen_run_profile, selectedProfileName.toString()) else stringResource(R.string.ide_screen_run_active_file),
                                        onClick = {
                                            if (isCustomMode && customProfile != null) {
                                                executeRun(customProfile)
                                            } else {
                                                val activePath = activeTabPath
                                                val projectPath = activeProject?.path ?: ""
                                                if (!activePath.isNullOrBlank()) {
                                                    if (RunConfigManager.hasDefaultRunnerForFile(activePath)) {
                                                        val runner = RunConfigManager.getDefaultRunnerForFile(activePath, projectPath)
                                                        if (runner != null) {
                                                            executeRun(runner)
                                                        } else {
                                                            showAddProfileDialog = true
                                                        }
                                                    } else {
                                                        val ext = File(activePath).extension
                                                        AppToastHelper.showToast(context.getString(R.string.ide_screen_no_default_runner, ext))
                                                        showAddProfileDialog = true
                                                    }
                                                } else {
                                                    AppToastHelper.showToast(context.getString(R.string.ide_screen_open_file_or_run_profile))
                                                }
                                            }
                                        },
                                        modifier = Modifier.size(34.dp),
                                        tint = MaterialTheme.colorScheme.onSurface,
                                        iconSize = DsRoundedIcons.toolbarSize
                                    )
                                    if (isCustomMode) {
                                        Box(
                                            modifier = Modifier
                                                .align(Alignment.TopEnd)
                                                .padding(top = 5.dp, end = 4.dp)
                                                .size(6.dp)
                                                .clip(CircleShape)
                                                .background(AppColors.primary)
                                        )
                                    }
                                }

                                DsIconButton(
                                    icon = DsRoundedIcons.Down,
                                    label = stringResource(R.string.ide_screen_run_configurations),
                                    onClick = {
                                        refreshRunConfigurations()
                                        showRunMenu = true
                                    },
                                    modifier = Modifier
                                        .size(22.dp)
                                        .padding(end = 4.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    iconSize = 18.dp
                                )
                            }

                            DsAnchoredPopup(
                                expanded = showRunMenu,
                                onDismissRequest = { showRunMenu = false }
                            ) {
                                val activePath = activeTabPath
                                val activeFile = activePath?.let { File(it) }
                                val isAutoMode = selectedProfileName == null

                                // Mode 1: Auto (Active Tab File)
                                DsActionItem(
                                    text = {
                                        Column {
                                            Text(
                                                text = stringResource(R.string.ide_screen_auto_run_active_file),
                                                fontWeight = if (isAutoMode) FontWeight.Bold else FontWeight.Normal,
                                                fontSize = 13.sp
                                            )
                                            Text(
                                                text = if (activeFile != null) activeFile.name else stringResource(R.string.ide_screen_no_file_open),
                                                fontSize = 11.sp,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    },
                                    leadingIcon = {
                                        Icon(
                                            imageVector = DsRoundedIcons.Play,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    },
                                    selected = isAutoMode,
                                    onClick = {
                                        showRunMenu = false
                                        selectedProfileName = null
                                        if (activePath != null) {
                                            if (RunConfigManager.hasDefaultRunnerForFile(activePath)) {
                                                val runner = RunConfigManager.getDefaultRunnerForFile(activePath, activeProject?.path)
                                                if (runner != null) executeRun(runner)
                                            } else {
                                                val ext = File(activePath).extension
                                                AppToastHelper.showToast(context.getString(R.string.ide_screen_no_default_runner, ext))
                                                showAddProfileDialog = true
                                            }
                                        } else {
                                            AppToastHelper.showToast(context.getString(R.string.ide_screen_open_file_to_run))
                                        }
                                    }
                                )

                                DsHairlineDivider(modifier = Modifier.padding(vertical = 4.dp))

                                // Mode 2: Project Configurations (Custom Mode)
                                Text(
                                    text = stringResource(R.string.ide_screen_project_profiles_custom_mode),
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                                )

                                if (runConfigurations.isNotEmpty()) {
                                    runConfigurations.forEach { profile ->
                                        val isSelected = selectedProfileName == profile.name
                                        DsActionItem(
                                            text = {
                                                Column {
                                                    Text(
                                                        text = profile.name,
                                                        fontSize = 13.sp,
                                                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal
                                                    )
                                                    val desc = profile.command ?: ""
                                                    if (desc.isNotBlank()) {
                                                        Text(
                                                            text = desc,
                                                            fontSize = 10.5.sp,
                                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                            maxLines = 1,
                                                            overflow = TextOverflow.Ellipsis
                                                        )
                                                    }
                                                }
                                            },
                                            leadingIcon = {
                                                Icon(
                                                    imageVector = DsRoundedIcons.Appearance,
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    modifier = Modifier.size(18.dp)
                                                )
                                            },
                                            selected = isSelected,
                                            onClick = {
                                                showRunMenu = false
                                                selectedProfileName = profile.name
                                                executeRun(profile)
                                            }
                                        )
                                    }
                                } else {
                                    DsActionItem(
                                        text = {
                                            Text(
                                                stringResource(R.string.ide_screen_no_custom_profiles_configured),
                                                fontSize = 12.sp,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                                            )
                                        },
                                        enabled = false,
                                        onClick = {}
                                    )
                                }

                                if (suggestedRuns.isNotEmpty()) {
                                    DsHairlineDivider(modifier = Modifier.padding(vertical = 4.dp))
                                    Text(
                                        text = stringResource(R.string.ide_screen_suggested_for_this_project),
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                                    )
                                    suggestedRuns.take(8).forEach { (kind, template) ->
                                        DsActionItem(
                                            text = {
                                                Column {
                                                    Text(template.name, fontSize = 13.sp)
                                                    Text(
                                                        text = "$kind · ${template.command}",
                                                        fontSize = 10.5.sp,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis
                                                    )
                                                }
                                            },
                                            leadingIcon = {
                                                Icon(DsRoundedIcons.AutoFix, contentDescription = null, modifier = Modifier.size(18.dp))
                                            },
                                            onClick = {
                                                showRunMenu = false
                                                // a sub-folder of the project (React Native's android/) is relative to the project
                                                executeRun(template.toConfig().copy(cwd = template.cwd?.let { "\${workspaceFolder}/$it" } ?: "\${workspaceFolder}"))
                                            }
                                        )
                                    }
                                }

                                DsHairlineDivider(modifier = Modifier.padding(vertical = 4.dp))

                                DsActionItem(
                                    text = { Text(stringResource(R.string.ide_screen_open_run_screen), fontSize = 13.sp) },
                                    leadingIcon = {
                                        Icon(DsRoundedIcons.Play, contentDescription = null, modifier = Modifier.size(18.dp))
                                    },
                                    onClick = {
                                        showRunMenu = false
                                        ai.antigem.data.run.RunPanel.show(folder = activeProject?.path)
                                    }
                                )

                                DsActionItem(
                                    text = { Text(stringResource(R.string.ide_screen_add_run_configuration), fontSize = 13.sp) },
                                    leadingIcon = {
                                        Icon(DsRoundedIcons.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                                    },
                                    onClick = {
                                        showRunMenu = false
                                        val projectPath = activeProject?.path ?: ""
                                        if (projectPath.isBlank()) {
                                            AppToastHelper.showToast(context.getString(R.string.ide_screen_open_project_folder_first))
                                        } else {
                                            showAddProfileDialog = true
                                        }
                                    }
                                )

                                DsActionItem(
                                    text = { Text(stringResource(R.string.ide_screen_edit_run_json_in_editor), fontSize = 13.sp) },
                                    leadingIcon = {
                                        Icon(DsRoundedIcons.Code, contentDescription = null, modifier = Modifier.size(18.dp))
                                    },
                                    onClick = {
                                        showRunMenu = false
                                        val projectPath = activeProject?.path ?: ""
                                        if (projectPath.isBlank()) {
                                            AppToastHelper.showToast(context.getString(R.string.ide_screen_open_project_folder_first))
                                        } else {
                                            val file = RunConfigManager.getOrCreateLaunchJson(projectPath, activeTabPath)
                                            val content = try { file.readText() } catch (_: Exception) { "{}" }
                                            IdeDaemonManager.openOrSelectTab(file.absolutePath, "run.json", content)
                                        }
                                    }
                                )
                            }
                        }

                        // AI Chat Drawer Toggle Button
                        DsIconButton(
                            icon = DsRoundedIcons.Agent,
                            label = stringResource(R.string.ide_screen_ai_chat),
                            onClick = onNavigateToChat,
                            modifier = Modifier.size(36.dp),
                            tint = MaterialTheme.colorScheme.primary,
                            iconSize = DsRoundedIcons.toolbarSize
                        )
                    },
                    containerColor = MaterialTheme.colorScheme.background
                )
            },
            containerColor = MaterialTheme.colorScheme.background,
            // Navigation bars too, so the editor, viewers and run terminal never sit under 3-button navigation
            contentWindowInsets = WindowInsets.statusBars.union(WindowInsets.navigationBars)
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
                    .background(ai.antigem.theme.AppColors.editorBg)
            ) {
                // Open File Tabs Bar
                if (openTabs.isNotEmpty()) {
                    ai.antigem.theme.DarkWorkspaceTheme {
                    LazyRow(
                        state = tabListState,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(42.dp)
                            .background(ai.antigem.theme.AppColors.editorPanel)
                    ) {
                        items(openTabs, key = { it.path }) { tab ->
                            val isSelected = tab.path == activeTabPath
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = if (isSelected) dsSoftSelectedFill() else Color.Transparent,
                                border = if (isSelected) BorderStroke(
                                    AntiGemDesign.borders.hairline,
                                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
                                ) else null,
                                modifier = Modifier
                                    .height(34.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .clickable { IdeDaemonManager.setActiveTabPath(tab.path) }
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    if (tab.isDiff) {
                                        Icon(
                                            imageVector = DsRoundedIcons.Diff,
                                            contentDescription = null,
                                            tint = AppColors.primary,
                                            modifier = Modifier.size(13.dp)
                                        )
                                        Spacer(modifier = Modifier.width(5.dp))
                                    } else if (tab.isReadOnly) {
                                        Icon(
                                            imageVector = DsRoundedIcons.Lock,
                                            contentDescription = stringResource(R.string.ide_screen_read_only),
                                            tint = ai.antigem.theme.AppColors.warning.copy(alpha = 0.85f),
                                            modifier = Modifier.size(12.dp)
                                        )
                                        Spacer(modifier = Modifier.width(5.dp))
                                    }
                                    Text(
                                        text = if (tab.isModified) "${tab.name} *" else tab.name,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (isSelected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    DsIconButton(
                                        icon = DsRoundedIcons.Close,
                                        label = stringResource(R.string.floating_terminal_inspector_close_tab),
                                        onClick = {
                                            if (tab.isModified) {
                                                tabToClose = tab
                                            } else {
                                                IdeDaemonManager.closeTab(tab.path)
                                            }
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

                // Interactive Find in File Bar
                if (showFindBar && activeTab != null && !isImageFile && !(isSvgFile && !showSvgSource)) {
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
                    Surface(
                        color = ai.antigem.theme.AppColors.editorPanel,
                        shadowElevation = 4.dp,
                        modifier = Modifier.fillMaxWidth()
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
                                    findQuery = newQuery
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
                                    findQuery = ""
                                    currentEditorView?.stopSearch()
                                    searchMatchCount = 0
                                    currentMatchIndex = -1
                                },
                                containerColor = AppColors.editorLine,
                                textColor = AppColors.editorText,
                                mutedColor = AppColors.editorMuted,
                                cursorColor = AppColors.primary,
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
                                    color = if (searchMatchCount > 0) AppColors.editorMuted else ai.antigem.theme.AppColors.danger,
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
                                tint = if (searchMatchCount > 0) AppColors.editorText else AppColors.editorMuted.copy(alpha = 0.5f),
                                iconSize = 18.dp,
                                enabled = searchMatchCount > 0
                            )

                            // Next Match
                            DsIconButton(
                                icon = DsRoundedIcons.Down,
                                label = stringResource(R.string.ide_screen_next_match),
                                onClick = { currentEditorView?.findNext() },
                                modifier = Modifier.size(32.dp),
                                tint = if (searchMatchCount > 0) AppColors.editorText else AppColors.editorMuted.copy(alpha = 0.5f),
                                iconSize = 18.dp,
                                enabled = searchMatchCount > 0
                            )

                            DsIconButton(
                                icon = DsRoundedIcons.CaseSensitive,
                                label = stringResource(R.string.ide_screen_match_case),
                                onClick = {
                                    val newCase = !isCaseSensitive
                                    isCaseSensitive = newCase
                                    currentEditorView?.search(findQuery, newCase)
                                },
                                modifier = Modifier.size(32.dp).semantics { selected = isCaseSensitive },
                                tint = if (isCaseSensitive) AppColors.primary else AppColors.editorMuted,
                                iconSize = 20.dp
                            )

                            // Close Find Bar
                            DsIconButton(
                                icon = DsRoundedIcons.Close,
                                label = stringResource(R.string.ide_screen_close_find),
                                onClick = {
                                    showFindBar = false
                                    findQuery = ""
                                    currentEditorView?.stopSearch()
                                    searchMatchCount = 0
                                    currentMatchIndex = -1
                                    keyboardController?.hide()
                                },
                                modifier = Modifier.size(32.dp),
                                tint = AppColors.editorMuted,
                                iconSize = DsRoundedIcons.fileTreeSize
                            )
                        }
                    }
                }

                // Auto-Reload Info Banner
                if (autoUpdateNotification != null) {
                    DsHintBanner(
                        text = autoUpdateNotification!!,
                        icon = DsRoundedIcons.Refresh,
                        tone = DsStatusTone.NEUTRAL,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }

                // Read-Only Warning Banner
                if (activeTab != null && activeTab.isReadOnly && !activeTab.isDiff) {
                    DsHintBanner(
                        text = stringResource(R.string.ide_screen_historical_revision_read_only),
                        icon = DsRoundedIcons.Lock,
                        tone = DsStatusTone.WARNING,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }

                // Disk Conflict Warning Banner
                if (activeTab != null && activeTab.diskConflict) {
                    DsHintBanner(
                        text = stringResource(R.string.ide_screen_file_modified_on_disk_externally),
                        icon = DsRoundedIcons.Warning,
                        tone = DsStatusTone.WARNING,
                        actionLabel = stringResource(R.string.ide_screen_resolve),
                        onAction = { conflictDialogTab = activeTab },
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }

                // Editor / Asset Viewer / Diff Content Area
                if (activeTab != null) {
                    if (activeTab.isDiff) {
                        UnifiedDiffViewer(
                            filePath = activeTab.diffFile ?: activeTab.path,
                            rawDiff = activeTab.content,
                            isStaged = activeTab.isStagedDiff,
                            commitHash = activeTab.commitHash,
                            isAgentDiff = activeTab.agentEventId != null,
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
                                        ai.antigem.ui.components.AppToastHelper.showToast(fullFilePath, ai.antigem.ui.components.ChatToastType.ERROR)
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
                                        val content = GitApiClient.getCommitFileContent(projPath, commitHash, relPath) ?: ""
                                        val tabPath = "commit:$commitHash:$fullFilePath"
                                        val tabName = "${File(fullFilePath).name} (${commitHash.take(7)})"
                                        IdeDaemonManager.openOrSelectTab(
                                            path = tabPath,
                                            name = tabName,
                                            content = content,
                                            isReadOnly = true
                                        )
                                    } else {
                                        val content = GitApiClient.getCommitFileContent(projPath, "HEAD", relPath) ?: (IdeApiClient.readFile(fullFilePath) ?: "")
                                        val tabPath = "revision:HEAD:$fullFilePath"
                                        val tabName = "${File(fullFilePath).name} (HEAD)"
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
                            onToggleXmlSource = if (isSvgFile) { { showSvgSource = true } } else null,
                            localFile = activeTab.isExternal,
                            homeMarker = activeTab.homeMarker,
                            editorScope = activeTab.editorScope
                        )
                    } else {
                        // the editor follows the app theme's IDE colors (re-applied when the theme changes)
                        val editorThemeColors = ai.antigem.ui.ide.EditorThemeColors.fromAppTheme()
                        key(activeTab.path) {
                            AndroidView<CodeEditorView>(
                                factory = { ctx ->
                                    CodeEditorView(ctx, editorThemeColors).apply {
                                        isWordWrapEnabled = isWordWrap
                                        isReadOnly = activeTab.isReadOnly
                                        setFile(activeTab.path, activeTab.name, activeTab.content)
                                        onContentChangeListener = { newText ->
                                            if (!activeTab.isReadOnly) {
                                                IdeDaemonManager.updateTabContent(activeTab.path, newText)
                                            }
                                        }
                                        onUndoRedoStateListener = { u, r ->
                                            canUndo = u
                                            canRedo = r
                                        }
                                        onSearchResultListener = { count, idx ->
                                            searchMatchCount = count
                                            currentMatchIndex = idx
                                        }
                                        currentEditorView = this
                                    }
                                },
                                update = { view ->
                                    currentEditorView = view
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
                                    canUndo = view.canUndo()
                                    canRedo = view.canRedo()
                                    view.onContentChangeListener = { newText ->
                                        if (!activeTab.isReadOnly) {
                                            IdeDaemonManager.updateTabContent(activeTab.path, newText)
                                        }
                                    }
                                    view.onUndoRedoStateListener = { u, r ->
                                        canUndo = u
                                        canRedo = r
                                    }
                                    view.onSearchResultListener = { count, idx ->
                                        searchMatchCount = count
                                        currentMatchIndex = idx
                                    }
                                    if (showFindBar && findQuery.isNotEmpty()) {
                                        view.search(findQuery, isCaseSensitive)
                                    }
                                },
                                onRelease = { view ->
                                    if (currentEditorView == view) {
                                        currentEditorView = null
                                    }
                                    view.release()
                                },
                                modifier = Modifier
                                    .fillMaxSize()
                                    .weight(1f)
                            )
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

            // Unsaved Tab Close Confirmation Dialog
            if (tabToClose != null) {
                val closingTarget = tabToClose!!
                DsConfirmDialog(
                    title = stringResource(R.string.ide_screen_unsaved_changes),
                    message = stringResource(R.string.ide_screen_do_you_want_to_save_the_changes, closingTarget.name.toString()),
                    confirmLabel = stringResource(R.string.ide_screen_save_close),
                    dismissLabel = stringResource(R.string.accounts_ui_cancel),
                    onConfirm = {
                        val target = tabToClose ?: return@DsConfirmDialog
                        tabToClose = null
                        if (target.isExternal) {
                            closeAfterSaveAs = true
                            saveAsDialogTab = target
                            return@DsConfirmDialog
                        }
                        coroutineScope.launch {
                            val res = IdeApiClient.saveFileDetailed(
                                path = target.path,
                                content = target.content,
                                expectedHash = target.originalHash,
                                force = false
                            )
                            if (res is FileSaveResult.Success) {
                                IdeDaemonManager.markTabSaved(target.path, res.hash, target.content)
                                val latest = IdeDaemonManager.openTabs.value.find { it.path == target.path }
                                if (latest?.isModified != true) {
                                    IdeDaemonManager.closeTab(target.path)
                                    AppToastHelper.showToast(context.getString(R.string.ide_screen_saved_and_closed), ChatToastType.SUCCESS)
                                } else {
                                    AppToastHelper.showToast(context.getString(R.string.ide_screen_saved), ChatToastType.SUCCESS)
                                }
                            } else if (res is FileSaveResult.Conflict) {
                                conflictDialogTab = target.copy(diskConflict = true, diskContentOnConflict = res.diskContent)
                            } else {
                                AppToastHelper.showToast(context.getString(R.string.ide_screen_failed_save_file), ChatToastType.ERROR)
                            }
                        }
                    },
                    onDismiss = { tabToClose = null }
                ) {
                    DsButton(
                        text = stringResource(R.string.ide_screen_don_t_save),
                        onClick = {
                            val target = tabToClose ?: return@DsButton
                            tabToClose = null
                            IdeDaemonManager.closeTab(target.path)
                        },
                        kind = DsButtonKind.TEXT,
                        contentColor = ai.antigem.theme.AppColors.danger,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            // External Conflict Resolution Dialog
            if (conflictDialogTab != null) {
                val conflictingTarget = conflictDialogTab!!
                DsConfirmDialog(
                    title = stringResource(R.string.ide_screen_file_conflict_detected),
                    message = stringResource(R.string.ide_screen_the_file_has_been_modified_on_disk, conflictingTarget.name.toString()),
                    confirmLabel = stringResource(R.string.ide_screen_overwrite_disk_keep_mine),
                    dismissLabel = stringResource(R.string.accounts_ui_cancel),
                    onConfirm = {
                        val target = conflictDialogTab ?: return@DsConfirmDialog
                        conflictDialogTab = null
                        coroutineScope.launch {
                            val res = IdeApiClient.saveFileDetailed(
                                path = target.path,
                                content = target.content,
                                force = true
                            )
                            if (res is FileSaveResult.Success) {
                                IdeDaemonManager.markTabSaved(target.path, res.hash, target.content)
                                AppToastHelper.showToast(context.getString(R.string.ide_screen_saved_overwritten), ChatToastType.SUCCESS)
                            } else {
                                AppToastHelper.showToast(context.getString(R.string.ide_screen_failed_overwrite_disk), ChatToastType.ERROR)
                            }
                        }
                    },
                    onDismiss = { conflictDialogTab = null }
                ) {
                    Text(
                        stringResource(R.string.ide_screen_choose_whether_to_overwrite_the_disk_version),
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    DsButton(
                        text = stringResource(R.string.ide_screen_revert_to_disk),
                        onClick = {
                            val target = conflictDialogTab ?: return@DsButton
                            conflictDialogTab = null
                            IdeDaemonManager.resolveTabConflict(target.path, keepMine = false)
                            AppToastHelper.showToast(context.getString(R.string.ide_screen_reverted_to_disk), ChatToastType.SUCCESS)
                        },
                        kind = DsButtonKind.TEXT,
                        contentColor = ai.antigem.theme.AppColors.danger,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            // Full-Screen File Manager & Project Selector Dialog
            if (showFileManager) {
                val initialBrowsePath = remember(activeProject?.path) {
                    val p = activeProject?.path
                    if (!p.isNullOrBlank()) {
                        p
                    } else ai.antigem.data.local.LocalEnvironmentManager.localProjectsBrowsePath(context) ?: "~"
                }
                val initialBrowseSide = remember(initialBrowsePath) {
                    if (!ai.antigem.data.preferences.AuthPreferences.currentRemoteMode &&
                        (initialBrowsePath.startsWith("/storage/") || initialBrowsePath == "/sdcard" || initialBrowsePath.startsWith("/sdcard/"))
                    ) ai.antigem.data.files.ExplorerSide.PHONE else ai.antigem.data.files.ExplorerSide.BRIDGE
                }
                ai.antigem.ui.files.FileExplorerDialog(
                    stateKey = "ide_projects",
                    initialPath = initialBrowsePath,
                    title = stringResource(R.string.workspace_ide_open_project_or_file),
                    confirmLabel = "作为项目打开",
                    allowPhoneTab = true,
                    initialSide = initialBrowseSide,
                    onConfirmFolder = { folder ->
                        showFileManager = false
                        val proj = ProjectItem(java.io.File(folder).name.ifBlank { folder }, folder)
                        IdeDaemonManager.setActiveProject(proj)
                        onProjectChanged(proj.path)
                        refreshProjects()
                    },
                    onOpenFolderInIde = { folder ->
                        showFileManager = false
                        val proj = ProjectItem(java.io.File(folder).name.ifBlank { folder }, folder)
                        IdeDaemonManager.setActiveProject(proj)
                        onProjectChanged(proj.path)
                        refreshProjects()
                    },
                    onProjectCreated = { proj ->
                        showFileManager = false
                        IdeDaemonManager.setActiveProject(proj)
                        onProjectChanged(proj.path)
                        refreshProjects()
                    },
                    onOpenedInIde = { showFileManager = false },
                    onDismiss = { showFileManager = false }
                )
            }
            // Save As File Manager Dialog (e.g. for externally opened files or save-as)
            saveAsDialogTab?.let { tabToSave ->
                val initialSavePath = remember(activeProject?.path) {
                    activeProject?.path?.takeIf { it.isNotBlank() } ?: "~"
                }
                ai.antigem.ui.files.FileExplorerDialog(
                    stateKey = "ide_save_as",
                    initialPath = initialSavePath,
                    title = stringResource(R.string.workspace_ide_save_as, tabToSave.name),
                    saveFileName = tabToSave.name,
                    onSave = { folderPath, fileName ->
                        val cleanFolder = folderPath.trim().trimEnd('/')
                        val cleanFileName = fileName.trim().trimStart('/').trimEnd('/').ifBlank { "file.txt" }
                        val fullPath = if (cleanFolder.isBlank() || cleanFolder == "~") {
                            cleanFileName
                        } else {
                            "$cleanFolder/$cleanFileName"
                        }
                        // A close request can refer to a background tab, not the active editor.
                        val contentToSave = (if (activeTabPath == tabToSave.path) currentEditorView?.getText() else null)
                            ?: IdeDaemonManager.openTabs.value.find { it.path == tabToSave.path }?.content
                            ?: tabToSave.content
                        val closeOnSuccess = closeAfterSaveAs

                        android.util.Log.d("IdeScreen", "[SaveAs] Saving external file: targetFullPath='$fullPath', folder='$cleanFolder', file='$cleanFileName', contentLength=${contentToSave.length}")

                        coroutineScope.launch {
                            val res = IdeApiClient.saveFileDetailed(
                                path = fullPath,
                                content = contentToSave,
                                expectedHash = "",
                                force = true
                            )
                            if (res is FileSaveResult.Success) {
                                IdeDaemonManager.closeTab(tabToSave.path)
                                if (!closeOnSuccess) {
                                    IdeDaemonManager.openOrSelectTab(fullPath, cleanFileName, contentToSave, res.hash)
                                    IdeDaemonManager.markTabSaved(fullPath, res.hash, contentToSave)
                                }
                                closeAfterSaveAs = false
                                saveAsDialogTab = null
                                refreshProjects()
                                AppToastHelper.showToast(context.getString(R.string.ide_screen_saved_to_path, fullPath), ChatToastType.SUCCESS)
                            } else if (res is FileSaveResult.Error) {
                                AppToastHelper.showToast(context.getString(R.string.ide_screen_save_error, res.message), ChatToastType.ERROR, longDuration = true)
                            }
                        }
                    },
                    onDismiss = { closeAfterSaveAs = false; saveAsDialogTab = null }
                )
            }

            // Binary / Non-Text File Warning Confirmation Dialog
            binaryWarningDialog?.let { tabInfo ->
                DsConfirmDialog(
                    title = stringResource(R.string.ide_screen_non_text_file_warning),
                    message = stringResource(R.string.ide_screen_appears_to_be_a_non_text_binary, tabInfo.name.toString(), tabInfo.mimeType.toString()),
                    confirmLabel = stringResource(R.string.ide_screen_open_anyway),
                    dismissLabel = stringResource(R.string.accounts_ui_cancel),
                    destructive = true,
                    onConfirm = {
                        IdeDaemonManager.openOrSelectTab(tabInfo.path, tabInfo.name, tabInfo.content)
                        binaryWarningDialog = null
                        coroutineScope.launch { drawerState.close() }
                    },
                    onDismiss = { binaryWarningDialog = null }
                ) {
                    Text(
                        text = stringResource(R.string.ide_screen_opening_it_in_the_text_editor_may),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            // Add Run Configuration Dialog
            if (showAddProfileDialog) {
                val projPath = activeProject?.path ?: ""
                AddRunProfileDialog(
                    projectPath = projPath,
                    activeFilePath = activeTabPath,
                    onDismiss = { showAddProfileDialog = false },
                    onSaveProfile = { newProfile ->
                        showAddProfileDialog = false
                        RunConfigManager.addConfiguration(projPath, newProfile)
                        refreshRunConfigurations()
                        selectedProfileName = newProfile.name
                        AppToastHelper.showToast(context.getString(R.string.ide_screen_added_run_config, newProfile.name))
                    }
                )
            }

            // In-IDE Full Working Isolated Terminal Overlay (Bottom Sheet / Maximize)
            runnerSession?.let { session ->
                BoxWithConstraints(
                    modifier = Modifier
                        .fillMaxSize()
                        .zIndex(100f),
                    contentAlignment = Alignment.BottomCenter
                ) {
                    val density = LocalDensity.current
                    val maxHeightPx = constraints.maxHeight.toFloat()
                    val targetHeightFraction = if (isRunnerMaximized) 1.0f else runnerHeightFraction.coerceIn(0.2f, 1.0f)
                    val panelHeightDp = with(density) { (maxHeightPx * targetHeightFraction).toDp() }

                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(panelHeightDp),
                        shape = if (isRunnerMaximized) RoundedCornerShape(0.dp) else RoundedCornerShape(topStart = 14.dp, topEnd = 14.dp),
                        color = ai.antigem.theme.AppColors.editorBg,
                        border = if (isRunnerMaximized) null else BorderStroke(1.dp, ai.antigem.theme.AppColors.editorText.copy(alpha = 0.2f)),
                        shadowElevation = 0.dp,
                        tonalElevation = 0.dp
                    ) {
                        LocalTerminalContent(
                            customSession = session,
                            showFloatingPill = false,
                            backgroundColor = ai.antigem.theme.AppColors.terminalBg,
                            isMaximized = isRunnerMaximized,
                            onToggleMaximize = {
                                if (isRunnerMaximized) {
                                    isRunnerMaximized = false
                                    if (runnerHeightFraction >= 0.95f || runnerHeightFraction <= 0.2f) {
                                        runnerHeightFraction = 0.5f
                                    }
                                } else {
                                    isRunnerMaximized = true
                                }
                            },
                            onDragDelta = { dragAmount ->
                                val currentPx = if (isRunnerMaximized) maxHeightPx else maxHeightPx * runnerHeightFraction
                                val newPx = (currentPx - dragAmount).coerceIn(maxHeightPx * 0.2f, maxHeightPx)
                                val fraction = (newPx / maxHeightPx).coerceIn(0.2f, 1.0f)
                                if (dragAmount < 0 && fraction >= 0.98f) {
                                    isRunnerMaximized = true
                                    runnerHeightFraction = 1.0f
                                } else {
                                    isRunnerMaximized = false
                                    runnerHeightFraction = fraction
                                }
                            },
                            onRetry = {
                                closeIdeRun()
                                lastExecutedProfile?.let { executeRun(it) }
                            },
                            onClose = {
                                closeIdeRun()
                            }
                        )
                    }
                }
            }
        }
    }
}
}

@Composable
private fun AddRunProfileDialog(
    projectPath: String,
    activeFilePath: String?,
    onDismiss: () -> Unit,
    onSaveProfile: (RunConfiguration) -> Unit
) {
    val defaultRunner = activeFilePath?.let { RunConfigManager.getDefaultRunnerForFile(it, projectPath) }

    var profileName by remember { mutableStateOf(defaultRunner?.name ?: "自定义运行") }
    var commandInput by remember { mutableStateOf(defaultRunner?.command ?: "python3 \"\${file}\"") }
    var cwdInput by remember { mutableStateOf(defaultRunner?.cwd ?: "\${workspaceFolder}") }
    var isDefault by remember { mutableStateOf(false) }

    val presets = listOf(
        "Python" to "python3 \"\${file}\"",
        "Node.js" to "node \"\${file}\"",
        "C 程序" to "mkdir -p \"\${TMPDIR:-\$PREFIX/tmp}\" && gcc -Wall -O2 \"\${file}\" -o \"\${TMPDIR:-\$PREFIX/tmp}/\${fileBasenameNoExtension}\" && \"\${TMPDIR:-\$PREFIX/tmp}/\${fileBasenameNoExtension}\"",
        "C++" to "mkdir -p \"\${TMPDIR:-\$PREFIX/tmp}\" && g++ -Wall -O2 \"\${file}\" -o \"\${TMPDIR:-\$PREFIX/tmp}/\${fileBasenameNoExtension}\" && \"\${TMPDIR:-\$PREFIX/tmp}/\${fileBasenameNoExtension}\"",
        "TypeScript" to "npx tsx \"\${file}\"",
        "PHP" to "php \"\${file}\"",
        "Bash Shell" to "bash \"\${file}\"",
        "Rust" to "mkdir -p \"\${TMPDIR:-\$PREFIX/tmp}\" && rustc \"\${file}\" -o \"\${TMPDIR:-\$PREFIX/tmp}/\${fileBasenameNoExtension}\" && \"\${TMPDIR:-\$PREFIX/tmp}/\${fileBasenameNoExtension}\"",
        "Go" to "go run \"\${file}\"",
        "开发服务器" to "npm run dev"
    )

    DsConfirmDialog(
        title = stringResource(R.string.ide_screen_add_run_configuration_2),
        confirmLabel = stringResource(R.string.ide_screen_save_profile),
        dismissLabel = stringResource(R.string.accounts_ui_cancel),
        onConfirm = {
            val config = RunConfiguration(
                name = profileName.trim().ifEmpty { "运行配置" },
                type = "terminal",
                command = commandInput.trim(),
                cwd = cwdInput.trim().ifEmpty { "\${workspaceFolder}" },
                isDefault = isDefault
            )
            onSaveProfile(config)
        },
        onDismiss = onDismiss
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = stringResource(R.string.ide_screen_saved_into_antigem_run_json_in_your),
                fontSize = 11.5.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            // Presets row
            Text(stringResource(R.string.ide_screen_quick_presets), fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                items(presets) { (presetName, presetCmd) ->
                    DsPresetChip(
                        label = presetName,
                        selected = profileName == presetName,
                        onClick = {
                            profileName = presetName
                            commandInput = presetCmd
                        }
                    )
                }
            }

            DsTextField(
                value = profileName,
                onValueChange = { profileName = it },
                label = stringResource(R.string.ide_screen_profile_name),
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            DsTextField(
                value = commandInput,
                onValueChange = { commandInput = it },
                label = stringResource(R.string.ide_screen_command_to_execute),
                placeholder = stringResource(R.string.ide_screen_python3_file),
                singleLine = false,
                minLines = 2,
                maxLines = 4,
                modifier = Modifier.fillMaxWidth()
            )

            DsTextField(
                value = cwdInput,
                onValueChange = { cwdInput = it },
                label = stringResource(R.string.ide_screen_working_directory_cwd),
                placeholder = stringResource(R.string.ide_screen_workspacefolder),
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.clickable { isDefault = !isDefault }
            ) {
                DsCheckbox(checked = isDefault, onCheckedChange = { isDefault = it })
                Spacer(modifier = Modifier.width(4.dp))
                Text(stringResource(R.string.ide_screen_set_as_default_run_profile), fontSize = 12.5.sp)
            }

            Surface(
                color = dsSoftSelectedFill(),
                shape = RoundedCornerShape(AntiGemDesign.radii.sm),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(10.dp)) {
                    Text(stringResource(R.string.ide_screen_supported_variables), fontSize = 10.5.sp, fontWeight = FontWeight.Bold)
                    Text(stringResource(R.string.ide_screen_file_filebasename_filebasenamenoextension_filedirname), fontSize = 9.5.sp, fontFamily = FontFamily.Monospace)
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

