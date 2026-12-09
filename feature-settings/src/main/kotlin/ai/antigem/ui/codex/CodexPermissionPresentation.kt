package ai.antigem.ui.codex

import ai.antigem.core.resources.R
import ai.antigem.data.agent.codex.CodexPreferences
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource

private fun normalizeProfileKey(profileId: String): String =
    profileId.trim().trimStart(':').lowercase()

fun codexNativeProfileLabel(profileId: String): String = when (normalizeProfileKey(profileId)) {
    "read-only", "readonly" -> "仅查看（只读）"
    "workspace", "workspace-write", "auto", "default" -> "工作区读写（推荐）"
    "danger-full-access", "full-access", "full", "unrestricted" -> "完全放开（无限制）"
    "ask", "on-request", "untrusted" -> "操作前询问"
    else -> profileId.trim().trimStart(':').ifBlank { "默认权限" }
}

fun codexNativeProfileDescription(profileId: String, rawDescription: String? = null): String =
    when (normalizeProfileKey(profileId)) {
        "read-only", "readonly" -> "只能读取项目文件，修改文件或执行命令前会先向你确认"
        "workspace", "workspace-write", "auto", "default" -> "可在当前项目目录内自动编辑文件并运行命令，超出目录时再询问"
        "danger-full-access", "full-access", "full", "unrestricted" -> "关闭沙箱且不再逐次询问，可直接修改任意文件并执行命令，请谨慎使用"
        "ask", "on-request", "untrusted" -> "修改文件或执行命令前先向你询问确认"
        else -> rawDescription?.takeIf { it.isNotBlank() } ?: "Codex 自定义权限预设"
    }

fun codexApprovalPolicyLabel(policy: String): String = when (policy.trim().lowercase()) {
    "untrusted", "unless-trusted" -> "高风险前询问"
    "on-request", "onrequest" -> "按需询问"
    "on-failure", "onfailure" -> "失败时询问"
    "never" -> "自动放行"
    else -> policy
}

fun codexSandboxTypeLabel(sandbox: String): String = when (sandbox.trim().lowercase()) {
    "read-only", "readonly" -> "仅读取"
    "workspace-write", "workspacewrite" -> "仅限工作区"
    "danger-full-access", "dangerfullaccess", "full-access", "fullaccess" -> "无限制"
    else -> sandbox
}

@Composable
fun codexModeLabel(mode: String): String = when (mode) {
    CodexPreferences.MODE_READ_ONLY -> stringResource(R.string.agent_permission_read_only)
    CodexPreferences.MODE_ASK -> stringResource(R.string.agent_permission_ask_first)
    CodexPreferences.MODE_FULL -> stringResource(R.string.agent_permission_full_access)
    else -> CodexPreferences.nativeProfileId(mode)?.let(::codexNativeProfileLabel)
        ?: stringResource(R.string.adb_connect_screen_auto)
}

@Composable
fun codexModeDescription(mode: String): String = when (mode) {
    CodexPreferences.MODE_READ_ONLY -> stringResource(R.string.agent_permission_reads_the_project_asks_before_changing_files_or_running_an)
    CodexPreferences.MODE_ASK -> stringResource(R.string.agent_permission_edits_files_in_the_project_asks_before_running_commands_ex)
    CodexPreferences.MODE_FULL -> stringResource(R.string.agent_permission_no_sandbox_and_no_questions_codex_can_change_anything_and)
    else -> CodexPreferences.nativeProfileId(mode)?.let { codexNativeProfileDescription(it) }
        ?: stringResource(R.string.agent_permission_codex_s_default_edits_and_runs_commands_inside_the_project)
}
