package com.agclio.ui.settings

import com.agclio.ui.designsystem.DsSectionFooter
import com.agclio.core.resources.R
import com.agclio.data.agent.agy.AgyNativeConfigKind
import com.agclio.data.agent.agy.AgyNativeConfigManager
import com.agclio.data.agent.agy.AgyNativeConfigTarget
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsBottomSheet
import com.agclio.ui.designsystem.DsSheetScrollColumn
import com.agclio.ui.designsystem.DsSheetHeader
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsSettingsGroup
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsStatusPill
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.designsystem.dsGroupedCanvasColor
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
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
 * and the chat history drawer. Uses [DsBottomSheet]
 * and scans workspace config status asynchronously so users can see which instruction files
 * are already configured before opening the editor.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProjectContextSheet(
    workspace: String,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val manager = remember(context) { AgyNativeConfigManager(context) }
    var editing by remember(workspace) { mutableStateOf<Pair<String, AgyNativeConfigTarget>?>(null) }
    var refreshKey by remember { mutableIntStateOf(0) }
    var statuses by remember(workspace) { mutableStateOf<Map<AgyNativeConfigKind, ProjectFileStatus>>(emptyMap()) }
    var pathCopied by remember(workspace) { mutableStateOf(false) }

    // 各引擎全局原生指令在各自设置页维护；
    // 项目级指令统一放在工作区 AGENTS.md，对所有引擎生效（Claude 由 Agclio 自动桥接）。
    val sharedFiles = remember {
        listOf(
            ProjectInstructionEntry("AGENTS.md", "所有引擎通用 · Codex / AGY / Claude / OpenCode / DSH", AgyNativeConfigKind.AGENTS_MD),
        )
    }

    LaunchedEffect(workspace, refreshKey) {
        val allEntries = sharedFiles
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

    if (editing == null) DsBottomSheet(
        onDismiss = onDismiss,
        skipPartiallyExpanded = true
    ) {
        Column(
            modifier = Modifier.fillMaxWidth()
                .padding(horizontal = SettingsDesign.PageGutter)
                .padding(bottom = SettingsDesign.PageGutter),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
        ) {
            DsSheetHeader(title = titleText)
            DsSheetScrollColumn(
                modifier = Modifier.weight(1f, fill = false),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
            ) {
                DsSettingsGroup(1, dividerStartIndent = 54.dp) {
                    DsSettingsRow(
                        title = cleanWorkspace,
                        subtitle = copiedLabel.takeIf { pathCopied },
                        icon = DsRoundedIcons.FolderOpen,
                        trailing = {
                            Icon(
                                imageVector = if (pathCopied) DsRoundedIcons.Check else DsRoundedIcons.Copy,
                                contentDescription = copyPathDesc,
                                modifier = Modifier.size(AgclioDesign.iconSizes.md),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        },
                        onClick = {
                            clipboard.setText(AnnotatedString(cleanWorkspace))
                            pathCopied = true
                        }
                    )
                }
                if (com.agclio.data.preferences.AuthPreferences.isRemoteEndpoint()) {
                    // Workspaces on the remote host cannot be edited by the local app.
                    DsSectionFooter("当前连接远端环境，工作区指令文件在远端，App 暂不支持编辑。")
                } else {
                    DsSectionHeader(title = "工作区共享指令")
                    DsSettingsGroup(sharedFiles.size, dividerStartIndent = 54.dp) { index ->
                        val item = sharedFiles[index]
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
                    DsSectionFooter("各引擎自己的指令文件请在对应引擎的设置中编辑")
                }
            }
        }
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
