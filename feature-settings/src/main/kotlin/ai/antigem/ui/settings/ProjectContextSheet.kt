package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.agent.agy.AgyNativeConfigKind
import ai.antigem.data.agent.agy.AgyNativeConfigManager
import ai.antigem.data.agent.agy.AgyNativeConfigTarget
import ai.antigem.data.context.GlobalContext
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsContentDialog
import ai.antigem.ui.designsystem.DsDisclosureHeader
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.dsGroupedCanvasColor
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.io.File
import kotlinx.coroutines.delay

private data class ProjectInstructionEntry(
    val fileName: String,
    val agents: String,
    val kind: AgyNativeConfigKind,
)

private data class ProjectFileStatus(
    val exists: Boolean,
    val lineCount: Int,
)

/**
 * Standalone project-scoped instruction card dialog, shared by the workspace picker
 * and the chat history drawer. Uses [DsContentDialog] (floating card + M07 modal card motion)
 * and scans workspace config status asynchronously so users can see which instruction files
 * are already configured before opening the editor.
 */
@Composable
fun ProjectContextSheet(
    workspace: String,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val manager = remember(context) { AgyNativeConfigManager(context) }
    var editing by remember { mutableStateOf<Pair<String, AgyNativeConfigTarget>?>(null) }
    val allEntries by GlobalContext.entries.collectAsState()
    val projectEntries = remember(allEntries, workspace) {
        val norm = GlobalContext.normalizeWorkspace(workspace)
        allEntries.filter { norm != null && GlobalContext.normalizeWorkspace(it.workspaceUri) == norm }
    }
    var editingProjectEntry by remember { mutableStateOf<GlobalContext.Entry?>(null) }
    var refreshKey by remember { mutableIntStateOf(0) }
    var statuses by remember(workspace) { mutableStateOf<Map<AgyNativeConfigKind, ProjectFileStatus>>(emptyMap()) }
    var showMoreConfigs by remember(workspace) { mutableStateOf(false) }
    var pathCopied by remember(workspace) { mutableStateOf(false) }

    val primaryFiles = remember(workspace) {
        listOf(
            ProjectInstructionEntry("AGENTS.md", "Codex / AGY / OpenCode", AgyNativeConfigKind.AGENTS_MD),
            ProjectInstructionEntry("CLAUDE.md", "Claude", AgyNativeConfigKind.CLAUDE_PROJECT_MD),
            ProjectInstructionEntry("GEMINI.md", "AGY", AgyNativeConfigKind.GEMINI_MD),
        )
    }
    val extraFiles = remember(workspace) {
        listOf(
            ProjectInstructionEntry("AGENTS.override.md", "Codex", AgyNativeConfigKind.CODEX_PROJECT_OVERRIDE),
            ProjectInstructionEntry(".claude/CLAUDE.md", "Claude", AgyNativeConfigKind.CLAUDE_PROJECT_DIR_MD),
            ProjectInstructionEntry("opencode.json", "OpenCode", AgyNativeConfigKind.OPENCODE_PROJECT_JSON),
            ProjectInstructionEntry("opencode.jsonc", "OpenCode", AgyNativeConfigKind.OPENCODE_PROJECT_JSONC),
        )
    }

    LaunchedEffect(workspace, refreshKey) {
        val allEntries = primaryFiles + extraFiles
        val scanned = buildMap {
            for (entry in allEntries) {
                val snap = runCatching {
                    manager.inspect(AgyNativeConfigTarget(entry.kind, workspace = workspace))
                }.getOrNull()
                if (snap != null) {
                    val trimmed = snap.text.trim()
                    val lines = if (snap.exists && trimmed.isNotEmpty()) trimmed.lines().size else 0
                    put(entry.kind, ProjectFileStatus(exists = snap.exists && trimmed.isNotEmpty(), lineCount = lines))
                }
            }
        }
        statuses = scanned
        if (extraFiles.any { scanned[it.kind]?.exists == true }) {
            showMoreConfigs = true
        }
    }

    LaunchedEffect(pathCopied) {
        if (pathCopied) {
            delay(1500)
            pathCopied = false
        }
    }

    val cleanWorkspace = workspace.trimEnd('/')
    val projectName = remember(cleanWorkspace) {
        File(cleanWorkspace).name.ifBlank { cleanWorkspace }
    }
    val titleText = "$projectName · ${stringResource(R.string.project_context_title)}"
    val notCreatedLabel = stringResource(R.string.project_context_not_created)
    val copiedLabel = stringResource(R.string.project_context_path_copied)
    val copyPathDesc = stringResource(R.string.project_context_copy_path)
    val moreConfigsTitle = stringResource(R.string.project_context_more_configs)
    val insetSurfaceColor = dsGroupedCanvasColor()

    DsContentDialog(
        onDismiss = onDismiss,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(AntiGemDesign.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.md)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)
            ) {
                Text(
                    text = titleText,
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                DsIconButton(
                    icon = DsRoundedIcons.Close,
                    label = stringResource(R.string.accounts_ui_close),
                    onClick = onDismiss,
                    modifier = Modifier.size(36.dp),
                    iconSize = DsRoundedIcons.popoverSize
                )
            }
            Surface(
                shape = RoundedCornerShape(AntiGemDesign.radii.sm),
                color = insetSurfaceColor,
                modifier = Modifier
                    .clip(RoundedCornerShape(AntiGemDesign.radii.sm))
                    .clickable {
                        clipboard.setText(AnnotatedString(cleanWorkspace))
                        pathCopied = true
                    }
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = if (pathCopied) copiedLabel else cleanWorkspace,
                        style = AntiGemDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    Icon(
                        imageVector = if (pathCopied) DsRoundedIcons.Check else DsRoundedIcons.Copy,
                        contentDescription = copyPathDesc,
                        modifier = Modifier.size(14.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                DsSectionHeader(
                    title = "项目上下文（最高优先级）",
                    subtitle = "覆盖全局与模型上下文，对所有 Agent 均生效",
                    modifier = Modifier.weight(1f)
                )
                DsButton(
                    text = stringResource(R.string.browser_screen_add),
                    onClick = {
                        editingProjectEntry = GlobalContext.Entry(
                            title = "",
                            text = "",
                            workspaceUri = GlobalContext.normalizeWorkspace(workspace)
                        )
                    },
                    kind = DsButtonKind.TEXT,
                    leadingIcon = DsRoundedIcons.Add
                )
            }
            if (projectEntries.isNotEmpty()) {
                DsSettingsGroup(projectEntries.size, containerColor = insetSurfaceColor) { index ->
                    val entry = projectEntries[index]
                    DsSettingsRow(
                        title = entry.title.ifBlank { stringResource(R.string.agclio_chat_untitled) },
                        subtitle = if (entry.everyMessage) stringResource(R.string.agclio_chat_every_message)
                            else stringResource(R.string.agclio_chat_first_message),
                        icon = DsRoundedIcons.Context,
                        trailing = {
                            DsSwitch(
                                checked = entry.enabled,
                                onCheckedChange = { GlobalContext.upsert(entry.copy(enabled = it)) }
                            )
                        },
                        showChevron = true,
                        onClick = { editingProjectEntry = entry }
                    )
                }
            }
            DsSectionHeader(title = "工作区原生指令文件")
            DsSettingsGroup(primaryFiles.size, containerColor = insetSurfaceColor) { index ->
                val item = primaryFiles[index]
                val status = statuses[item.kind]
                DsSettingsRow(
                    title = item.fileName,
                    subtitle = item.agents,
                    icon = DsRoundedIcons.File,
                    trailing = status?.let { st ->
                        {
                            DsStatusPill(
                                label = if (st.exists) {
                                    stringResource(R.string.project_context_configured_lines, st.lineCount)
                                } else {
                                    notCreatedLabel
                                },
                                tone = if (st.exists) DsStatusTone.SUCCESS else DsStatusTone.NEUTRAL
                            )
                        }
                    },
                    showChevron = true,
                    onClick = { editing = item.fileName to AgyNativeConfigTarget(item.kind, workspace = workspace) }
                )
            }
            DsDisclosureHeader(
                title = moreConfigsTitle,
                expanded = showMoreConfigs,
                onToggle = { showMoreConfigs = !showMoreConfigs },
                compact = true
            )
            DsExpandableContent(expanded = showMoreConfigs) {
                DsSettingsGroup(extraFiles.size, containerColor = insetSurfaceColor) { index ->
                    val item = extraFiles[index]
                    val status = statuses[item.kind]
                    DsSettingsRow(
                        title = item.fileName,
                        subtitle = item.agents,
                        icon = DsRoundedIcons.File,
                        trailing = status?.let { st ->
                            {
                                DsStatusPill(
                                    label = if (st.exists) {
                                        stringResource(R.string.project_context_configured_lines, st.lineCount)
                                    } else {
                                        notCreatedLabel
                                    },
                                    tone = if (st.exists) DsStatusTone.SUCCESS else DsStatusTone.NEUTRAL
                                )
                            }
                        },
                        showChevron = true,
                        onClick = { editing = item.fileName to AgyNativeConfigTarget(item.kind, workspace = workspace) }
                    )
                }
            }
        }
    }

    editingProjectEntry?.let { entry ->
        EntryEditor(
            entry = entry,
            isNew = projectEntries.none { it.id == entry.id },
            onSave = { GlobalContext.upsert(it); editingProjectEntry = null },
            onDelete = { GlobalContext.delete(entry.id); editingProjectEntry = null },
            onDismiss = { editingProjectEntry = null }
        )
    }

    editing?.let { (label, target) ->
        NativeContextFileEditor(
            label = label,
            target = target,
            onDismiss = {
                editing = null
                refreshKey++
            }
        )
    }
}
