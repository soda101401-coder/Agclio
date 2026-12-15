package ai.antigem.ui.codex

import android.content.res.Resources
import ai.antigem.core.resources.R
import androidx.compose.ui.platform.LocalResources
import ai.antigem.data.agent.codex.CodexPreferences
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource

private fun normalizeProfileKey(profileId: String): String =
    profileId.trim().trimStart(':').lowercase()

fun Resources.codexNativeProfileLabel(profileId: String): String = when (normalizeProfileKey(profileId)) {
    "read-only", "readonly" -> getString(R.string.codex_preset_read)
    "workspace", "workspace-write", "auto", "default" -> getString(R.string.codex_preset_workspace)
    "danger-full-access", "full-access", "full", "unrestricted" -> getString(R.string.codex_preset_full)
    "ask", "on-request", "untrusted" -> getString(R.string.codex_preset_ask)
    else -> profileId.trim().trimStart(':').ifBlank { getString(R.string.codex_preset_default) }
}

fun Resources.codexNativeProfileDescription(profileId: String, rawDescription: String? = null): String =
    when (normalizeProfileKey(profileId)) {
        "read-only", "readonly" -> getString(R.string.codex_preset_read_help)
        "workspace", "workspace-write", "auto", "default" -> getString(R.string.codex_preset_workspace_help)
        "danger-full-access", "full-access", "full", "unrestricted" -> getString(R.string.codex_preset_full_help)
        "ask", "on-request", "untrusted" -> getString(R.string.codex_preset_ask_help)
        else -> rawDescription?.takeIf { it.isNotBlank() } ?: getString(R.string.codex_preset_custom)
    }

fun Resources.codexApprovalPolicyLabel(policy: String): String = when (policy.trim().lowercase()) {
    "untrusted", "unless-trusted" -> getString(R.string.codex_preset_risk)
    "on-request", "onrequest" -> getString(R.string.codex_preset_request)
    "on-failure", "onfailure" -> getString(R.string.codex_preset_failure)
    "never" -> getString(R.string.codex_preset_never)
    else -> policy
}

fun Resources.codexSandboxTypeLabel(sandbox: String): String = when (sandbox.trim().lowercase()) {
    "read-only", "readonly" -> getString(R.string.codex_preset_readonly)
    "workspace-write", "workspacewrite" -> getString(R.string.codex_preset_limited)
    "danger-full-access", "dangerfullaccess", "full-access", "fullaccess" -> getString(R.string.codex_preset_unlimited)
    else -> sandbox
}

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
