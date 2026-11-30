package ai.antigem.ui.opencode

import ai.antigem.data.agent.opencode.OpenCodeBridgeClient
import ai.antigem.data.agent.opencode.OpenCodeChatBackend
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.designsystem.*
import ai.antigem.ui.settings.SettingsContentCard
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Project-scoped grants created by OpenCode's native "always" approval decision. */
@Composable
internal fun OpenCodeSavedPermissionsPanel(backend: OpenCodeChatBackend, directory: String?) {
    val scope = rememberCoroutineScope()
    var permissions by remember(directory) {
        mutableStateOf<List<OpenCodeBridgeClient.OpenCodeSavedPermission>?>(null)
    }
    var location by remember(directory) { mutableStateOf<OpenCodeBridgeClient.McpLocation?>(null) }
    var loading by remember(directory) { mutableStateOf(false) }
    var failure by remember(directory) { mutableStateOf<String?>(null) }
    var busyId by remember(directory) { mutableStateOf<String?>(null) }
    var editing by remember(directory) { mutableStateOf<OpenCodeBridgeClient.OpenCodeSavedPermission?>(null) }
    var removing by remember(directory) { mutableStateOf<OpenCodeBridgeClient.OpenCodeSavedPermission?>(null) }
    var editAction by remember(directory) { mutableStateOf("") }
    var editResource by remember(directory) { mutableStateOf("") }

    suspend fun reload() {
        loading = true
        failure = null
        try {
            val current = backend.client.mcpLocation(directory)
            if (current.native && current.connection == null) error("OpenCode 原生服务尚未连接。")
            val result = backend.client.savedPermissions(current).getOrThrow()
            location = current
            permissions = result
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            location = null
            permissions = null
            failure = error.message ?: "无法读取项目级权限规则。"
        } finally {
            loading = false
        }
    }

    LaunchedEffect(directory, backend) { reload() }
    val canEdit = location?.let {
        !it.native || it.connection?.operations?.contains("permission.saved.update") == true
    } == true
    val canRemove = location?.let {
        !it.native || it.connection?.operations?.contains("permission.saved.remove") == true
    } == true

    SettingsContentCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("已保存的始终允许规则", style = AntiGemDesign.typography.rowTitle)
                Text(
                    permissions?.let { "${it.size} 条项目规则" } ?: "OpenCode 原生项目授权",
                    style = AntiGemDesign.typography.rowSubtitle
                )
            }
            DsIconButton(
                icon = DsRoundedIcons.Refresh,
                label = "刷新",
                enabled = !loading && busyId == null,
                loading = loading,
                onClick = { scope.launch { reload() } }
            )
        }
        Text(
            directory?.let { "当前工作区 · $it" } ?: "当前默认工作区",
            style = AntiGemDesign.typography.rowSubtitle
        )
        Text(
            "规则由审批时选择“始终允许”后写入 OpenCode 当前项目。这里可以编辑或撤销已有规则；上方权限模式仍独立控制新会话的默认审批策略。",
            style = AntiGemDesign.typography.rowSubtitle
        )
        failure?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
        if (loading && permissions == null) DsLoadingRow(label = "正在读取项目权限规则…")
        if (!loading && failure == null && permissions?.isEmpty() == true) {
            DsEmptyState(
                icon = DsRoundedIcons.Security,
                title = "暂无已保存的始终允许规则",
                kind = DsEmptyStateKind.INLINE
            )
        }
        permissions.orEmpty().forEachIndexed { index, rule ->
            if (index > 0) DsHairlineDivider()
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                    Text(rule.action, style = AntiGemDesign.typography.rowTitle)
                    Text(
                        rule.resource.ifBlank { "全部资源" },
                        style = AntiGemDesign.typography.rowSubtitle
                    )
                }
                DsButton(
                    text = "编辑",
                    kind = DsButtonKind.TEXT,
                    enabled = busyId == null && canEdit,
                    onClick = {
                        editAction = rule.action
                        editResource = rule.resource
                        editing = rule
                    }
                )
                DsButton(
                    text = "撤销",
                    kind = DsButtonKind.TEXT,
                    enabled = busyId == null && canRemove,
                    onClick = { removing = rule }
                )
            }
        }
        if (location?.native == true && (!canEdit || !canRemove) && permissions.orEmpty().isNotEmpty()) {
            val unavailable = listOfNotNull(
                "编辑".takeIf { !canEdit },
                "撤销".takeIf { !canRemove }
            ).joinToString("、")
            DsHintBanner(text = "当前 OpenCode 版本未声明$unavailable接口；其余已支持的操作仍可使用。")
        }
    }

    editing?.let { rule ->
        DsConfirmDialog(
            title = "编辑已保存规则",
            message = "修改后由 OpenCode 在当前项目中应用。资源留空表示匹配全部资源。",
            confirmLabel = "保存",
            dismissLabel = "取消",
            confirmEnabled = busyId == null && editAction.isNotBlank(),
            onDismiss = { if (busyId == null) editing = null },
            onConfirm = {
                val current = location
                val action = editAction.trim()
                val resource = editResource.trim()
                if (current != null && busyId == null && action.isNotBlank()) {
                    busyId = rule.id
                    scope.launch {
                        try {
                            backend.client.updateSavedPermission(rule.id, action, resource, current)
                                .onSuccess {
                                    editing = null
                                    reload()
                                }
                                .onFailure { failure = it.message ?: "权限规则更新失败。" }
                        } finally {
                            busyId = null
                        }
                    }
                }
            },
            content = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    DsTextField(
                        value = editAction,
                        onValueChange = { editAction = it },
                        label = "操作",
                        singleLine = true,
                        enabled = busyId == null
                    )
                    DsTextField(
                        value = editResource,
                        onValueChange = { editResource = it },
                        label = "资源匹配规则",
                        placeholder = "留空表示全部资源",
                        singleLine = false,
                        minLines = 2,
                        maxLines = 4,
                        enabled = busyId == null
                    )
                }
            }
        )
    }

    removing?.let { rule ->
        DsConfirmDialog(
            title = "撤销始终允许规则",
            message = "将撤销对“${rule.action} · ${rule.resource.ifBlank { "全部资源" }}”的项目级授权。之后 OpenCode 会按当前权限模式重新处理相关操作。",
            confirmLabel = "撤销规则",
            dismissLabel = "保留",
            destructive = true,
            confirmEnabled = busyId == null,
            onDismiss = { if (busyId == null) removing = null },
            onConfirm = {
                val current = location
                if (current != null && busyId == null) {
                    busyId = rule.id
                    scope.launch {
                        try {
                            backend.client.removeSavedPermission(rule.id, current)
                                .onSuccess {
                                    removing = null
                                    reload()
                                }
                                .onFailure { failure = it.message ?: "权限规则撤销失败。" }
                        } finally {
                            busyId = null
                        }
                    }
                }
            }
        )
    }
}
