package ai.antigem.ui.run

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.core.resources.R
import ai.antigem.data.ide.RunConfiguration
import ai.antigem.data.run.RunTemplate
import ai.antigem.data.run.RunTemplateGroup
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIcon
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsIconKind
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsPrimaryPillButton
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSegmentedContent
import ai.antigem.ui.designsystem.DsSheetHeader
import ai.antigem.ui.designsystem.DsSheetScrollColumn
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.dsGroupedCanvasColor
import ai.antigem.ui.designsystem.dsSheetHeightCap
import ai.antigem.ui.designsystem.dsSoftSelectedFill

internal enum class CommandFilter(val label: String) { PROJECT("项目"), GLOBAL("全局"), SUGGESTED("建议") }

// ---------------------------------------------------------------- commands

@Composable
internal fun CommandsView(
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

    Column(Modifier.fillMaxSize().navigationBarsPadding().displayCutoutPadding().imePadding()) {
        FolderRow(folder, activeProjectPath, ideProjects, recent, onPickFolder, onBrowse)

        DsAdaptiveSlidingSelector(
            options = CommandFilter.entries.map { f ->
                val count = when (f) {
                    CommandFilter.PROJECT -> usableProject.size
                    CommandFilter.GLOBAL -> globalConfigs.size
                    CommandFilter.SUGGESTED -> suggestedCount
                }
                DsSegmentOption(value = f, label = "${f.label} ($count)")
            },
            selected = filter,
            onSelect = onFilter,
            style = DsSlidingSelectorStyle.HighContrast,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AgclioDesign.spacing.screenHorizontal, vertical = 6.dp)
        )

        DsExpandableContent(expanded = cannotRun) {
            Box(Modifier.padding(horizontal = AgclioDesign.spacing.screenHorizontal)) {
                Banner("这台电脑不允许手机执行命令。请在电脑上开启（shell 访问），或切换到手机。", AppColors.current.warning)
            }
        }

        DsExpandableContent(expanded = loading) {
            Box(Modifier.fillMaxWidth().padding(horizontal = AgclioDesign.spacing.screenHorizontal, vertical = 12.dp), contentAlignment = Alignment.Center) {
                DsLoadingRow(label = "正在加载命令…")
            }
        }

        DsSegmentedContent(
            selected = filter,
            indexOf = { it.ordinal },
            modifier = Modifier.weight(1f).fillMaxWidth(),
            label = "run_commands_filter"
        ) { activeFilter ->
            LazyColumn(
                Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = AgclioDesign.spacing.screenHorizontal, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.listItemGap)
            ) {
                when (activeFilter) {
                    CommandFilter.PROJECT -> {
                    if (folder.isBlank()) {
                        item { EmptyHint("先在上面选一个文件夹：它的命令保存在该文件夹的 .agclio/run.json 里。") }
                    } else {
                        if (projectFileBroken) item { Banner("这个文件夹里的 .agclio/run.json 不是有效的 JSON。修好它（或删掉）才能看到其中的命令。", AppColors.current.danger) }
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
                            item { Text(stringResource(R.string.run_screen_ide_only_command_s_hidden_they_use, hiddenIdeOnly.toString()), fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(4.dp)) }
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
                                Banner("这些需要 Android 构建工具：请先在 设置 → Android 开发 里配好。", AppColors.current.warning)
                            }
                        }
                        itemsIndexed(group.templates, key = { i, t -> "s:" + group.kind + ":$i" }) { _, t ->
                            TemplateRow(t, onRun = { onRunTemplate(t) }, onAdd = if (folder.isNotBlank() && !loading && !projectFileBroken) ({ onAddTemplate(t) }) else null)
                        }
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
                .padding(horizontal = AgclioDesign.spacing.screenHorizontal, vertical = 10.dp),
            horizontalArrangement = Arrangement.End
        ) {
            DsPrimaryPillButton(
                text = stringResource(R.string.run_screen_new_command),
                leadingIcon = DsRoundedIcons.Add,
                enabled = filter == CommandFilter.GLOBAL || folder.isBlank() || (!loading && !projectFileBroken),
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
    Box(Modifier.padding(start = AgclioDesign.spacing.screenHorizontal, end = AgclioDesign.spacing.screenHorizontal, top = 12.dp, bottom = 4.dp)) {
        DsGroupedCard(
            modifier = Modifier
                .clip(RoundedCornerShape(AgclioDesign.radii.cardGroup))
                .clickable { menu = true }
        ) {
            Row(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(36.dp)
                        .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                        .background(dsSoftSelectedFill()),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(DsRoundedIcons.FolderOpen, null, tint = MaterialTheme.colorScheme.onSurface, modifier = Modifier.size(19.dp))
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        if (folder.isBlank()) stringResource(R.string.run_screen_choose_a_folder) else folder.substringAfterLast('/').ifBlank { folder },
                        style = AgclioDesign.typography.rowTitle,
                        color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis
                    )
                    if (folder.isNotBlank()) {
                        Text(shortPath(folder), fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis, fontFamily = FontFamily.Monospace)
                    }
                }
                Icon(DsRoundedIcons.Down, stringResource(R.string.run_screen_change_folder), tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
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
    DsGroupedCard(
        modifier = Modifier
            .clip(RoundedCornerShape(AgclioDesign.radii.cardGroup))
            .combinedClickable(onClick = onRun, onLongClick = { menu = true })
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
                Text(name, style = AgclioDesign.typography.rowTitle, color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
    DsGroupedCard(
        modifier = Modifier
            .clip(RoundedCornerShape(AgclioDesign.radii.cardGroup))
            .clickable(onClick = onRun)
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
                Text(t.name, style = AgclioDesign.typography.rowTitle, color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
        AppColors.current.danger -> DsStatusTone.DANGER
        AppColors.current.warning -> DsStatusTone.WARNING
        AppColors.current.success -> DsStatusTone.SUCCESS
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

internal data class CommandEdit(
    val config: RunConfiguration? = null,
    /** Name before editing (null = a new command). */
    val originalName: String? = null,
    val global: Boolean = false,
    val wasGlobal: Boolean = false
)

@Composable
internal fun CommandEditorDialog(
    edit: CommandEdit,
    canSaveToProject: Boolean,
    onDismiss: () -> Unit,
    onSave: (RunConfiguration, Boolean) -> Unit
) {
    var name by remember { mutableStateOf(edit.config?.name.orEmpty()) }
    var command by remember { mutableStateOf(edit.config?.command.orEmpty()) }
    var cwd by remember { mutableStateOf(edit.config?.cwd?.takeIf { it != "\${workspaceFolder}" }.orEmpty()) }
    var global by remember { mutableStateOf(edit.global || !canSaveToProject) }
    val canSave = name.isNotBlank() && command.isNotBlank() &&
        (global || canSaveToProject) && (edit.originalName == null || edit.wasGlobal || canSaveToProject)

    DsBottomSheet(
        onDismiss = onDismiss,
        skipPartiallyExpanded = true,
        imePadding = true
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .dsSheetHeightCap(0.85f)
        ) {
            DsSheetHeader(
                title = if (edit.originalName == null) stringResource(R.string.run_screen_new_command) else stringResource(R.string.run_screen_edit_command),
                modifier = Modifier.padding(horizontal = AgclioDesign.spacing.lg)
            )
            DsSheetScrollColumn(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .fillMaxWidth(),
                contentPadding = PaddingValues(
                    horizontal = AgclioDesign.spacing.lg,
                    vertical = AgclioDesign.spacing.sm
                ),
                verticalArrangement = Arrangement.spacedBy(10.dp)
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
                Text(stringResource(R.string.run_screen_save_to), style = AgclioDesign.typography.sectionTitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                DsAdaptiveSlidingSelector(
                    options = listOf(
                        DsSegmentOption(value = false, label = "本项目", enabled = canSaveToProject),
                        DsSegmentOption(value = true, label = "全局（任何文件夹）")
                    ),
                    selected = global,
                    onSelect = { if (it || canSaveToProject) global = it },
                    style = DsSlidingSelectorStyle.HighContrast,
                    modifier = Modifier.fillMaxWidth()
                )
                DsMorphingContent(
                    targetState = global,
                    modifier = Modifier.fillMaxWidth(),
                    label = "command_editor_scope_hint"
                ) { isGlobal ->
                    Text(
                        if (isGlobal) stringResource(R.string.run_screen_kept_in_the_app_s_home_agclio)
                        else stringResource(R.string.run_screen_saved_in_the_project_s_agclio_run),
                        fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            DsActionPair(
                secondaryLabel = stringResource(R.string.accounts_ui_cancel),
                primaryLabel = stringResource(R.string.claude_providers_page_save),
                onSecondary = onDismiss,
                onPrimary = {
                    val base = edit.config ?: RunConfiguration(name = name.trim())
                    onSave(base.copy(name = name.trim(), type = "terminal", command = command.trim(), cwd = cwd.trim().ifBlank { null }), global)
                },
                primaryEnabled = canSave,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AgclioDesign.spacing.lg)
                    .padding(top = AgclioDesign.spacing.sm, bottom = AgclioDesign.spacing.lg)
            )
        }
    }
}

private fun isIdeOnly(cfg: RunConfiguration): Boolean {
    val text = (cfg.command.orEmpty() + " " + cfg.cwd.orEmpty())
    return IDE_FILE_VARIABLE.containsMatchIn(text)
}

// Android's regex engine needs the closing brace escaped
private val IDE_FILE_VARIABLE = Regex("""\$\{file(Basename|BasenameNoExtension|Dirname|Ext)?\}""")
