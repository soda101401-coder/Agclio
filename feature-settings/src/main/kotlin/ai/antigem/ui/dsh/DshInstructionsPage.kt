package ai.antigem.ui.dsh

import ai.antigem.data.agent.agy.AgyNativeConfigKind
import ai.antigem.data.agent.agy.AgyNativeConfigManager
import ai.antigem.data.agent.agy.AgyNativeConfigTarget
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.settings.NativeContextFileEditor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext

private data class DshInstructionFile(
    val label: String,
    val path: String,
    val target: AgyNativeConfigTarget,
)

private data class DshInstructionStatus(val exists: Boolean, val lineCount: Int)

/**
 * DSH's own instruction files belong to DSH: they are listed, inspected and edited here and
 * nowhere else. Files stay native — DSH reads them at session start, the App only surfaces them.
 */
@Composable
fun DshInstructionsPage(workspace: String?) {
    val context = LocalContext.current
    val manager = remember(context) { AgyNativeConfigManager(context) }
    val project = remember(workspace) {
        workspace?.removePrefix("file://")?.trimEnd('/')?.takeIf { it.isNotBlank() }
    }
    var editing by remember { mutableStateOf<DshInstructionFile?>(null) }
    var refreshKey by remember { mutableIntStateOf(0) }
    var statuses by remember { mutableStateOf<Map<String, DshInstructionStatus>>(emptyMap()) }

    val globalFiles = remember {
        listOf(
            DshInstructionFile(
                "~/.dsh/AGENTS.md",
                "DSH 全局指令",
                AgyNativeConfigTarget(AgyNativeConfigKind.DSH_HOME_AGENTS),
            ),
            DshInstructionFile(
                "~/.agents/AGENTS.md",
                "共享 Agent 全局指令",
                AgyNativeConfigTarget(AgyNativeConfigKind.DSH_SHARED_AGENTS),
            ),
        )
    }
    val projectFiles = remember(project) {
        if (project == null) emptyList() else listOf(
            DshInstructionFile(
                "AGENTS.md",
                project,
                AgyNativeConfigTarget(AgyNativeConfigKind.AGENTS_MD, workspace = project),
            ),
        )
    }

    LaunchedEffect(project, refreshKey) {
        val scanned = buildMap {
            for (file in globalFiles + projectFiles) {
                val snap = runCatching { manager.inspect(file.target) }.getOrNull() ?: continue
                val trimmed = snap.text.trim()
                put(
                    file.label + file.path,
                    DshInstructionStatus(
                        exists = snap.exists && trimmed.isNotEmpty(),
                        lineCount = if (snap.exists && trimmed.isNotEmpty()) trimmed.lines().size else 0,
                    ),
                )
            }
        }
        statuses = scanned
    }

    DsSectionHeader(
        title = "全局指令",
        subtitle = "DSH 启动时读取，属于 DSH 自己，其他引擎读不到",
    )
    DsSettingsGroup(globalFiles.size) { index ->
        InstructionRow(globalFiles[index], statuses, onOpen = { editing = it })
    }

    DsSectionHeader(
        title = "项目指令",
        subtitle = if (project == null) "当前没有打开的工作区" else "仅对当前工作区生效",
    )
    if (project != null) {
        DsSettingsGroup(projectFiles.size) { index ->
            InstructionRow(projectFiles[index], statuses, onOpen = { editing = it })
        }
    }

    editing?.let { file ->
        NativeContextFileEditor(
            label = file.label,
            target = file.target,
            onDismiss = {
                editing = null
                refreshKey++
            },
        )
    }
}

@Composable
private fun InstructionRow(
    file: DshInstructionFile,
    statuses: Map<String, DshInstructionStatus>,
    onOpen: (DshInstructionFile) -> Unit,
) {
    val status = statuses[file.label + file.path]
    DsSettingsRow(
        title = file.label,
        subtitle = file.path,
        icon = DsRoundedIcons.File,
        trailing = status?.let { st ->
            {
                DsStatusPill(
                    label = if (st.exists) "${st.lineCount} 行" else "未创建",
                    tone = if (st.exists) DsStatusTone.SUCCESS else DsStatusTone.NEUTRAL,
                )
            }
        },
        showChevron = true,
        onClick = { onOpen(file) },
    )
}
