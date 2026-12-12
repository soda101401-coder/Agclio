package ai.antigem.ui.opencode

import androidx.compose.material3.MaterialTheme
import ai.antigem.ui.designsystem.DsEmptyStateKind
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.data.agent.opencode.OpenCodeBridgeClient
import ai.antigem.data.agent.opencode.OpenCodeChatBackend
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.*
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.SettingsSection
import ai.antigem.ui.settings.rememberSettingsOperation
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Icon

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
    val operation = rememberSettingsOperation(backend, directory)
    val busy by operation.busy
    var editing by remember(directory) { mutableStateOf<OpenCodeBridgeClient.OpenCodeSavedPermission?>(null) }
    var removing by remember(directory) { mutableStateOf<OpenCodeBridgeClient.OpenCodeSavedPermission?>(null) }
    var editAction by remember(directory) { mutableStateOf("") }
    var editResource by remember(directory) { mutableStateOf("") }

    suspend fun readPermissions() {
        loading = true
        failure = null
        try {
            val current = backend.client.mcpLocation(directory)
            if (current.isNative && !current.isNativeConnected) error("OpenCode 原生服务尚未连接。")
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

    suspend fun reload() = operation.run { readPermissions() }

    LaunchedEffect(directory, backend) { reload() }
    val canEdit = location?.let {
        !it.isNative || it.isNativeConnected
    } == true
    val canRemove = location?.let {
        !it.isNative || it.isNativeConnected
    } == true

    val unsupportedNote = if (location?.isNative == true && (!canEdit || !canRemove) && permissions.orEmpty().isNotEmpty()) {
        val unavailable = listOfNotNull(
            "编辑".takeIf { !canEdit },
            "撤销".takeIf { !canRemove }
        ).joinToString("、")
        "当前 OpenCode 版本未声明${unavailable}接口；其余已支持的操作仍可使用。"
    } else null
    val footerText = listOfNotNull(
        "规则由审批时选择“始终允许”后写入 OpenCode 当前项目。这里可以编辑或撤销已有规则；上方权限模式仍独立控制新会话的默认审批策略。",
        unsupportedNote
    ).joinToString("\n")

    SettingsSection(footer = footerText) {
    SettingsContentCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("已保存的始终允许规则", style = AgclioDesign.typography.rowTitle)
                Text(
                    permissions?.let { "${it.size} 条项目规则" } ?: "OpenCode 原生项目授权",
                    style = AgclioDesign.typography.rowSubtitle
                )
            }
        }
        Text(
            directory?.let { "当前工作区 · $it" } ?: "当前默认工作区",
            style = AgclioDesign.typography.rowSubtitle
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
                    val actionLabel = when (rule.action.trim().lowercase()) {
                        "allow" -> "允许"
                        "ask" -> "每次询问"
                        "deny" -> "拒绝"
                        else -> rule.action
                    }
                    Text(actionLabel, style = AgclioDesign.typography.rowTitle)
                    Text(
                        rule.resource.ifBlank { "全部资源" },
                        style = AgclioDesign.typography.rowSubtitle
                    )
                }
                var ruleMenuOpen by remember(rule) { mutableStateOf(false) }
                Box {
                    DsIconButton(
                        icon = DsRoundedIcons.More,
                        label = "更多操作",
                        enabled = !busy && (canEdit || canRemove),
                        onClick = { ruleMenuOpen = true }
                    )
                    DsAnchoredPopup(
                        expanded = ruleMenuOpen,
                        onDismissRequest = { ruleMenuOpen = false },
                        fitContent = true
                    ) {
                        if (canEdit) {
                            DsActionItem(
                                text = { Text("编辑") },
                                leadingIcon = { Icon(DsRoundedIcons.Edit, contentDescription = null) },
                                onClick = {
                                    ruleMenuOpen = false
                                    editAction = rule.action
                                    editResource = rule.resource
                                    editing = rule
                                }
                            )
                        }
                        if (canRemove) {
                            DsActionItem(
                                text = { Text("撤销", color = MaterialTheme.colorScheme.error) },
                                leadingIcon = { Icon(DsRoundedIcons.Delete, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
                                onClick = {
                                    ruleMenuOpen = false
                                    removing = rule
                                }
                            )
                        }
                    }
                }
            }
        }
    }
    }

    editing?.let { rule ->
        DsConfirmDialog(
            title = "编辑已保存规则",
            message = "修改后由 OpenCode 在当前项目中应用。资源留空表示匹配全部资源。",
            confirmLabel = "保存",
            dismissLabel = "取消",
            confirmEnabled = !busy && editAction.isNotBlank(),
            onDismiss = { if (!busy) editing = null },
            onConfirm = {
                val current = location
                val action = editAction.trim()
                val resource = editResource.trim()
                if (current != null && action.isNotBlank()) {
                    scope.launch {
                        operation.run {
                            backend.client.updateSavedPermission(rule.id, action, resource, current)
                                .onSuccess {
                                    editing = null
                                    readPermissions()
                                }
                                .onFailure { failure = it.message ?: "权限规则更新失败。" }
                        }
                    }
                }
            },
            content = {
                val standardActions = listOf(
                    DsSegmentOption("allow", "允许"),
                    DsSegmentOption("ask", "每次询问"),
                    DsSegmentOption("deny", "拒绝")
                )
                val normalizedAction = editAction.trim().lowercase()
                val isStandardAction = normalizedAction.isBlank() || standardActions.any { it.value == normalizedAction }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (isStandardAction) {
                        DsSlidingSelector(
                            options = standardActions,
                            selected = normalizedAction.ifBlank { "allow" },
                            onSelect = { selectedAction -> editAction = selectedAction },
                            enabled = !busy,
                            equalWidth = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    } else {
                        DsTextField(
                            value = editAction,
                            onValueChange = { editAction = it },
                            label = "处理方式",
                            singleLine = true,
                            enabled = !busy,
                            colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor())
                        )
                    }
                    DsTextField(
                        value = editResource,
                        onValueChange = { editResource = it },
                        label = "资源匹配规则",
                        placeholder = "留空表示全部资源",
                        singleLine = false,
                        minLines = 2,
                        maxLines = 4,
                        enabled = !busy
                    )
                }
            }
        )
    }

    removing?.let { rule ->
        DsConfirmDialog(
            title = "撤销始终允许规则",
            message = "将撤销对“${when (rule.action.trim().lowercase()) { "allow" -> "允许"; "ask" -> "每次询问"; "deny" -> "拒绝"; else -> rule.action }} · ${rule.resource.ifBlank { "全部资源" }}”的项目级授权。之后 OpenCode 会按当前权限模式重新处理相关操作。",
            confirmLabel = "撤销规则",
            dismissLabel = "保留",
            destructive = true,
            confirmEnabled = !busy,
            onDismiss = { if (!busy) removing = null },
            onConfirm = {
                val current = location
                if (current != null) {
                    scope.launch {
                        operation.run {
                            backend.client.removeSavedPermission(rule.id, current)
                                .onSuccess {
                                    removing = null
                                    readPermissions()
                                }
                                .onFailure { failure = it.message ?: "权限规则撤销失败。" }
                        }
                    }
                }
            }
        )
    }
}
