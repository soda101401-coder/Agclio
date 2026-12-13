package ai.antigem.ui.dsh

import ai.antigem.domain.model.AgentKind
import ai.antigem.ui.settings.NativeInstructionsSection
import ai.antigem.ui.settings.SettingsPageBody
import androidx.compose.runtime.Composable

/**
 * DSH's own instruction files. DSH owns them natively — the App only surfaces them here,
 * and the shared section hides itself for engines without native instructions.
 */
@Composable
fun DshInstructionsPage(workspace: String?) {
    SettingsPageBody {
        NativeInstructionsSection(agent = AgentKind.DSH, workspace = workspace)
    }
}
