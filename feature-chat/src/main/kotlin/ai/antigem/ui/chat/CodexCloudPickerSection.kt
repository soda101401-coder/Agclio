package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.data.agent.codex.CodexCloudEnv
import ai.antigem.data.agent.codex.CodexCloudWorkspace
import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.preferences.AuthPreferences
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.WorkspacePickerRow
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsStatusTone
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

/** Only a confirmed catalog for the currently selected bridge/profile is visible. */
@Composable
internal fun rememberCodexCloudCatalog(active: Boolean): CodexCloudWorkspace.Catalog {
    val context = LocalContext.current
    val profile by remember(context) { AgentPersistentStorage.observeActiveProfile(context) }
        .collectAsStateWithLifecycle(initialValue = null)
    val owner = CodexCloudWorkspace.owner(context)
    val catalog by CodexCloudWorkspace.catalog.collectAsStateWithLifecycle()
    LaunchedEffect(active, profile, owner) {
        if (active && !AuthPreferences.isRemoteEndpoint()) CodexCloudWorkspace.syncFromRust(context)
    }
    return CodexCloudWorkspace.currentCatalog(context, catalog)
}

/** Present Codex Cloud default environment + discovered/saved environments as one-click send targets. */
internal fun LazyListScope.codexCloudSection(
    envs: List<CodexCloudEnv>,
    selectedId: String? = null,
    error: String? = null,
    onSelect: (String) -> Unit,
) {
    val allEnvs = buildList {
        add(CodexCloudEnv(CodexCloudWorkspace.DEFAULT_ENV_ID, ""))
        addAll(envs.filterNot { it.id == CodexCloudWorkspace.DEFAULT_ENV_ID })
    }
    item(key = "codex_cloud_header") {
        DsSectionHeader(
            title = stringResource(R.string.codex_cloud_saved_header),
            subtitle = stringResource(R.string.codex_cloud_saved_note),
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
        )
    }
    if (error != null) item(key = "codex_cloud_read_error") {
        DsHintBanner(text = error, tone = DsStatusTone.DANGER,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp))
    }
    itemsIndexed(allEnvs, key = { _, env -> "codex_cloud_${env.id}" }) { index, env ->
        val isDefault = env.id == CodexCloudWorkspace.DEFAULT_ENV_ID
        val isSelected = selectedId == env.id
        WorkspacePickerRow(
            title = if (isDefault) stringResource(R.string.codex_cloud_default_env_label) else env.label,
            description = if (isDefault) {
                stringResource(R.string.codex_cloud_default_env_desc)
            } else {
                stringResource(R.string.codex_cloud_saved_id, env.id)
            },
            icon = DsRoundedIcons.Cloud,
            selected = isSelected,
            enabled = true,
            index = index,
            count = allEnvs.size,
            onClick = { onSelect(env.id) },
        )
    }
    item(key = "codex_cloud_add_env") {
        CodexCloudAddEnvRow()
    }
}

@Composable
private fun CodexCloudAddEnvRow() {
    val context = LocalContext.current
    var adding by remember { mutableStateOf(false) }
    var envId by remember { mutableStateOf("") }
    var label by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    if (!adding) {
        DsActionItem(
            text = { Text(stringResource(R.string.codex_cloud_add_env)) },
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
            Text(stringResource(R.string.codex_cloud_add_env_title), style = MaterialTheme.typography.titleSmall)
            DsTextField(
                value = envId,
                onValueChange = { envId = it; error = null },
                modifier = Modifier.fillMaxWidth(),
                label = stringResource(R.string.codex_cloud_env_id),
                singleLine = true,
                isError = error != null,
                supportingText = error,
            )
            DsTextField(
                value = label,
                onValueChange = { label = it },
                modifier = Modifier.fillMaxWidth(),
                label = stringResource(R.string.codex_cloud_display_name),
                singleLine = true,
            )
            DsActionPair(
                secondaryLabel = stringResource(android.R.string.cancel),
                primaryLabel = stringResource(android.R.string.ok),
                primaryEnabled = !saving,
                secondaryEnabled = !saving,
                primaryLoading = saving,
                onSecondary = {
                    adding = false
                    envId = ""
                    label = ""
                    error = null
                },
                onPrimary = {
                    if (!saving) {
                        val clean = envId.trim()
                        val selectedLabel = label
                        saving = true
                        scope.launch {
                            try {
                                CodexCloudWorkspace.addEnv(context, clean, selectedLabel)
                                    .onSuccess {
                                        adding = false
                                        envId = ""
                                        label = ""
                                        error = null
                                    }.onFailure { error = it.message ?: "Codex Cloud 收藏保存未确认，请刷新后检查" }
                            } finally { saving = false }
                        }
                    }
                }
            )
        }
    }
}
