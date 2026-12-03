package ai.antigem.ui.codex

import ai.antigem.core.resources.R
import ai.antigem.data.agent.codex.CodexPreferences
import ai.antigem.theme.AppColors
import ai.antigem.ui.designsystem.DsRoundedIcons
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource

@Composable
fun codexModeLabel(mode: String): String = when (mode) {
    CodexPreferences.MODE_READ_ONLY -> stringResource(R.string.agent_permission_read_only)
    CodexPreferences.MODE_ASK -> stringResource(R.string.agent_permission_ask_first)
    CodexPreferences.MODE_FULL -> stringResource(R.string.agent_permission_full_access)
    else -> CodexPreferences.nativeProfileId(mode) ?: stringResource(R.string.adb_connect_screen_auto)
}

@Composable
fun codexModeDescription(mode: String): String = when (mode) {
    CodexPreferences.MODE_READ_ONLY -> stringResource(R.string.agent_permission_reads_the_project_asks_before_changing_files_or_running_an)
    CodexPreferences.MODE_ASK -> stringResource(R.string.agent_permission_edits_files_in_the_project_asks_before_running_commands_ex)
    CodexPreferences.MODE_FULL -> stringResource(R.string.agent_permission_no_sandbox_and_no_questions_codex_can_change_anything_and)
    else -> if (CodexPreferences.nativeProfileId(mode) != null) "由 Codex 原生权限配置决定"
        else stringResource(R.string.agent_permission_codex_s_default_edits_and_runs_commands_inside_the_project)
}

@Composable
fun codexModeColor(mode: String): androidx.compose.ui.graphics.Color = when (mode) {
    CodexPreferences.MODE_FULL -> ai.antigem.theme.AppColors.warning
    CodexPreferences.MODE_READ_ONLY -> ai.antigem.theme.AppColors.accentTeal
    else -> AppColors.primary
}

fun codexModeIcon(mode: String): ImageVector = when (mode) {
    CodexPreferences.MODE_READ_ONLY -> DsRoundedIcons.Lock
    CodexPreferences.MODE_ASK -> DsRoundedIcons.Hand
    CodexPreferences.MODE_FULL -> DsRoundedIcons.Warning
    else -> DsRoundedIcons.Security
}
