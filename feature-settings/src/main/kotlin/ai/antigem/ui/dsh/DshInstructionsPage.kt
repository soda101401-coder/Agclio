package ai.antigem.ui.dsh

import ai.antigem.domain.model.AgentKind
import ai.antigem.ui.settings.NativeInstructionsSection
import androidx.compose.runtime.Composable

/**
 * DSH's own instruction files. DSH owns them natively — the App only surfaces them here,
 * and the shared section hides itself for engines without native instructions.
 */
@Composable
fun DshInstructionsPage(workspace: String?) {
    NativeInstructionsSection(agent = AgentKind.DSH, workspace = workspace)
}
