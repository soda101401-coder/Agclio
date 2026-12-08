package ai.antigem.ui.settings

import ai.antigem.data.agent.agy.AgyNativeConfigKind
import ai.antigem.data.agent.agy.AgyNativeConfigTarget
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow

/**
 * Standalone project-scoped instruction editor sheet, separated from GlobalContextScreen.
 * Lists only the primary instruction file for each CLI in the selected workspace.
 */
@Composable
fun ProjectContextSheet(
    workspace: String,
    onDismiss: () -> Unit,
) {
    var editing by remember { mutableStateOf<Pair<String, AgyNativeConfigTarget>?>(null) }
    val projectFiles = remember(workspace) {
        listOf(
            Triple("AGENTS.md", "Codex / AGY / OpenCode", AgyNativeConfigKind.AGENTS_MD),
            Triple("CLAUDE.md", "Claude", AgyNativeConfigKind.CLAUDE_PROJECT_MD),
            Triple("GEMINI.md", "AGY", AgyNativeConfigKind.GEMINI_MD),
        )
    }

    DsBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = AntiGemDesign.spacing.screenHorizontal)
                .padding(bottom = AntiGemDesign.spacing.xl),
            verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.md)
        ) {
            Text(
                text = "项目指令",
                style = AntiGemDesign.typography.pageTitle,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = workspace,
                style = AntiGemDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            DsSettingsGroup(projectFiles.size) { index ->
                val (fileName, agents, kind) = projectFiles[index]
                DsSettingsRow(
                    title = fileName,
                    subtitle = agents,
                    icon = DsRoundedIcons.File,
                    showChevron = true,
                    onClick = { editing = fileName to AgyNativeConfigTarget(kind, workspace = workspace) }
                )
            }
        }
    }

    editing?.let { (label, target) ->
        NativeContextFileEditor(label = label, target = target, onDismiss = { editing = null })
    }
}
