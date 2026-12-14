package ai.antigem.ui.chat

import ai.antigem.data.agent.claude.ClaudeCloudTarget
import ai.antigem.data.agent.claude.ClaudeCloudWorkspace
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.WorkspacePickerRow
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsTextField
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

/**
 * Cloud workspace section inside the project picker for Claude Code (`claude --cloud`).
 * Supports default Anthropic cloud, self-hosted environments (`ccpool_...`), and existing session IDs/URLs.
 */
internal fun LazyListScope.claudeCloudSection(
    targets: List<ClaudeCloudTarget>,
    cloudSelected: Boolean,
    selectedTargetId: String?,
    onSelect: (String) -> Unit,
    onAdded: (String) -> Unit,
) {
    val allEntries = listOf(ClaudeCloudTarget(ClaudeCloudWorkspace.DEFAULT_TARGET_ID, "Claude 默认云端")) + targets
    item(key = "claude_cloud_header") {
        DsSectionHeader(
            title = "Claude 云端",
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
        )
    }
    itemsIndexed(allEntries, key = { _, t -> "claude_cloud_${t.id.ifBlank { "default" }}" }) { index, target ->
        val isDefault = target.id.isBlank()
        val isSelected = cloudSelected && (selectedTargetId.orEmpty() == target.id)
        WorkspacePickerRow(
            title = target.label,
            description = when {
                isDefault -> "通过本机 claude --cloud 创建 Anthropic 托管云端会话"
                target.id.startsWith("session_") || target.id.startsWith("https://claude.ai/code/") -> "绑定云端会话：${target.id.substringAfterLast('/')}"
                else -> "环境 ID：${target.id}"
            },
            icon = DsRoundedIcons.Cloud,
            selected = isSelected,
            index = index,
            count = allEntries.size,
        ) {
            onSelect(target.id)
        }
    }
    item(key = "claude_cloud_add_target") {
        ClaudeCloudAddTargetRow(onAdded = onAdded)
    }
}

@Composable
private fun ClaudeCloudAddTargetRow(onAdded: (String) -> Unit) {
    val context = LocalContext.current
    var adding by remember { mutableStateOf(false) }
    var targetId by remember { mutableStateOf("") }
    var label by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }

    if (!adding) {
        DsActionItem(
            text = { Text("添加 Claude 云端环境 / 会话") },
            leadingIcon = { Icon(DsRoundedIcons.Add, null) },
            onClick = {
                adding = true
                error = null
            }
        )
    } else {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
        ) {
            Text("添加 Claude 云端环境或会话", style = MaterialTheme.typography.titleSmall)
            DsTextField(
                value = targetId,
                onValueChange = { targetId = it; error = null },
                modifier = Modifier.fillMaxWidth(),
                label = "环境 ID (ccpool_…) 或会话 ID / URL",
                singleLine = true,
                isError = error != null,
                supportingText = error,
            )
            DsTextField(
                value = label,
                onValueChange = { label = it },
                modifier = Modifier.fillMaxWidth(),
                label = "显示名称（可选）",
                singleLine = true,
            )
            DsActionPair(
                secondaryLabel = stringResource(android.R.string.cancel),
                primaryLabel = stringResource(android.R.string.ok),
                onSecondary = {
                    adding = false
                    targetId = ""
                    label = ""
                    error = null
                },
                onPrimary = {
                    val clean = targetId.trim()
                    if (!ClaudeCloudWorkspace.addTarget(context, clean, label)) {
                        error = "请输入有效的环境 ID 或会话 URL（不能含空格或以 - 开头）"
                    } else {
                        adding = false
                        targetId = ""
                        label = ""
                        error = null
                        onAdded(clean)
                    }
                }
            )
        }
    }
}
