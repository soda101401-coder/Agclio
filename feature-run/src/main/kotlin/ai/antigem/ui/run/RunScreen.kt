package ai.antigem.ui.run

import ai.antigem.ui.designsystem.DsActivityIndicator
import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import ai.antigem.data.daemon.IdeDaemonManager
import ai.antigem.data.ide.RunConfigManager
import ai.antigem.data.ide.RunConfiguration
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.run.RunEntry
import ai.antigem.data.run.RunManager
import ai.antigem.data.run.RunPanel
import ai.antigem.data.run.RunStatus
import ai.antigem.data.run.RunTemplate
import ai.antigem.data.run.RunTemplateGroup
import ai.antigem.data.run.RunTemplates
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.components.WorkspaceFolderBrowserDialog
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIcon
import ai.antigem.ui.designsystem.DsIconKind
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsPresetChip
import ai.antigem.ui.designsystem.DsPrimaryPillButton
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.dsGroupedCanvasColor
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsHighContrastFill
import ai.antigem.ui.designsystem.dsOnHighContrastFill
import ai.antigem.ui.designsystem.dsSoftSelectedFill
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import kotlin.math.roundToInt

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

private enum class CommandFilter(val label: String) { PROJECT("项目"), GLOBAL("全局"), SUGGESTED("建议") }

/**
 * The Run screen, one of the app's screens like Chat, IDE and Terminal (floating switcher → Run): a folder's commands,
 * and the live terminal of each run. Runs keep going when another screen is in front. [onClose] goes back to the
 * previous screen; [onSendToChat] switches to the chat after a run's output was put in its message box.
 */
@Composable
fun RunScreen(isVisible: Boolean, onClose: () -> Unit, onSendToChat: () -> Unit) {
    val runs by RunManager.runs.collectAsState()
    BackHandler(enabled = isVisible) { onClose() }
    // results that finish while the screen is in front are seen already (no bubble for them later)
    LaunchedEffect(isVisible, runs) { if (isVisible) RunPanel.markSeen() }
    RunScreenContent(runs = runs, isVisible = isVisible, onClose = onClose, onSendToChat = onSendToChat)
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
private fun RunScreenContent(runs: List<RunEntry>, isVisible: Boolean, onClose: () -> Unit, onSendToChat: () -> Unit) {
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

    fun start(name: String, command: String, cwd: String?, env: Map<String, String>? = null, args: List<String>? = null) {
        if (cannotRun) {
            ai.antigem.ui.components.AppToastHelper.showToast(
                "这台电脑不允许手机执行命令", ai.antigem.ui.components.ChatToastType.ERROR
            )
            return
        }
        val resolved = RunConfigManager.resolveVariables(command, null, folder)
        val withArgs = if (args.isNullOrEmpty()) resolved else resolved + " " + args.joinToString(" ") { shellQuote(it) }
        val exports = env.orEmpty().entries.joinToString("") { (k, v) -> "export $k=${shellQuote(v)}\n" }
        val run = RunManager.start(context, name, exports + withArgs, resolveCwd(cwd, folder))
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

    Surface(color = dsGroupedCanvasColor(), modifier = Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize()) {
                PanelHeader(
                    onClose = onClose,
                    showRuns = showRuns,
                    runCount = runs.size,
                    runningCount = runs.count { it.status == RunStatus.RUNNING },
                    onShowCommands = { showRuns = false },
                    onShowRuns = {
                        showRuns = true
                        if (selectedRun == null) RunPanel.selectedRunId.value = runs.lastOrNull()?.id
                    }
                )
                if (showRuns) {
                    RunsView(
                        runs = runs,
                        isVisible = isVisible,
                        selected = selectedRun ?: runs.lastOrNull(),
                        onSelect = { RunPanel.selectedRunId.value = it },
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
                                    ai.antigem.ui.components.AppToastHelper.showToast("已把「${t.name}」添加到项目")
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
private fun PanelHeader(
    onClose: () -> Unit,
    showRuns: Boolean,
    runCount: Int,
    runningCount: Int,
    onShowCommands: () -> Unit,
    onShowRuns: () -> Unit
) {
    Row(
        Modifier
            .fillMaxWidth()
            .background(dsGroupedCanvasColor())
            .statusBarsPadding()
            .padding(start = 6.dp, end = 14.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        DsIconButton(
            icon = DsRoundedIcons.Back,
            label = stringResource(R.string.agent_approval_panel_back),
            onClick = onClose,
            tint = MaterialTheme.colorScheme.onSurface,
            iconSize = 24.dp
        )
        Box(
            Modifier.size(34.dp).clip(RoundedCornerShape(AntiGemDesign.radii.sm)).background(dsSoftSelectedFill()),
            contentAlignment = Alignment.Center
        ) { Icon(DsRoundedIcons.Play, null, tint = MaterialTheme.colorScheme.onSurface, modifier = Modifier.size(20.dp)) }
        Spacer(Modifier.width(10.dp))
        Text(
            stringResource(R.string.agy_cloud_ui_run),
            style = AntiGemDesign.typography.pageTitle,
            color = MaterialTheme.colorScheme.onSurface
        )
        Spacer(Modifier.weight(1f))
        Surface(
            shape = RoundedCornerShape(AntiGemDesign.radii.md),
            color = dsGroupedCardColor(),
            border = BorderStroke(AntiGemDesign.borders.hairline, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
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
    DsHairlineDivider()
}

@Composable
private fun SegmentButton(label: String, selected: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(AntiGemDesign.radii.sm),
        color = if (selected) dsSoftSelectedFill() else Color.Transparent
    ) {
        Text(
            label,
            fontSize = 12.5.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            color = when {
                selected -> MaterialTheme.colorScheme.onSurface
                enabled -> MaterialTheme.colorScheme.onSurfaceVariant
                else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = AntiGemDesign.alpha.disabled)
            },
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
        )
    }
}

// ---------------------------------------------------------------- commands

@Composable
private fun CommandsView(
    folder: String,
    activeProjectPath: String?,
    ideProjects: List<String>,
    recent: List<String>,
    filter: CommandFilter,
    onFilter: (CommandFilter) -> Unit,
    loading: Boolean,
    cannotRun: Boolean,
    projectConfigs: List<RunConfiguration>,
    projectFileBroken: Boolean,
    globalConfigs: List<RunConfiguration>,
    suggested: List<RunTemplateGroup>,
    onPickFolder: (String) -> Unit,
    onBrowse: () -> Unit,
    onRunConfig: (RunConfiguration) -> Unit,
    onRunTemplate: (RunTemplate) -> Unit,
    onAddTemplate: (RunTemplate) -> Unit,
    onNew: () -> Unit,
    onEdit: (RunConfiguration, Boolean) -> Unit,
    onDuplicate: (RunConfiguration, Boolean) -> Unit,
    onDelete: (RunConfiguration, Boolean) -> Unit
) {
    // Commands written for the IDE's open file (${file}…) mean nothing here
    val usableProject = projectConfigs.filterNot { isIdeOnly(it) }
    val hiddenIdeOnly = projectConfigs.size - usableProject.size
    val suggestedCount = suggested.sumOf { it.templates.size }

    Column(Modifier.fillMaxSize().navigationBarsPadding().imePadding()) {
        FolderRow(folder, activeProjectPath, ideProjects, recent, onPickFolder, onBrowse)

        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = AntiGemDesign.spacing.screenHorizontal, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            CommandFilter.entries.forEach { f ->
                val count = when (f) {
                    CommandFilter.PROJECT -> usableProject.size
                    CommandFilter.GLOBAL -> globalConfigs.size
                    CommandFilter.SUGGESTED -> suggestedCount
                }
                DsPresetChip(label = "${f.label} ($count)", selected = filter == f, onClick = { onFilter(f) })
            }
        }

        if (cannotRun) {
            Box(Modifier.padding(horizontal = AntiGemDesign.spacing.screenHorizontal)) {
                Banner("这台电脑不允许手机执行命令。请在电脑上开启（shell 访问），或切换到手机。", AppColors.warning)
            }
        }

        LazyColumn(
            Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = AntiGemDesign.spacing.screenHorizontal, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.listItemGap)
        ) {
            if (loading) {
                item { Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { DsLoadingRow(label = "正在加载命令…") } }
            }
            when (filter) {
                CommandFilter.PROJECT -> {
                    if (folder.isBlank()) {
                        item { EmptyHint("先在上面选一个文件夹：它的命令保存在该文件夹的 .antigem/run.json 里。") }
                    } else {
                        if (projectFileBroken) item { Banner("这个文件夹里的 .antigem/run.json 不是有效的 JSON。修好它（或删掉）才能看到其中的命令。", AppColors.danger) }
                        if (usableProject.isEmpty() && !loading && !projectFileBroken) {
                            item {
                                EmptyHint(
                                    if (suggestedCount > 0) "这个文件夹还没有保存的命令。自己加一条，或从「建议」（$suggestedCount）里挑一条。"
                                    else "这个文件夹还没有保存的命令。在下面添加一条。"
                                )
                            }
                        }
                        itemsIndexed(usableProject, key = { i, c -> "p:$i:" + c.name }) { _, cfg ->
                            CommandRow(cfg.name, cfg.command.orEmpty(), cfg.cwd, onRun = { onRunConfig(cfg) },
                                onEdit = { onEdit(cfg, false) }, onDuplicate = { onDuplicate(cfg, false) }, onDelete = { onDelete(cfg, false) })
                        }
                        if (hiddenIdeOnly > 0) {
                            item { Text(stringResource(R.string.run_screen_ide_only_command_s_hidden_they_use, hiddenIdeOnly.toString()), fontSize = 11.5.sp, color = AppColors.editorMuted, modifier = Modifier.padding(4.dp)) }
                        }
                    }
                }
                CommandFilter.GLOBAL -> {
                    if (globalConfigs.isEmpty()) {
                        item { EmptyHint("全局命令在任何文件夹都能用（在以上选中的文件夹里执行）。例如 adb devices、adb logcat 或备份脚本。") }
                    }
                    itemsIndexed(globalConfigs, key = { i, c -> "g:$i:" + c.name }) { _, cfg ->
                        CommandRow(cfg.name, cfg.command.orEmpty(), cfg.cwd, onRun = { onRunConfig(cfg) },
                            onEdit = { onEdit(cfg, true) }, onDuplicate = { onDuplicate(cfg, true) }, onDelete = { onDelete(cfg, true) })
                    }
                }
                CommandFilter.SUGGESTED -> {
                    if (suggested.isEmpty() && !loading) {
                        item { EmptyHint(if (folder.isBlank()) "选一个文件夹，看看里面能跑什么。" else "这个文件夹里没认出可跑的项目（Flutter、React Native、Android Gradle、Node.js、Python、Go、Rust、make）。") }
                    }
                    suggested.forEach { group ->
                        item(key = "h:" + group.kind) {
                            DsSectionHeader(title = group.kind, modifier = Modifier.padding(top = 8.dp, bottom = 2.dp))
                        }
                        if (group.needsAndroidSetup) {
                            item(key = "w:" + group.kind) {
                                Banner("这些需要 Android 构建工具：请先在 设置 → Android 开发 里配好。", AppColors.warning)
                            }
                        }
                        itemsIndexed(group.templates, key = { i, t -> "s:" + group.kind + ":$i" }) { _, t ->
                            TemplateRow(t, onRun = { onRunTemplate(t) }, onAdd = if (folder.isNotBlank()) ({ onAddTemplate(t) }) else null)
                        }
                    }
                }
            }
        }

        DsHairlineDivider()
        Row(
            Modifier
                .fillMaxWidth()
                .background(dsGroupedCanvasColor())
                .padding(horizontal = AntiGemDesign.spacing.screenHorizontal, vertical = 10.dp),
            horizontalArrangement = Arrangement.End
        ) {
            DsPrimaryPillButton(
                text = stringResource(R.string.run_screen_new_command),
                leadingIcon = DsRoundedIcons.Add,
                onClick = onNew
            )
        }
    }
}

@Composable
private fun FolderRow(
    folder: String,
    activeProjectPath: String?,
    ideProjects: List<String>,
    recent: List<String>,
    onPick: (String) -> Unit,
    onBrowse: () -> Unit
) {
    var menu by remember { mutableStateOf(false) }
    val isDark = isAppInDarkTheme()
    Box(Modifier.padding(start = AntiGemDesign.spacing.screenHorizontal, end = AntiGemDesign.spacing.screenHorizontal, top = 12.dp, bottom = 4.dp)) {
        Surface(
            onClick = { menu = true },
            shape = RoundedCornerShape(AntiGemDesign.radii.cardGroup),
            color = dsGroupedCardColor(),
            border = if (isDark) BorderStroke(AntiGemDesign.borders.hairline, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)) else null,
            shadowElevation = if (isDark) 0.dp else 0.5.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(36.dp)
                        .clip(RoundedCornerShape(AntiGemDesign.radii.sm))
                        .background(dsSoftSelectedFill()),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(DsRoundedIcons.FolderOpen, null, tint = MaterialTheme.colorScheme.onSurface, modifier = Modifier.size(19.dp))
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        if (folder.isBlank()) stringResource(R.string.run_screen_choose_a_folder) else folder.substringAfterLast('/').ifBlank { folder },
                        style = AntiGemDesign.typography.rowTitle,
                        color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis
                    )
                    if (folder.isNotBlank()) {
                        Text(shortPath(folder), fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis, fontFamily = FontFamily.Monospace)
                    }
                }
                Icon(Icons.Filled.UnfoldMore, stringResource(R.string.run_screen_change_folder), tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
            }
        }
        DsAnchoredPopup(expanded = menu, onDismissRequest = { menu = false }) {
            val seen = mutableSetOf<String>()
            val choices = buildList {
                activeProjectPath?.let { add(it to "IDE 项目") }
                recent.forEach { add(it to "最近") }
                ideProjects.forEach { add(it to "项目") }
            }.filter { seen.add(it.first.trimEnd('/')) }.take(14)
            choices.forEach { (path, label) ->
                DsActionItem(
                    text = {
                        Column {
                            Text(path.substringAfterLast('/').ifBlank { path }, fontSize = 13.5.sp, fontWeight = if (path == folder) FontWeight.Bold else FontWeight.Normal)
                            Text("$label · ${shortPath(path)}", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    },
                    selected = path == folder,
                    onClick = { menu = false; onPick(path) }
                )
            }
            if (choices.isNotEmpty()) DsHairlineDivider()
            DsActionItem(
                leadingIcon = { DsIcon(DsIconKind.Search) },
                text = { Text(stringResource(R.string.run_screen_browse)) },
                onClick = { menu = false; onBrowse() }
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CommandRow(
    name: String,
    command: String,
    cwd: String?,
    onRun: () -> Unit,
    onEdit: () -> Unit,
    onDuplicate: () -> Unit,
    onDelete: () -> Unit
) {
    var menu by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    val isDark = isAppInDarkTheme()
    Surface(
        shape = RoundedCornerShape(AntiGemDesign.radii.cardGroup),
        color = dsGroupedCardColor(),
        border = if (isDark) BorderStroke(AntiGemDesign.borders.hairline, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)) else null,
        shadowElevation = if (isDark) 0.dp else 0.5.dp,
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(AntiGemDesign.radii.cardGroup)).combinedClickable(onClick = onRun, onLongClick = { menu = true })
    ) {
        Row(Modifier.padding(start = 10.dp, end = 4.dp, top = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                DsCircleIconButton(
                    icon = DsRoundedIcons.Play,
                    contentDescription = stringResource(R.string.run_screen_run, name.toString()),
                    onClick = onRun,
                    size = 36.dp,
                    iconSize = 20.dp,
                    containerColor = dsSoftSelectedFill(),
                    contentColor = MaterialTheme.colorScheme.onSurface,
                    shadowElevation = 0.dp,
                    border = null
                )
            }
            Column(Modifier.weight(1f).padding(horizontal = 6.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(name, style = AntiGemDesign.typography.rowTitle, color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(command, fontSize = 12.sp, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (!cwd.isNullOrBlank() && cwd != "\${workspaceFolder}") {
                    Text(stringResource(R.string.run_screen_in, cwd.toString()), fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.78f), maxLines = 1)
                }
            }
            Box {
                DsIconButton(
                    icon = DsRoundedIcons.More,
                    label = stringResource(R.string.text_selection_more),
                    onClick = { menu = true },
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    iconSize = 24.dp
                )
                DsAnchoredPopup(expanded = menu, onDismissRequest = { menu = false }, maxMenuWidth = 220.dp) {
                    DsActionItem(leadingIcon = { DsIcon(DsIconKind.Edit) }, text = { Text(stringResource(R.string.chat_screen_edit)) }, onClick = { menu = false; onEdit() })
                    DsActionItem(leadingIcon = { DsIcon(DsIconKind.Copy) }, text = { Text(stringResource(R.string.explorer_dialogs_duplicate)) }, onClick = { menu = false; onDuplicate() })
                    DsActionItem(leadingIcon = { DsIcon(DsIconKind.Delete, tint = MaterialTheme.colorScheme.error) }, text = { Text(stringResource(R.string.browser_screen_delete)) }, destructive = true, onClick = { menu = false; confirmDelete = true })
                }
            }
        }
    }
    if (confirmDelete) {
        DsConfirmDialog(
            title = stringResource(R.string.run_screen_delete, name.toString()),
            confirmLabel = stringResource(R.string.browser_screen_delete),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onConfirm = { confirmDelete = false; onDelete() },
            onDismiss = { confirmDelete = false }
        )
    }
}

@Composable
private fun TemplateRow(t: RunTemplate, onRun: () -> Unit, onAdd: (() -> Unit)?) {
    val isDark = isAppInDarkTheme()
    Surface(
        onClick = onRun,
        shape = RoundedCornerShape(AntiGemDesign.radii.cardGroup),
        color = dsGroupedCardColor(),
        border = if (isDark) BorderStroke(AntiGemDesign.borders.hairline, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)) else null,
        shadowElevation = if (isDark) 0.dp else 0.5.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(Modifier.padding(start = 10.dp, end = 4.dp, top = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                DsCircleIconButton(
                    icon = DsRoundedIcons.Play,
                    contentDescription = stringResource(R.string.run_screen_run, t.name.toString()),
                    onClick = onRun,
                    size = 36.dp,
                    iconSize = 20.dp,
                    containerColor = dsSoftSelectedFill(),
                    contentColor = MaterialTheme.colorScheme.onSurface,
                    shadowElevation = 0.dp,
                    border = null
                )
            }
            Column(Modifier.weight(1f).padding(horizontal = 6.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(t.name, style = AntiGemDesign.typography.rowTitle, color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    (t.cwd?.let { "cd $it && " } ?: "") + t.command,
                    fontSize = 12.sp, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis
                )
                t.note?.takeIf { it.isNotBlank() }?.let {
                    Text(it, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            if (onAdd != null) {
                DsIconButton(
                    icon = DsRoundedIcons.Save,
                    label = stringResource(R.string.run_screen_save_to_this_project),
                    onClick = onAdd,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    iconSize = 24.dp
                )
            }
        }
    }
}

@Composable
private fun Banner(text: String, color: Color) {
    val tone = when (color) {
        AppColors.danger -> DsStatusTone.DANGER
        AppColors.warning -> DsStatusTone.WARNING
        AppColors.success -> DsStatusTone.SUCCESS
        else -> DsStatusTone.NEUTRAL
    }
    DsHintBanner(
        text = text,
        icon = if (tone == DsStatusTone.DANGER) DsRoundedIcons.Error else DsRoundedIcons.Warning,
        tone = tone,
        modifier = Modifier.padding(vertical = 2.dp)
    )
}

@Composable
private fun EmptyHint(text: String) {
    DsEmptyState(
        icon = DsRoundedIcons.Terminal,
        title = text
    )
}

// ---------------------------------------------------------------- editor

private data class CommandEdit(
    val config: RunConfiguration? = null,
    /** Name before editing (null = a new command). */
    val originalName: String? = null,
    val global: Boolean = false,
    val wasGlobal: Boolean = false
)

@Composable
private fun CommandEditorDialog(
    edit: CommandEdit,
    canSaveToProject: Boolean,
    onDismiss: () -> Unit,
    onSave: (RunConfiguration, Boolean) -> Unit
) {
    var name by remember { mutableStateOf(edit.config?.name.orEmpty()) }
    var command by remember { mutableStateOf(edit.config?.command.orEmpty()) }
    var cwd by remember { mutableStateOf(edit.config?.cwd?.takeIf { it != "\${workspaceFolder}" }.orEmpty()) }
    var global by remember { mutableStateOf(edit.global || !canSaveToProject) }
    val canSave = name.isNotBlank() && command.isNotBlank()

    DsConfirmDialog(
        title = if (edit.originalName == null) stringResource(R.string.run_screen_new_command) else stringResource(R.string.run_screen_edit_command),
        confirmLabel = stringResource(R.string.claude_providers_page_save),
        dismissLabel = stringResource(R.string.accounts_ui_cancel),
        confirmEnabled = canSave,
        onConfirm = {
            val base = edit.config ?: RunConfiguration(name = name.trim())
            onSave(base.copy(name = name.trim(), type = "terminal", command = command.trim(), cwd = cwd.trim().ifBlank { null }), global)
        },
        onDismiss = onDismiss
    ) {
        DsTextField(
            value = name,
            onValueChange = { name = it },
            label = stringResource(R.string.browser_screen_name),
            placeholder = stringResource(R.string.run_screen_build_debug_apk),
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        DsTextField(
            value = command,
            onValueChange = { command = it },
            label = stringResource(R.string.agy_cloud_ui_command),
            placeholder = stringResource(R.string.run_screen_adev_gradlew_assembledebug),
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false),
            singleLine = false,
            minLines = 2,
            maxLines = 6,
            modifier = Modifier.fillMaxWidth()
        )
        DsTextField(
            value = cwd,
            onValueChange = { cwd = it },
            label = stringResource(R.string.run_screen_folder_optional),
            placeholder = stringResource(R.string.run_screen_android_empty_the_project_folder),
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false),
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        Text(stringResource(R.string.run_screen_save_to), style = AntiGemDesign.typography.sectionTitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DsPresetChip("本项目", selected = !global, onClick = { if (canSaveToProject) global = false })
            DsPresetChip("全局（任何文件夹）", selected = global, onClick = { global = true })
        }
        Text(
            if (global) stringResource(R.string.run_screen_kept_in_the_app_s_home_antigem)
            else stringResource(R.string.run_screen_saved_in_the_project_s_antigem_run),
            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

// ---------------------------------------------------------------- runs

@Composable
private fun RunsView(
    runs: List<RunEntry>,
    isVisible: Boolean,
    selected: RunEntry?,
    onSelect: (String) -> Unit,
    onSendToChat: (RunEntry) -> Unit,
    onBackToCommands: () -> Unit
) {
    val context = LocalContext.current
    if (selected == null) {
        Box(Modifier.fillMaxSize().navigationBarsPadding(), contentAlignment = Alignment.Center) {
            DsEmptyState(
                icon = DsRoundedIcons.Terminal,
                title = stringResource(R.string.run_screen_nothing_running),
                actionLabel = stringResource(R.string.run_screen_show_commands),
                onAction = onBackToCommands
            )
        }
        return
    }
    Column(Modifier.fillMaxSize()) {
        // one tab per run (Metro and a build side by side)
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            runs.forEach { run ->
                val isSel = run.id == selected.id
                Surface(
                    onClick = { onSelect(run.id) },
                    shape = RoundedCornerShape(AntiGemDesign.radii.md),
                    color = if (isSel) dsSoftSelectedFill() else dsGroupedCardColor(),
                    border = BorderStroke(
                        width = if (isSel) 1.dp else AntiGemDesign.borders.hairline,
                        color = if (isSel) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.22f) else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
                    )
                ) {
                    Row(Modifier.padding(start = 10.dp, end = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                        StatusDot(run.status, Modifier.size(14.dp))
                        Spacer(Modifier.width(7.dp))
                        Text(
                            run.name,
                            fontSize = 12.5.sp,
                            fontWeight = if (isSel) FontWeight.SemiBold else FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.widthIn(max = 160.dp)
                        )
                        DsIconButton(
                            icon = DsRoundedIcons.Close,
                            label = if (run.status == RunStatus.RUNNING) stringResource(R.string.run_screen_stop_and_close) else stringResource(R.string.accounts_ui_close),
                            onClick = { RunManager.remove(run.id) },
                            modifier = Modifier.size(30.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            iconSize = 15.dp
                        )
                    }
                }
            }
        }

        // the selected run: what, where, how it went
        Row(
            Modifier.fillMaxWidth().background(dsGroupedCardColor()).padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(selected.command.lineSequence().lastOrNull { it.isNotBlank() && !it.startsWith("export ") } ?: selected.command,
                    fontSize = 12.sp, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                DsStatusPill(
                    label = statusLine(selected, isVisible),
                    dotColor = statusColor(selected.status)
                )
            }
            if (selected.status == RunStatus.RUNNING) {
                Surface(
                    onClick = { RunManager.stop(selected.id) },
                    shape = RoundedCornerShape(AntiGemDesign.radii.pill),
                    color = AppColors.danger.copy(alpha = 0.14f),
                    border = BorderStroke(AntiGemDesign.borders.hairline, AppColors.danger.copy(alpha = 0.35f)),
                    modifier = Modifier.padding(horizontal = 4.dp)
                ) {
                    Row(Modifier.padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(DsRoundedIcons.Stop, null, tint = AppColors.danger, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.chat_input_bar_stop), fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = AppColors.danger)
                    }
                }
            } else {
                DsIconButton(
                    icon = DsRoundedIcons.Send,
                    label = stringResource(R.string.run_screen_send_output_to_chat),
                    onClick = { onSendToChat(selected) },
                    tint = if (selected.status == RunStatus.FAILED) AppColors.danger else MaterialTheme.colorScheme.onSurfaceVariant,
                    iconSize = 24.dp
                )
            }
            DsIconButton(
                icon = DsRoundedIcons.Refresh,
                label = stringResource(R.string.run_screen_run_again),
                onClick = { RunManager.restart(context, selected.id) },
                tint = MaterialTheme.colorScheme.onSurface,
                iconSize = 24.dp
            )
        }
        if (selected.status == RunStatus.FAILED) {
            Surface(
                onClick = { onSendToChat(selected) },
                color = AppColors.danger.copy(alpha = 0.12f),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(Modifier.padding(horizontal = 12.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(DsRoundedIcons.Send, null, tint = AppColors.danger, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.run_screen_failed_send_the_output_to_the_chat), fontSize = 12.sp, color = AppColors.danger)
                }
            }
        }

        // the Terminal screen's own terminal (font size, cursor, colors, the two key rows); Enter after the end closes the tab
        Box(Modifier.weight(1f).fillMaxWidth()) {
            key(selected.id, selected.startedAt) {
                ai.antigem.ui.components.LocalTerminalContent(
                    onClose = { RunManager.remove(selected.id) },
                    customSession = selected.session,
                    showFloatingPill = false,
                    showSessionHeader = false,
                    focusScreenMode = null,
                    showKeyboardOnOpen = false
                )
            }
        }
    }
}

@Composable
private fun StatusDot(status: RunStatus, modifier: Modifier = Modifier) {
    when (status) {
        RunStatus.RUNNING -> if (AntiGemDesign.reducedMotion) {
            Icon(DsRoundedIcons.Play, stringResource(R.string.run_screen_runs),
                tint = DsRoundedIcons.foreground(), modifier = modifier)
        } else {
            DsActivityIndicator(modifier, color = DsRoundedIcons.foreground())
        }
        RunStatus.SUCCEEDED -> Icon(DsRoundedIcons.Success, stringResource(R.string.browser_screen_done), tint = AppColors.success, modifier = modifier)
        RunStatus.FAILED -> Icon(DsRoundedIcons.Error, stringResource(R.string.agent_tool_call_card_failed), tint = AppColors.danger, modifier = modifier)
        RunStatus.STOPPED -> Icon(DsRoundedIcons.Stop, stringResource(R.string.run_screen_stopped), tint = AppColors.editorMuted, modifier = modifier)
    }
}

@Composable
private fun statusLine(run: RunEntry, isVisible: Boolean): String {
    var now by remember(run.id, run.startedAt) { mutableLongStateOf(System.currentTimeMillis()) }
    if (isVisible && run.status == RunStatus.RUNNING) {
        LaunchedEffect(run.id, run.startedAt) { while (true) { now = System.currentTimeMillis(); delay(1000) } }
    }
    val took = duration(((run.finishedAt ?: now) - run.startedAt).coerceAtLeast(0))
    val where = shortPath(run.folder)
    return when (run.status) {
        RunStatus.RUNNING -> "运行中 · $took · $where"
        RunStatus.SUCCEEDED -> "完成，用时 $took · 退出码 0 · $where"
        RunStatus.FAILED -> "失败，用时 $took" + (run.exitCode?.let { " · 退出码 $it" } ?: "") + " · $where"
        RunStatus.STOPPED -> "已停止，用时 $took · $where"
    }
}

@Composable
private fun statusColor(status: RunStatus): Color = when (status) {
    RunStatus.RUNNING -> DsRoundedIcons.foreground()
    RunStatus.SUCCEEDED -> AppColors.success
    RunStatus.FAILED -> AppColors.danger
    RunStatus.STOPPED -> AppColors.editorMuted
}

// ---------------------------------------------------------------- bubble

/** Shown while the panel is hidden: a spinner while something runs, then ✓ / ✗ until the result is looked at. */
@Composable
private fun RunBubble(runs: List<RunEntry>, seen: Set<String>) {
    val density = LocalDensity.current
    var offset by remember { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
    val running = runs.count { it.status == RunStatus.RUNNING }
    val latestUnseen = runs.lastOrNull { it.status != RunStatus.RUNNING && RunPanel.key(it) !in seen }
    val target = runs.lastOrNull { it.status == RunStatus.RUNNING } ?: latestUnseen ?: runs.lastOrNull()
    val failed = running == 0 && runs.any { it.status == RunStatus.FAILED && RunPanel.key(it) !in seen }
    val ring = when {
        running > 0 -> DsRoundedIcons.foreground()
        failed -> AppColors.danger
        else -> AppColors.success
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val sizePx = with(density) { 56.dp.toPx() }
        val maxX = (constraints.maxWidth - sizePx).coerceAtLeast(0f)
        val maxY = (constraints.maxHeight - sizePx).coerceAtLeast(0f)
        val startX = with(density) { 12.dp.toPx() }
        val startY = constraints.maxHeight * 0.62f
        Box(
            Modifier
                .offset { IntOffset((startX + offset.x).coerceIn(0f, maxX).roundToInt(), (startY + offset.y).coerceIn(0f, maxY).roundToInt()) }
                .size(56.dp)
                .pointerInput(Unit) {
                    detectDragGestures { change, drag -> change.consume(); offset += drag }
                }
        ) {
            Surface(
                onClick = { RunPanel.show(target?.id) },
                shape = CircleShape,
                color = dsGroupedCardColor(),
                border = BorderStroke(AntiGemDesign.borders.strong, ring.copy(alpha = 0.85f)),
                shadowElevation = 10.dp,
                modifier = Modifier.fillMaxSize()
            ) {
                Box(contentAlignment = Alignment.Center) {
                    when {
                        running > 0 -> {
                            if (!AntiGemDesign.reducedMotion) {
                                DsActivityIndicator(Modifier.size(36.dp), color = ring)
                            }
                            Icon(DsRoundedIcons.Play, stringResource(R.string.run_screen_runs), tint = ring, modifier = Modifier.size(22.dp))
                        }
                        failed -> Icon(DsRoundedIcons.Close, stringResource(R.string.run_screen_a_run_failed), tint = AppColors.danger, modifier = Modifier.size(26.dp))
                        else -> Icon(DsRoundedIcons.Check, stringResource(R.string.run_screen_runs_finished), tint = AppColors.success, modifier = Modifier.size(26.dp))
                    }
                }
            }
            if (running > 1) {
                Box(
                    Modifier.align(Alignment.TopEnd).size(20.dp).clip(CircleShape).background(MaterialTheme.colorScheme.onSurface),
                    contentAlignment = Alignment.Center
                ) { Text("$running", style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.surface) }
            }
        }
    }
}

// ---------------------------------------------------------------- helpers

private fun isIdeOnly(cfg: RunConfiguration): Boolean {
    val text = (cfg.command.orEmpty() + " " + cfg.cwd.orEmpty())
    return IDE_FILE_VARIABLE.containsMatchIn(text)
}

// Android's regex engine needs the closing brace escaped
private val IDE_FILE_VARIABLE = Regex("""\$\{file(Basename|BasenameNoExtension|Dirname|Ext)?\}""")

/** A command's folder: the project folder, a sub-folder of it, or an absolute / ~ path. */
private fun resolveCwd(cwd: String?, folder: String): String {
    val c = cwd?.trim().orEmpty()
    if (c.isBlank()) return folder
    val resolved = RunConfigManager.resolveVariables(c, null, folder)
    return when {
        resolved.startsWith("/") || resolved.startsWith("~") -> resolved
        folder.isBlank() -> resolved
        else -> folder.trimEnd('/') + "/" + resolved.removePrefix("./")
    }
}

private fun shellQuote(s: String) = "'" + s.replace("'", "'\\''") + "'"

private fun shortPath(path: String): String =
    path.replace(Regex("^/data/(data|user/0)/[^/]+/files/home"), "~")

private fun duration(ms: Long): String {
    val s = ms / 1000
    return when {
        s < 60 -> "${s} 秒"
        s < 3600 -> "${s / 60} 分 ${s % 60} 秒"
        else -> "${s / 3600} 小时 ${(s % 3600) / 60} 分"
    }
}

/** What "Send to chat" puts in the message box: what ran, where, how it ended, and the end of its output. */
private fun chatText(run: RunEntry, output: String): String {
    val how = when (run.status) {
        RunStatus.FAILED -> "failed" + (run.exitCode?.let { " (exit code $it)" } ?: "")
        RunStatus.SUCCEEDED -> "finished (exit code 0)"
        RunStatus.STOPPED -> "was stopped"
        RunStatus.RUNNING -> "is still running"
    }
    val fence = if (output.contains("```")) "````" else "```"
    return buildString {
        append("The command \"${run.name}\" $how in ${shortPath(run.folder).ifBlank { "the home folder" }}.\n\n")
        append(fence).append("text\n")
        append("$ ").append(run.command.trim()).append("\n")
        // the run's own "▶ command" header line repeats the line above
        append(output.trim().lines().dropWhile { it.trimStart().startsWith("▶ ") }.joinToString("\n").trim())
        append("\n").append(fence).append("\n")
    }
}
