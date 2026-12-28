package com.agclio.ui.cloud
import com.agclio.ui.designsystem.DsEmptyState
import com.agclio.ui.designsystem.DsEmptyStateKind
import com.agclio.ui.designsystem.DsRoundedIcons

import com.agclio.core.resources.R
import com.agclio.data.agent.agy.AgyCloud
import com.agclio.data.session.AgyCloudResourceV2
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsActionPair
import com.agclio.ui.designsystem.DsAnchoredChoiceMenu
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsCheckbox
import com.agclio.ui.designsystem.DsChoiceMenuOption
import com.agclio.ui.designsystem.DsConfirmDialog
import com.agclio.ui.designsystem.DsGroupedCard
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsLoadingRow
import com.agclio.ui.designsystem.DsSearchField
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.designsystem.DsTextField
import com.agclio.ui.settings.SettingsSectionFooter
import com.agclio.ui.settings.SettingsSheet
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch

/** Native cloud resource providers and explicitly selected attachments. */
@Composable
internal fun CloudProjectEditor(
    title: String,
    initialName: String,
    initialRepos: List<AgyCloudResourceV2>,
    askName: Boolean,
    confirm: String,
    origin: AgyCloud.ResourceOrigin,
    onSave: suspend (String, List<AgyCloudResourceV2>) -> Result<Unit>,
    onDismiss: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val uri = LocalUriHandler.current
    var name by remember { mutableStateOf(initialName) }
    var providers by remember(origin) { mutableStateOf<List<AgyCloud.ResourceProvider>?>(null) }
    var provider by remember(origin) { mutableStateOf<AgyCloud.ResourceProvider?>(null) }
    var menu by remember { mutableStateOf(false) }
    var available by remember(origin) { mutableStateOf<List<AgyCloudResourceV2>?>(null) }
    // Store selections independently of the currently displayed provider.
    var picked by remember(origin) { mutableStateOf(initialRepos.associateBy(AgyCloud::resourceKey)) }
    var saving by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    var resourceReload by remember { mutableIntStateOf(0) }
    var providerError by remember { mutableStateOf<String?>(null) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var saveError by remember { mutableStateOf<String?>(null) }
    var search by remember { mutableStateOf("") }
    OnAppResume { reload++ }

    LaunchedEffect(origin, reload) {
        providers = null
        providerError = null
        AgyCloud.resourceProviders(origin).onSuccess { list ->
            providers = list
            provider = list.firstOrNull { it.type == provider?.type } ?: list.firstOrNull()
            resourceReload++
        }.onFailure { provider = null; available = null; providerError = "无法读取资源来源。" }
    }
    LaunchedEffect(origin, provider, resourceReload) {
        available = null; loadError = null
        val selected = provider ?: return@LaunchedEffect
        AgyCloud.resources(origin, selected)
            .onSuccess { available = it }
            .onFailure { loadError = "资源来源未连接，请在云端页面授权后刷新。" }
    }

    val canSave = !saving && (!askName || name.isNotBlank()) && origin.cloudOwner != null && AgyCloud.projectOrigin() == origin
    SettingsSheet(
        title = title,
        onDismiss = { if (!saving) onDismiss() },
        scrollContent = false,
        footer = {
            DsActionPair(
                secondaryLabel = stringResource(R.string.accounts_ui_cancel),
                primaryLabel = if (saving) stringResource(R.string.claude_providers_page_saving) else confirm,
                onSecondary = { if (!saving) onDismiss() },
                onPrimary = {
                    if (!canSave) return@DsActionPair
                    saving = true
                    saveError = null
                    scope.launch {
                        try {
                            onSave(name, picked.values.toList()).onFailure {
                                saveError = "无法确认项目保存，请刷新项目后核对。"
                            }
                        } finally { saving = false }
                    }
                },
                primaryEnabled = canSave,
                secondaryEnabled = !saving,
                primaryLoading = saving
            )
        }
    ) {
        if (askName) {
            DsTextField(value = name, onValueChange = { name = it }, label = stringResource(R.string.agy_cloud_ui_project_name), modifier = Modifier.fillMaxWidth(), placeholder = "例如 my-project", colors = com.agclio.ui.designsystem.dsTextFieldColors(com.agclio.ui.designsystem.dsGroupedCardColor()))
            Spacer(Modifier.height(12.dp))
        }
        Text("已选择 "+picked.size+" 项资源 · 可跨资源来源选择", style = AgclioDesign.typography.rowTitle)
        if (picked.isNotEmpty()) {
            LazyColumn(Modifier.heightIn(max = 132.dp)) {
                items(picked.values.toList(), key = { AgyCloud.resourceKey(it).let { k -> k.type+":"+k.id } }) { r ->
                    val k = AgyCloud.resourceKey(r)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        DsCheckbox(checked = true, onCheckedChange = { if (!saving) picked = picked - k })
                        Text(r.displayName.ifBlank { r.resourceId }+" · "+r.type, modifier = Modifier.weight(1f), style = AgclioDesign.typography.rowSubtitle)
                    }
                }
            }
        }
        Box(Modifier.fillMaxWidth()) {
            DsSettingsRow(title = provider?.name ?: "资源来源", showChevron = true, onClick = { if (!saving) menu = true })
            DsAnchoredChoiceMenu(
                expanded = menu,
                options = providers.orEmpty().map { p -> DsChoiceMenuOption(id = p.name, label = p.name) },
                selectedId = provider?.name,
                onSelect = { name ->
                    providers?.firstOrNull { p -> p.name == name }?.let {
                        provider = it
                        search = ""
                    }
                },
                onDismissRequest = { menu = false },
            )
        }
        if (providerError != null || loadError != null) {
            DsHintBanner(
                text = providerError ?: loadError.orEmpty(),
                tone = DsStatusTone.WARNING,
                actionLabel = "打开云端页面",
                onAction = { uri.openUri(AgyCloud.WEB_URL) }
            )
        } else if (providers == null || provider != null && available == null) {
            DsLoadingRow(label = "读取原生资源…")
        } else if (providers?.isEmpty() == true) {
            DsEmptyState(
                icon = DsRoundedIcons.Cloud,
                title = "Hub 未返回资源提供方。",
                kind = DsEmptyStateKind.INLINE
            )
        }
        DsSearchField(
            value = search,
            onValueChange = { search = it },
            placeholder = "搜索当前资源",
            clearDescription = stringResource(R.string.custom_system_prompt_dialog_clear),
            modifier = Modifier.fillMaxWidth()
        )
        val shown = available.orEmpty().filter { search.isBlank() ||
            it.displayName.contains(search, true) || it.resourceId.contains(search, true) }
        if (available != null && shown.isEmpty()) {
            DsEmptyState(
                icon = DsRoundedIcons.Search,
                title = "未返回匹配资源。",
                kind = DsEmptyStateKind.INLINE
            )
        }
        LazyColumn(Modifier.heightIn(max = 230.dp)) {
            items(shown, key = { AgyCloud.resourceKey(it).let { k -> k.type+":"+k.id } }) { r ->
                val k = AgyCloud.resourceKey(r)
                val checked = k in picked
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(AgclioDesign.radii.sm)).clickable(enabled = !saving) {
                    picked = if (checked) picked - k else picked + (k to r)
                }, verticalAlignment = Alignment.CenterVertically) {
                    DsCheckbox(checked = checked, onCheckedChange = { on ->
                        if (!saving) picked = if (on) picked + (k to r) else picked - k
                    })
                    Column(Modifier.weight(1f)) {
                        Text(r.displayName.ifBlank { r.resourceId }, style = AgclioDesign.typography.rowTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(r.type + if (r.isPrivate) " · 私有" else "", style = AgclioDesign.typography.rowSubtitle, color = subtle())
                    }
                }
            }
        }
        saveError?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
    }
}

/** The connections the cloud agent may use (GitHub, Google Drive, Docs, …): connected on antigravity.google.com. */
@Composable
internal fun ConnectionsTab(modifier: Modifier) {
    val scope = rememberCoroutineScope()
    val uri = LocalUriHandler.current
    val owner by com.agclio.data.local.LocalServerManager.agyHubPreviewStatus.collectAsStateWithLifecycle()
    val origin = AgyCloud.resourceOrigin()
    var plugins by remember(origin, owner.accountRevision) { mutableStateOf<List<AgyCloud.CloudPlugin>?>(null) }
    var error by remember(origin) { mutableStateOf<String?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    var disconnecting by remember(origin) { mutableStateOf<Pair<AgyCloud.CloudPlugin, AgyCloud.CloudConnection>?>(null) }
    var disconnectBusy by remember(origin) { mutableStateOf(false) }
    // back from a sign-in in the browser: show the new state
    var connecting by remember { mutableStateOf(false) }
    OnAppResume { if (connecting) { connecting = false; reload++ } }
    LaunchedEffect(origin, owner.accountRevision, reload) {
        plugins = null
        error = null
        AgyCloud.plugins().onSuccess {
            if (AgyCloud.resourceOrigin() == origin) plugins = it
        }.onFailure { error = "无法读取原生云端插件连接。" }
    }
    Column(modifier) {
        if (error != null) DsHintBanner(text = error!!, tone = DsStatusTone.DANGER)
        if (plugins == null && error == null) DsLoadingRow(label = "正在读取连接…")
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(vertical = 8.dp)) {
            items(plugins.orEmpty(), key = { it.id }) { p ->
                DsGroupedCard(modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(AgclioDesign.spacing.cardPadding), verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                        Text(p.name, style = AgclioDesign.typography.rowTitle)
                        if (p.description.isNotBlank()) Text(p.description, style = AgclioDesign.typography.rowSubtitle, color = subtle())
                        if (p.connections.isEmpty()) Text("暂无已连接账号", style = AgclioDesign.typography.rowSubtitle, color = subtle())
                        p.connections.forEach { connection ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(connection.account.ifBlank { "账户未提供" }, style = AgclioDesign.typography.rowTitle)
                                    Text(when {
                                        connection.connected -> "已连接"
                                        connection.expired -> "授权已过期"
                                        else -> "状态：" + connection.state
                                    }, style = AgclioDesign.typography.rowSubtitle,
                                        color = if (connection.connected) com.agclio.theme.AppColors.success else subtle())
                                }
                                if (connection.canDisconnect) DsButton(
                                    text = stringResource(R.string.agy_cloud_ui_disconnect), kind = DsButtonKind.TEXT,
                                    contentColor = MaterialTheme.colorScheme.error, enabled = !disconnectBusy,
                                    onClick = { disconnecting = p to connection })
                            }
                        }
                        DsButton(text = if (p.connected) "管理连接" else stringResource(R.string.agy_cloud_ui_connect),
                            kind = DsButtonKind.SECONDARY, enabled = !disconnectBusy, onClick = {
                                error = null
                                scope.launch {
                                    AgyCloud.connectUrl(p.id, p.origin ?: origin).onSuccess { url ->
                                        if (AgyCloud.resourceOrigin() == origin) {
                                            runCatching { uri.openUri(url) }.onSuccess { connecting = true }
                                                .onFailure { error = "无法打开官方授权页面" }
                                        }
                                    }.onFailure { error = "授权链接未获确认，请使用官方云端页面。" }
                                }
                            })
                    }
                }
            }
            item(key = "connections_footer") {
                SettingsSectionFooter(stringResource(R.string.agy_cloud_ui_connect_opens_antigravity_s_page_for_it))
            }
        }
    }
    disconnecting?.let { (plugin, connection) ->
        DsConfirmDialog(
            title = "断开 "+plugin.name,
            message = "仅断开 "+connection.account+" 的云端插件授权。使用此账户的云端任务可能受到影响。",
            confirmLabel = stringResource(R.string.agy_cloud_ui_disconnect),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true, confirmEnabled = !disconnectBusy,
            onDismiss = { disconnecting = null },
            onConfirm = {
                disconnecting = null
                disconnectBusy = true
                scope.launch {
                    try {
                        AgyCloud.disconnectPlugin(plugin, connection)
                            .onFailure { error = "断开结果未获确认，请刷新核对。" }
                        reload++
                    } finally { disconnectBusy = false }
                }
            }
        )
    }
}
