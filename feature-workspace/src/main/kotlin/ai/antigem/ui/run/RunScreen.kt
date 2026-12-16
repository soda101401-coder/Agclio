package ai.antigem.ui.run

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.core.resources.R
import ai.antigem.data.daemon.IdeDaemonManager
import ai.antigem.data.ide.RunConfigManager
import ai.antigem.data.ide.RunConfiguration
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.run.RunEntry
import ai.antigem.data.run.RunManager
import ai.antigem.data.run.RunPanel
import ai.antigem.data.run.RunStatus
import ai.antigem.data.run.RunTemplateGroup
import ai.antigem.data.run.RunTemplates
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.WorkspaceFolderBrowserDialog
import ai.antigem.ui.designsystem.DsPageFrame
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSegmentedContent
import ai.antigem.ui.designsystem.DsTopBar
import ai.antigem.ui.designsystem.LocalPageHeaderHeight
import ai.antigem.ui.designsystem.dsGroupedCanvasColor
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsSoftSelectedFill
import kotlinx.coroutines.launch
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
fun RunScreen(isVisible: Boolean, onClose: () -> Unit, onSendToChat: () -> Unit, onInstallRuntime: (() -> Unit)? = null) {
    val runs by RunManager.runs.collectAsState()
    // Full-screen Back belongs to the retained-route navigation host (M11).
    // results that finish while the screen is in front are seen already (no bubble for them later)
    LaunchedEffect(isVisible, runs) { if (isVisible) RunPanel.markSeen() }
    RunScreenContent(runs = runs, isVisible = isVisible, onClose = onClose, onSendToChat = onSendToChat, onInstallRuntime = onInstallRuntime)
}

/**
 * Above every screen: while a command runs the screen stays on, and while another screen is in front a bubble shows
 * the runs (spinner, then ✓ / ✗ until looked at); tapping it opens the Run screen.
 */
@Composable
fun RunBubbleHost(isRunScreen: Boolean) {
    val runs by RunManager.runs.collectAsState()
    val seen by RunPanel.seen.collectAsState()
    val anyRunning = runs.any { it.status == RunStatus.RUNNING }
    // keepScreenOn on any view of the window keeps it on, without touching the flag other screens set
    androidx.compose.ui.viewinterop.AndroidView(
        factory = { android.view.View(it) },
        update = { it.keepScreenOn = anyRunning },
        modifier = Modifier.size(1.dp)
    )
    val showBubble = !isRunScreen && runs.any { it.status == RunStatus.RUNNING || RunPanel.key(it) !in seen }
    if (showBubble) RunBubble(runs, seen)
}

@Composable
private fun RunScreenContent(runs: List<RunEntry>, isVisible: Boolean, onClose: () -> Unit, onSendToChat: () -> Unit, onInstallRuntime: (() -> Unit)?) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { RunPanelPrefs(context) }
    val activeProject by IdeDaemonManager.activeProject.collectAsState()
    val ideProjects by IdeDaemonManager.projects.collectAsState()

    var folder by remember { mutableStateOf(prefs.folder ?: activeProject?.path ?: "") }
    var filter by remember { mutableStateOf(CommandFilter.PROJECT) }
    var refreshKey by remember { mutableIntStateOf(0) }
    var projectConfigs by remember { mutableStateOf<List<RunConfiguration>>(emptyList()) }
    var projectFileBroken by remember { mutableStateOf(false) }
    var globalConfigs by remember { mutableStateOf<List<RunConfiguration>>(emptyList()) }
    var suggested by remember { mutableStateOf<List<RunTemplateGroup>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<CommandEdit?>(null) }
    var showBrowser by remember { mutableStateOf(false) }
    val selectedRunId by RunPanel.selectedRunId.collectAsState()
    val selectedRun = runs.find { it.id == selectedRunId }
    var showRuns by remember { mutableStateOf(selectedRun != null) }
    LaunchedEffect(selectedRunId) { if (selectedRunId != null) showRuns = true }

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
        folder = path.trimEnd('/').ifBlank { path }
        prefs.remember(folder)
    }
    val requestedFolder by RunPanel.requestedFolder.collectAsState()
    LaunchedEffect(requestedFolder) {
        requestedFolder?.let { pickFolder(it); RunPanel.requestedFolder.value = null }
    }

    fun readyToRun(): Boolean {
        if (cannotRun) {
            ai.antigem.ui.components.AppToastHelper.showToast(
                "这台电脑不允许手机执行命令", ai.antigem.ui.components.ChatToastType.ERROR
            )
            return false
        }
        if (!AuthPreferences.currentRemoteMode && onInstallRuntime != null) {
            onInstallRuntime()
            return false
        }
        return true
    }

    fun start(name: String, command: String, cwd: String?, env: Map<String, String>? = null, args: List<String>? = null) {
        if (!readyToRun()) return
        val resolved = RunConfigManager.resolveVariables(command, null, folder)
        val run = RunManager.start(context, name, RunConfigManager.commandWithOptions(resolved, args, env), resolveCwd(cwd, folder))
        if (folder.isNotBlank()) prefs.remember(folder)
        RunPanel.selectedRunId.value = run.id
        showRuns = true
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
            // moved between Project and Global: drop it from where it was
            if (ok && edit.originalName != null && edit.wasGlobal != global) {
                if (edit.wasGlobal) RunConfigManager.saveGlobal(context, globalConfigs.filterNot { it.name == edit.originalName })
                else RunConfigManager.saveProject(folder, projectConfigs.filterNot { it.name == edit.originalName })
            }
            if (!ok) ai.antigem.ui.components.AppToastHelper.showToast("无法保存命令", ai.antigem.ui.components.ChatToastType.ERROR)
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
                    showRuns = showRuns,
                    runCount = runs.size,
                    runningCount = runs.count { it.status == RunStatus.RUNNING },
                    onShowCommands = { showRuns = false },
                    onShowRuns = {
                        showRuns = true
                        if (selectedRun == null) RunPanel.selectedRunId.value = runs.lastOrNull()?.id
                    }
                )
            }
        }
    ) {
        val headerHeight = LocalPageHeaderHeight.current
        Box(Modifier.fillMaxSize().padding(top = headerHeight)) {
            DsSegmentedContent(
                selected = showRuns,
                indexOf = { if (it) 1 else 0 },
                modifier = Modifier.fillMaxSize(),
                label = "run_screen_tab"
            ) { showingRuns ->
                if (showingRuns) {
                RunsView(
                    runs = runs,
                    isVisible = isVisible,
                    selected = selectedRun ?: runs.lastOrNull(),
                    onSelect = { RunPanel.selectedRunId.value = it },
                    onRestart = { id -> if (readyToRun()) RunManager.restart(context, id) },
                    onSendToChat = { run ->
                        RunPanel.chatHandoff.value = chatText(run, RunManager.recentOutput(run.id))
                        onSendToChat()
                    },
                    onBackToCommands = { showRuns = false }
                )
            } else {
                CommandsView(
                    folder = folder,
                    activeProjectPath = activeProject?.path,
                    ideProjects = ideProjects.map { it.path },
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
                    onRunConfig = { start(it.name, it.command.orEmpty(), it.cwd, it.env, it.args) },
                    onRunTemplate = { start(it.name, it.command, it.cwd) },
                    onAddTemplate = { t ->
                        scope.launch {
                            val list = projectConfigs.filterNot { it.name.equals(t.name, ignoreCase = true) }
                            if (RunConfigManager.saveProject(folder, list + t.toConfig())) {
                                ai.antigem.ui.components.AppToastHelper.showToast(context.getString(R.string.run_screen_template_added, t.name))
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
    }

    editing?.let { edit ->
        CommandEditorDialog(
            edit = edit,
            canSaveToProject = folder.isNotBlank(),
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

@Composable
private fun RunModeToggle(
    showRuns: Boolean,
    runCount: Int,
    runningCount: Int,
    onShowCommands: () -> Unit,
    onShowRuns: () -> Unit
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(AgclioDesign.radii.md))
            .background(dsGroupedCardColor())
            .border(
                AgclioDesign.borders.hairline,
                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
                RoundedCornerShape(AgclioDesign.radii.md)
            )
    ) {
        Row(
            Modifier.padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            SegmentButton("命令", selected = !showRuns, onClick = onShowCommands)
            SegmentButton(
                if (runningCount > 0) "运行中 · $runningCount" else "记录 ($runCount)",
                selected = showRuns,
                enabled = runCount > 0,
                onClick = onShowRuns
            )
        }
    }
}

@Composable
private fun SegmentButton(label: String, selected: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(AgclioDesign.radii.sm))
            .background(if (selected) dsSoftSelectedFill() else Color.Transparent)
            .clickable(enabled = enabled, onClick = onClick)
    ) {
        Text(
            label,
            fontSize = 12.5.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            color = when {
                selected -> MaterialTheme.colorScheme.onSurface
                enabled -> MaterialTheme.colorScheme.onSurfaceVariant
                else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = AgclioDesign.alpha.disabled)
            },
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
        )
    }
}
