package com.agclio.ui.run

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.agclio.core.resources.R
import com.agclio.data.daemon.IdeDaemonManager
import com.agclio.data.ide.RunConfigManager
import com.agclio.data.ide.RunConfiguration
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.run.RunEntry
import com.agclio.data.run.RunManager
import com.agclio.data.run.RunPanel
import com.agclio.data.run.RunStatus
import com.agclio.data.run.RunTemplateGroup
import com.agclio.data.run.RunTemplates
import com.agclio.data.webpreview.WebPreviewBridge
import com.agclio.theme.AgclioDesign
import com.agclio.ui.components.WorkspaceFolderBrowserDialog
import com.agclio.ui.designsystem.DsPageFrame
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsTopBar
import com.agclio.ui.designsystem.LocalPageHeaderHeight
import com.agclio.ui.designsystem.dsGroupedCanvasColor
import com.agclio.ui.designsystem.DsSegmentOption
import com.agclio.ui.designsystem.DsTopBarSelector
import com.agclio.ui.designsystem.dsSoftSelectedFill
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import org.json.JSONArray

/** The last folder the Run panel worked in, and the recent ones, kept across app starts. */
private class RunPanelPrefs(context: Context) {
    private val prefs = context.getSharedPreferences("antigem_run_panel", Context.MODE_PRIVATE)
    var folder: String?
        get() = prefs.getString("folder", null)
        set(value) { prefs.edit().putString("folder", value).apply() }
    val recent: List<String>
        get() = runCatching { JSONArray(prefs.getString("recent", "[]")).let { a -> List(a.length()) { a.getString(it) } } }.getOrDefault(emptyList())

    fun remember(folder: String) {
        val list = (listOf(folder) + recent.filter { it != folder }).take(8)
        prefs.edit().putString("folder", folder).putString("recent", JSONArray(list).toString()).apply()
    }
}

/**
 * The Run screen, one of the app's screens like Chat, IDE and Terminal (floating switcher → Run): a folder's commands,
 * and the live terminal of each run. Runs keep going when another screen is in front. [onClose] goes back to the
 * previous screen; [onSendToChat] switches to the chat after a run's output was put in its message box.
 */
@Composable
fun RunScreen(isVisible: Boolean, onClose: () -> Unit, onSendToChat: () -> Unit, onInstallRuntime: (() -> Unit)? = null, designTarget: () -> com.agclio.data.webpreview.DesignTarget? = { null }, designTargetStillSelected:(com.agclio.data.webpreview.DesignTarget)->Boolean={false}) {
    val context = LocalContext.current
    LaunchedEffect(context, isVisible) { if (isVisible) RunManager.refresh(context) else RunManager.initialize(context) }
    val runs by RunManager.runs.collectAsStateWithLifecycle()
    // Full-screen Back belongs to the retained-route navigation host (M11).
    // results that finish while the screen is in front are seen already (no bubble for them later)
    LaunchedEffect(isVisible, runs) { if (isVisible) RunPanel.markSeen() }
    RunScreenContent(runs = runs, isVisible = isVisible, onClose = onClose, onSendToChat = onSendToChat, onInstallRuntime = onInstallRuntime, designTarget = designTarget, designTargetStillSelected=designTargetStillSelected)
}

/**
 * Above every screen: while a command runs the screen stays on, and while another screen is in front a bubble shows
 * the runs (spinner, then ✓ / ✗ until looked at); tapping it opens the Run screen.
 */
@Composable
fun RunBubbleHost(isRunScreen: Boolean) {
    val context = LocalContext.current
    LaunchedEffect(context) { RunManager.initialize(context) }
    val runs by RunManager.runs.collectAsStateWithLifecycle()
    val seen by RunPanel.seen.collectAsStateWithLifecycle()
    val anyRunning = runs.any { it.status == RunStatus.RUNNING }
    // keepScreenOn on any view of the window keeps it on, without touching the flag other screens set
    androidx.compose.ui.viewinterop.AndroidView(
        factory = { android.view.View(it) },
        update = { it.keepScreenOn = anyRunning },
        modifier = Modifier.size(1.dp)
    )
    val showBubble = !isRunScreen && (anyRunning || runs.any { RunPanel.key(it) !in seen })
    if (showBubble) RunBubble(runs, seen)
}

@Composable
private fun RunScreenContent(runs: List<RunEntry>, isVisible: Boolean, onClose: () -> Unit, onSendToChat: () -> Unit, onInstallRuntime: (() -> Unit)?, designTarget: () -> com.agclio.data.webpreview.DesignTarget?,designTargetStillSelected:(com.agclio.data.webpreview.DesignTarget)->Boolean) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { RunPanelPrefs(context) }
    val activeProjectPath by remember {
        IdeDaemonManager.activeProject.map { it?.path }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = IdeDaemonManager.activeProject.value?.path)
    val ideProjectPaths by remember {
        IdeDaemonManager.projects.map { list -> list.map { it.path } }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = IdeDaemonManager.projects.value.map { it.path })

    var selectedFolder by remember { mutableStateOf(prefs.folder ?: activeProjectPath ?: "") }
    val folder = selectedFolder
    var filter by remember { mutableStateOf(CommandFilter.PROJECT) }
    var refreshKey by remember { mutableIntStateOf(0) }
    var projectConfigs by remember(folder) { mutableStateOf<List<RunConfiguration>>(emptyList()) }
    var projectFileBroken by remember(folder) { mutableStateOf(false) }
    var globalConfigs by remember { mutableStateOf<List<RunConfiguration>>(emptyList()) }
    var suggested by remember(folder) { mutableStateOf<List<RunTemplateGroup>>(emptyList()) }
    var loading by remember(folder) { mutableStateOf(folder.isNotBlank()) }
    var editing by remember(folder) { mutableStateOf<CommandEdit?>(null) }
    var showBrowser by remember { mutableStateOf(false) }
    val selectedRunId by RunPanel.selectedRunId.collectAsStateWithLifecycle()
    val selectedRun = runs.find { it.id == selectedRunId }
    var activeTab by remember { mutableStateOf(if (selectedRun != null) RunScreenTab.RUNS else RunScreenTab.COMMANDS) }
    LaunchedEffect(selectedRunId) { if (selectedRunId != null) activeTab = RunScreenTab.RUNS }
    LaunchedEffect(Unit) {
        WebPreviewBridge.openRequests.collect { activeTab = RunScreenTab.PREVIEW }
    }

    // A PC that doesn't give the phone a shell: its folders can't be run in from here
    val cannotRun = AuthPreferences.currentRemoteMode && !AuthPreferences.remoteShell

    LaunchedEffect(folder, refreshKey) {
        if (folder.isBlank()) {
            projectConfigs = emptyList(); suggested = emptyList()
        } else {
            loading = true
            val loaded = RunConfigManager.loadProject(folder)
            projectFileBroken = loaded == null
            projectConfigs = loaded.orEmpty()
            suggested = RunTemplates.detect(context, folder)
            loading = false
        }
        globalConfigs = RunConfigManager.loadGlobal(context)
    }
    // Opening a folder with nothing saved yet: show what can be run in it
    LaunchedEffect(folder, loading) {
        if (!loading && projectConfigs.isEmpty() && suggested.isNotEmpty() && filter == CommandFilter.PROJECT) filter = CommandFilter.SUGGESTED
    }

    fun pickFolder(path: String) {
        val target = path.trimEnd('/').ifBlank { path }
        selectedFolder = target
        prefs.remember(target)
    }
    val requestedFolder by RunPanel.requestedFolder.collectAsStateWithLifecycle()
    LaunchedEffect(requestedFolder) {
        requestedFolder?.let { pickFolder(it); RunPanel.requestedFolder.value = null }
    }

    fun readyToRun(): Boolean {
        if (cannotRun) {
            com.agclio.ui.components.AppToastHelper.showToast(
                context.getString(R.string.workspace_guidance_run_remote_shell_disabled),
                com.agclio.ui.components.ChatToastType.ERROR
            )
            return false
        }
        if (!AuthPreferences.currentRemoteMode && onInstallRuntime != null) {
            onInstallRuntime()
            return false
        }
        return true
    }

    fun showRunLaunchFailure() {
        com.agclio.ui.components.AppToastHelper.showToast(
            context.getString(R.string.run_screen_a_run_failed),
            com.agclio.ui.components.ChatToastType.ERROR
        )
    }

    fun start(name: String, command: String, cwd: String?, env: Map<String, String>? = null, args: List<String>? = null) {
        if (!readyToRun()) return
        val resolved = RunConfigManager.resolveVariables(command, null, folder)
        val workingDir = RunConfigManager.resolveWorkingDir(cwd, null, folder).orEmpty()
        val owner = designTarget()?.takeIf(designTargetStillSelected)
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val run = RunManager.start(context, name, RunConfigManager.commandWithOptions(resolved, args, env), workingDir,
                    designTarget = owner)
                if (folder.isNotBlank()) prefs.remember(folder)
                RunPanel.selectedRunId.value = run.id
                activeTab = RunScreenTab.RUNS
            } catch (c: CancellationException) { throw c }
            catch (_: Exception) { showRunLaunchFailure() }
        }
    }

    fun saveCommand(edit: CommandEdit, config: RunConfiguration, global: Boolean) {
        scope.launch {
            val ok = if (global) {
                val list = globalConfigs.filterNot { it.name.equals(edit.originalName ?: config.name, ignoreCase = true) || it.name.equals(config.name, ignoreCase = true) }
                RunConfigManager.saveGlobal(context, list + config)
            } else {
                val list = projectConfigs.filterNot { it.name.equals(edit.originalName ?: config.name, ignoreCase = true) || it.name.equals(config.name, ignoreCase = true) }
                RunConfigManager.saveProject(folder, list + config)
            }
            val errorMessage = when {
                !ok -> context.getString(R.string.workspace_guidance_run_save_failed)
                edit.originalName != null && edit.wasGlobal != global -> {
                    val removed = if (edit.wasGlobal) {
                        RunConfigManager.saveGlobal(context, globalConfigs.filterNot { it.name == edit.originalName })
                    } else {
                        RunConfigManager.saveProject(folder, projectConfigs.filterNot { it.name == edit.originalName })
                    }
                    if (removed) null else context.getString(R.string.run_screen_command_move_unconfirmed)
                }
                else -> null
            }
            if (errorMessage != null) {
                com.agclio.ui.components.AppToastHelper.showToast(errorMessage, com.agclio.ui.components.ChatToastType.ERROR)
            }
            filter = if (global) CommandFilter.GLOBAL else CommandFilter.PROJECT
            refreshKey++
        }
    }

    fun deleteCommand(config: RunConfiguration, global: Boolean) {
        scope.launch {
            if (global) RunConfigManager.saveGlobal(context, globalConfigs.filterNot { it.name == config.name })
            else RunConfigManager.saveProject(folder, projectConfigs.filterNot { it.name == config.name })
            refreshKey++
        }
    }

    DsPageFrame(
        containerColor = dsGroupedCanvasColor(),
        overlayHeader = true,
        header = {
            DsTopBar(
                title = stringResource(R.string.agy_cloud_ui_run),
                navigationIcon = DsRoundedIcons.Back,
                navigationDescription = stringResource(R.string.agent_approval_panel_back),
                onNavigateBack = onClose,
                scrolled = false,
                titleLeading = {
                    Box(
                        Modifier
                            .size(30.dp)
                            .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                            .background(dsSoftSelectedFill()),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(DsRoundedIcons.Play, null, tint = MaterialTheme.colorScheme.onSurface, modifier = Modifier.size(18.dp))
                    }
                },
                containerColor = dsGroupedCanvasColor()
            ) {
                RunModeToggle(
                    activeTab = activeTab,
                    runCount = runs.size,
                    runningCount = runs.count { it.status == RunStatus.RUNNING },
                    onSelectTab = { tab ->
                        activeTab = tab
                        if (tab == RunScreenTab.RUNS && selectedRun == null) {
                            RunPanel.selectedRunId.value = runs.lastOrNull()?.id
                        }
                    }
                )
            }
        }
    ) {
        val headerHeight = LocalPageHeaderHeight.current
        Box(Modifier.fillMaxSize().padding(top = headerHeight)) {
            // Keep WebPreviewPanel's AndroidView(WebView) out of AnimatedContent.
            when (activeTab) {
                    RunScreenTab.RUNS -> RunsView(
                        runs = runs,
                        isVisible = isVisible,
                        selected = selectedRun ?: runs.lastOrNull(),
                        onSelect = { RunPanel.selectedRunId.value = it },
                        onRestart = { id ->
                            if (readyToRun()) scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                try { RunManager.restart(context, id) }
                                catch (c: CancellationException) { throw c }
                                catch (_: Exception) { showRunLaunchFailure() }
                            }
                        },
                        onOpenPreview = { run, url ->
                            WebPreviewBridge.requestOpen(url, run.previewSource(url))
                            activeTab = RunScreenTab.PREVIEW
                        },
                        onSendToChat = { run ->
                            RunPanel.chatHandoff.value = chatText(run, RunManager.recentOutput(run.id))
                            onSendToChat()
                        },
                        onBackToCommands = { activeTab = RunScreenTab.COMMANDS }
                    )
                    RunScreenTab.PREVIEW -> DesignPreviewPanel(runs,isVisible,designTarget,designTargetStillSelected,onSendToChat)
                    RunScreenTab.COMMANDS -> CommandsView(
                    isVisible = isVisible,
                    folder = folder,
                    activeProjectPath = activeProjectPath,
                    ideProjects = ideProjectPaths,
                    recent = prefs.recent,
                    filter = filter,
                    onFilter = { filter = it },
                    loading = loading,
                    cannotRun = cannotRun,
                    projectConfigs = projectConfigs,
                    projectFileBroken = projectFileBroken,
                    globalConfigs = globalConfigs,
                    suggested = suggested,
                    onPickFolder = ::pickFolder,
                    onBrowse = { showBrowser = true },
                    onRunConfig = { cfg ->
                        if (cfg.type.equals("webview", ignoreCase = true)) {
                            val target = cfg.command?.takeIf { it.isNotBlank() } ?: cfg.file.orEmpty()
                            if (target.isNotBlank()) WebPreviewBridge.requestOpen(target)
                            activeTab = RunScreenTab.PREVIEW
                        } else {
                            start(cfg.name, cfg.command.orEmpty(), cfg.cwd, cfg.env, cfg.args)
                        }
                    },
                    onRunTemplate = { start(it.name, it.command, it.cwd) },
                    onAddTemplate = { t ->
                        scope.launch {
                            val list = projectConfigs.filterNot { it.name.equals(t.name, ignoreCase = true) }
                            if (RunConfigManager.saveProject(folder, list + t.toConfig())) {
                                com.agclio.ui.components.AppToastHelper.showToast(context.getString(R.string.run_screen_template_added, t.name))
                            }
                            refreshKey++
                        }
                    },
                    onNew = { editing = CommandEdit(global = filter == CommandFilter.GLOBAL || folder.isBlank()) },
                    onEdit = { cfg, global -> editing = CommandEdit(cfg, cfg.name, global, global) },
                    onDuplicate = { cfg, global -> editing = CommandEdit(cfg.copy(name = cfg.name + " copy"), null, global, global) },
                    onDelete = ::deleteCommand
                )
            }
        }
    }

    editing?.let { edit ->
        CommandEditorDialog(
            edit = edit,
            canSaveToProject = folder.isNotBlank() && !loading && !projectFileBroken,
            onDismiss = { editing = null },
            onSave = { cfg, global -> editing = null; saveCommand(edit, cfg, global) }
        )
    }
    if (showBrowser) {
        WorkspaceFolderBrowserDialog(
            initialPath = folder.ifBlank { null },
            onSelectFolder = { pickFolder(it.path); showBrowser = false },
            onDismiss = { showBrowser = false }
        )
    }
}

private enum class RunScreenTab { COMMANDS, RUNS, PREVIEW }

@Composable
private fun RunModeToggle(
    activeTab: RunScreenTab,
    runCount: Int,
    runningCount: Int,
    onSelectTab: (RunScreenTab) -> Unit
) {
    DsTopBarSelector(
        options = listOf(
            DsSegmentOption(RunScreenTab.COMMANDS, stringResource(R.string.main_ui_commands)),
            DsSegmentOption(
                RunScreenTab.RUNS,
                if (runningCount > 0) stringResource(R.string.run_screen_running_count, runningCount)
                else stringResource(R.string.run_screen_history_count, runCount),
                enabled = runCount > 0
            ),
            DsSegmentOption(RunScreenTab.PREVIEW, stringResource(R.string.run_screen_preview))
        ),
        selected = activeTab,
        onSelect = onSelectTab
    )
}
