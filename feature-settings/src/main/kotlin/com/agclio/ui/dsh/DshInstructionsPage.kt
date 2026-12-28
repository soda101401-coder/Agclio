package com.agclio.ui.dsh

import com.agclio.domain.model.AgentKind
import com.agclio.ui.settings.NativeInstructionsSection
import com.agclio.ui.settings.SettingsPageBody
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
