package ai.antigem.ui.chat

import ai.antigem.data.agent.codex.CodexCloudEnv
import ai.antigem.data.agent.codex.CodexCloudWorkspace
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
 * Cloud workspace section inside the project picker for Codex (`codex exec --cloud [--env <id>]`).
 * Mirrors AGY's `cloudProjectsSection` with zero extra native compilation overhead.
 */
internal fun LazyListScope.codexCloudSection(
    envs: List<CodexCloudEnv>,
    cloudSelected: Boolean,
    selectedEnvId: String?,
    onSelect: (String) -> Unit,
    onAdded: (String) -> Unit,
) {
    val allEntries = listOf(CodexCloudEnv(CodexCloudWorkspace.DEFAULT_ENV_ID, "Codex 默认云端")) + envs
    item(key = "codex_cloud_header") {
        DsSectionHeader(
            title = "Codex 云端",
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
        )
    }
    itemsIndexed(allEntries, key = { _, env -> "codex_cloud_${env.id.ifBlank { "default" }}" }) { index, env ->
        val isDefault = env.id.isBlank()
        val isSelected = cloudSelected && (selectedEnvId.orEmpty() == env.id)
        WorkspacePickerRow(
            title = env.label,
            description = if (isDefault) "通过本机 codex --cloud 自动使用默认云端环境" else "ENV_ID: ${env.id}",
            icon = DsRoundedIcons.Cloud,
            selected = isSelected,
            index = index,
            count = allEntries.size,
        ) {
            onSelect(env.id)
        }
    }
    item(key = "codex_cloud_add_env") {
        CodexCloudAddEnvRow(onAdded = onAdded)
    }
}

@Composable
private fun CodexCloudAddEnvRow(onAdded: (String) -> Unit) {
    val context = LocalContext.current
    var adding by remember { mutableStateOf(false) }
    var envId by remember { mutableStateOf("") }
    var label by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }

    if (!adding) {
        DsActionItem(
            text = { Text("添加 Codex 云端环境 ID") },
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
            Text("添加 Codex 云端环境", style = MaterialTheme.typography.titleSmall)
            DsTextField(
                value = envId,
                onValueChange = { envId = it; error = null },
                modifier = Modifier.fillMaxWidth(),
                label = "环境 ID（--env 参数）",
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
                    envId = ""
                    label = ""
                    error = null
                },
                onPrimary = {
                    val clean = envId.trim()
                    if (!CodexCloudWorkspace.addEnv(context, clean, label)) {
                        error = "请输入有效的环境 ID（不能含空格或以 - 开头）"
                    } else {
                        adding = false
                        envId = ""
                        label = ""
                        error = null
                        onAdded(clean)
                    }
                }
            )
        }
    }
}
