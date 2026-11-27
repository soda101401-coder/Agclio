package ai.antigem.ui.opencode

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.NoteAdd
import androidx.compose.material.icons.outlined.EditNote
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.TravelExplore
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.vector.ImageVector
import ai.antigem.data.agent.opencode.OpenCodeChatBackend
import ai.antigem.data.agent.opencode.OpenCodePreferences
import ai.antigem.data.agent.opencode.OpenCodeTranscript
import ai.antigem.domain.model.AgentKind
import ai.antigem.ui.agents.ApprovalChoice
import ai.antigem.ui.agents.ApprovalItem
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * OpenCode's permission requests as approval-panel items: allow once, always allow (OpenCode remembers the pattern
 * it suggests, e.g. `git *`), or deny with an optional note for the agent.
 */
fun openCodeApprovalItems(pending: List<OpenCodeTranscript.Permission>, backend: OpenCodeChatBackend): List<ApprovalItem> =
    pending.map { p ->
        val (icon, title) = permissionTitle(p.action)
        val res = p.resources.joinToString("\n")
        val diff = listOf("diff", "patch").firstNotNullOfOrNull { (p.metadata[it] as? JsonPrimitive)?.contentOrNull }
        ApprovalItem(
            key = p.id,
            agent = AgentKind.OPENCODE,
            icon = icon,
            title = title,
            subtitle = p.action,
            target = if (p.action == "shell") null else res.ifBlank { null },
            preview = when {
                p.action == "shell" -> p.resources.joinToString("\n") { "$ $it" }
                !diff.isNullOrBlank() -> diff.lines().take(60).joinToString("\n")
                else -> null
            },
            primary = ApprovalChoice("允许") { backend.replyPermission(p.id, "once") },
            always = if (p.save.isEmpty()) listOf(ApprovalChoice("始终允许 ${p.action}") { backend.replyPermission(p.id, "always") })
            else listOf(ApprovalChoice("始终允许 " + p.save.joinToString(", "), "OpenCode 会为这个项目记住") { backend.replyPermission(p.id, "always") }),
            denyPlaceholder = "告诉 OpenCode 该怎么做（可选）",
            onDeny = { backend.replyPermission(p.id, "reject", it) }
        )
    }

private fun permissionTitle(action: String): Pair<ImageVector, String> = when (action) {
    "shell", "bash" -> DsRoundedIcons.Terminal to "要执行命令吗？"
    "edit" -> Icons.Outlined.EditNote to "要修改文件吗？"
    "write" -> Icons.AutoMirrored.Outlined.NoteAdd to "要创建文件吗？"
    "webfetch" -> Icons.Outlined.Language to "要抓取网页吗？"
    "websearch" -> Icons.Outlined.TravelExplore to "要搜索网页吗？"
    "read", "list", "glob", "grep" -> DsRoundedIcons.FolderOpen to "要读取吗？"
    "external_directory" -> DsRoundedIcons.FolderOpen to "要在项目外操作吗？"
    "skill" -> DsRoundedIcons.Extensions to "要使用技能吗？"
    else -> DsRoundedIcons.Security to "允许 $action？"
}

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
