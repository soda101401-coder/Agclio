package ai.antigem.ui.opencode

import ai.antigem.core.resources.R
import ai.antigem.data.agent.opencode.OpenCodePreferences
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource

@Composable
fun openCodeModeLabel(mode: String): String = when (mode) {
    OpenCodePreferences.MODE_AUTO -> stringResource(R.string.agent_permission_allow_all)
    OpenCodePreferences.MODE_DEFAULT -> stringResource(R.string.agent_permission_opencode_rules)
    else -> stringResource(R.string.agent_permission_ask_first)
}

@Composable
fun openCodeModeDescription(mode: String): String = when (mode) {
    OpenCodePreferences.MODE_AUTO -> stringResource(R.string.agent_permission_commands_edits_and_web_access_run_without_asking)
    OpenCodePreferences.MODE_DEFAULT -> stringResource(R.string.agent_permission_opencode_s_own_rules_from_its_config_by_default_most_tools)
    else -> stringResource(R.string.agent_permission_ask_before_commands_file_changes_and_web_access_reading_th)
}
