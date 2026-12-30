package com.agclio.ui.codex

import android.content.res.Resources
import com.agclio.core.resources.R
import androidx.compose.ui.platform.LocalResources
import com.agclio.data.agent.codex.CodexPreferences
import com.agclio.ui.components.AgentControlText
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource

private fun normalizeProfileKey(profileId: String): String =
    profileId.trim().trimStart(':').lowercase()

fun Resources.codexNativeProfileLabel(profileId: String): String =
    AgentControlText.permissionProfileRes(profileId)?.let { getString(it) }
        ?: profileId.trim().trimStart(':').ifBlank { getString(R.string.codex_preset_default) }

fun Resources.codexNativeProfileDescription(profileId: String, rawDescription: String? = null): String =
    when (normalizeProfileKey(profileId)) {
        "read-only", "readonly" -> getString(R.string.codex_preset_read_help)
        "workspace", "workspace-write", "auto", "default" -> getString(R.string.codex_preset_workspace_help)
        "danger-full-access", "full-access", "full", "unrestricted" -> getString(R.string.codex_preset_full_help)
        "ask", "on-request", "untrusted" -> getString(R.string.codex_preset_ask_help)
        else -> rawDescription?.takeIf { it.isNotBlank() } ?: getString(R.string.codex_preset_custom)
    }

fun Resources.codexApprovalPolicyLabel(policy: String): String =
    AgentControlText.approvalPolicyRes(policy)?.let { getString(it) } ?: policy

fun Resources.codexSandboxTypeLabel(sandbox: String): String =
    AgentControlText.sandboxTypeRes(sandbox)?.let { getString(it) } ?: sandbox

@Composable
fun codexModeLabel(mode: String): String = when (mode) {
    CodexPreferences.MODE_READ_ONLY -> stringResource(R.string.agent_permission_read_only)
    CodexPreferences.MODE_ASK -> stringResource(R.string.agent_permission_ask_first)
    CodexPreferences.MODE_FULL -> stringResource(R.string.agent_permission_full_access)
    else -> CodexPreferences.nativeProfileId(mode)?.let { LocalResources.current.codexNativeProfileLabel(it) }
        ?: stringResource(R.string.adb_connect_screen_auto)
}

@Composable
fun codexModeDescription(mode: String): String = when (mode) {
    CodexPreferences.MODE_READ_ONLY -> stringResource(R.string.agent_permission_reads_the_project_asks_before_changing_files_or_running_an)
    CodexPreferences.MODE_ASK -> stringResource(R.string.agent_permission_edits_files_in_the_project_asks_before_running_commands_ex)
    CodexPreferences.MODE_FULL -> stringResource(R.string.agent_permission_no_sandbox_and_no_questions_codex_can_change_anything_and)
    else -> CodexPreferences.nativeProfileId(mode)?.let { LocalResources.current.codexNativeProfileDescription(it) }
        ?: stringResource(R.string.agent_permission_codex_s_default_edits_and_runs_commands_inside_the_project)
}
