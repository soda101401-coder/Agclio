package ai.antigem.ui.dsh

import ai.antigem.data.agent.dsh.DshChatBackend
import ai.antigem.protocol.dsh.DshConnectorAccount
import ai.antigem.protocol.dsh.DshConnectorButton
import ai.antigem.protocol.dsh.DshMarketIndexSummary
import ai.antigem.protocol.dsh.DshMarketPlugin
import ai.antigem.protocol.dsh.DshPluginBundle
import ai.antigem.protocol.dsh.DshPluginEntry
import ai.antigem.protocol.dsh.DshPluginRegistries
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsDisclosureHeader
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSlidingSelector
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.SettingsPageBody
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import ai.antigem.ui.designsystem.DsSegmentedContent

@Composable
internal fun DshPluginsPageContent(backend: DshChatBackend) {
    val connected by backend.connected.collectAsState()
    val installRequestId by backend.pluginInstallRequestId.collectAsState()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    var selectedTab by remember { mutableIntStateOf(0) } // 0: 已安装, 1: 插件市场
    var bundles by remember { mutableStateOf<List<DshPluginBundle>>(emptyList()) }
    var pluginEntries by remember { mutableStateOf<List<DshPluginEntry>>(emptyList()) }
    var busyEntryId by remember { mutableStateOf<String?>(null) }
    var registries by remember { mutableStateOf(DshPluginRegistries()) }
    var marketIndexes by remember { mutableStateOf<List<DshMarketIndexSummary>>(emptyList()) }
    var selectedMarketUrl by remember { mutableStateOf<String?>(null) }
    var marketQuery by remember { mutableStateOf("") }
    var marketPlugins by remember { mutableStateOf<List<DshMarketPlugin>>(emptyList()) }
    var marketVersions by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var connectorAccounts by remember { mutableStateOf<Map<String, DshConnectorAccount>>(emptyMap()) }
    var followedOpIds by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var openedAuthUrls by remember { mutableStateOf<Set<String>>(emptySet()) }
    var busyConnectorKey by remember { mutableStateOf<String?>(null) }
    var confirmConnectorAction by remember { mutableStateOf<Pair<DshConnectorAccount, DshConnectorButton>?>(null) }

    var loading by remember { mutableStateOf(false) }
    var marketLoading by remember { mutableStateOf(false) }
    var busyName by remember { mutableStateOf<String?>(null) }
    var feedback by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var showInstallDialog by remember { mutableStateOf(false) }
    var confirmRemove by remember { mutableStateOf<DshPluginBundle?>(null) }

    fun reloadInstalled() {
        if (!backend.connected.value) return
        scope.launch {
            loading = true
            backend.listPluginBundles()
                .onSuccess { bundles = it }
                .onFailure { feedback = (it.message ?: "读取插件列表失败") to false }
            backend.listPluginEntries()
                .onSuccess { pluginEntries = it }
                .onFailure { pluginEntries = emptyList() }
            backend.pluginRegistries().onSuccess { registries = it }
            loading = false
        }
    }

    fun reloadMarket(query: String = marketQuery, indexUrl: String? = selectedMarketUrl) {
        if (!backend.connected.value) return
        scope.launch {
            marketLoading = true
            val indexes = backend.listMarketIndexes().getOrDefault(emptyList())
            marketIndexes = indexes
            val target = indexUrl?.takeIf { u -> indexes.any { it.url == u } } ?: indexes.firstOrNull()?.url
            selectedMarketUrl = target
            if (target != null) {
                backend.searchMarket(target, text = query)
                    .onSuccess {
                        marketPlugins = it
                        marketVersions = it.mapNotNull { plugin ->
                            plugin.latestVersion?.takeIf { v -> v.isNotBlank() }?.let { v -> plugin.name to v }
                        }.toMap()
                    }
                    .onFailure { feedback = (it.message ?: "加载插件市场失败") to false }
            } else {
                marketPlugins = emptyList()
            }
            marketLoading = false
        }
    }

    fun checkUpdates() {
        if (!backend.connected.value) return
        scope.launch {
            marketLoading = true
            val indexes = backend.listMarketIndexes().getOrDefault(emptyList())
            marketIndexes = indexes
            val target = selectedMarketUrl?.takeIf { u -> indexes.any { it.url == u } } ?: indexes.firstOrNull()?.url
            selectedMarketUrl = target
            if (indexes.isEmpty()) {
                feedback = "未配置插件市场索引源，无法检查更新" to false
            } else {
                val aggregatedVersions = linkedMapOf<String, String>()
                var anySuccess = false
                var firstError: String? = null
                indexes.forEach { idx ->
                    backend.searchMarket(idx.url, text = "")
                        .onSuccess { plugins ->
                            anySuccess = true
                            if (idx.url == target) {
                                marketPlugins = plugins
                            }
                            plugins.forEach { plugin ->
                                plugin.latestVersion?.takeIf { v -> v.isNotBlank() }?.let { v ->
                                    aggregatedVersions[plugin.name] = v
                                }
                            }
                        }
                        .onFailure { err ->
                            if (firstError == null) firstError = err.message
                        }
                }
                if (anySuccess) {
                    marketVersions = aggregatedVersions
                    val available = bundles.count { bundle ->
                        val latest = aggregatedVersions[bundle.name]
                        latest != null && latest != bundle.version
                    }
                    feedback = if (available > 0) {
                        "发现 $available 个可更新插件" to true
                    } else {
                        "所有插件均为最新版本" to true
                    }
                } else {
                    feedback = (firstError ?: "检查更新失败") to false
                }
            }
            marketLoading = false
        }
    }

    fun runConnectorButton(account: DshConnectorAccount, button: DshConnectorButton) {
        when (button.commandKind) {
            "start" -> {
                val op = button.operation?.takeIf { it.isNotBlank() } ?: return
                scope.launch {
                    busyConnectorKey = account.key
                    backend.startConnectorOperation(account.key, op)
                        .onSuccess { opId ->
                            followedOpIds = followedOpIds + (account.key to opId)
                            val current = connectorAccounts[account.packageName]
                            val url = current?.operation?.takeIf { it.id == opId }?.authorizationUrl
                            if (url != null && url !in openedAuthUrls) {
                                openedAuthUrls = openedAuthUrls + url
                                openConnectorAuthorizationUrl(context, url)?.let { err ->
                                    feedback = err to false
                                }
                            }
                        }
                        .onFailure { err ->
                            feedback = (err.message ?: "启动连接器授权失败") to false
                        }
                    busyConnectorKey = null
                }
            }
            "cancel" -> {
                val opId = account.operation?.id?.takeIf { it.isNotBlank() } ?: return
                scope.launch {
                    busyConnectorKey = account.key
                    backend.cancelConnectorOperation(account.key, opId)
                        .onSuccess {
                            if (followedOpIds[account.key] == opId) {
                                followedOpIds = followedOpIds - account.key
                            }
                        }
                        .onFailure { err ->
                            feedback = (err.message ?: "取消连接器操作失败") to false
                        }
                    busyConnectorKey = null
                }
            }
            "open" -> {
                val url = account.operation?.authorizationUrl?.takeIf { it.isNotBlank() }
                if (url != null) {
                    openedAuthUrls = openedAuthUrls + url
                    openConnectorAuthorizationUrl(context, url)?.let { err ->
                        feedback = err to false
                    }
                } else {
                    feedback = "当前没有可打开的授权链接" to false
                }
            }
        }
    }

    fun handleConnectorButtonClick(account: DshConnectorAccount, button: DshConnectorButton) {
        if (!button.confirmTitle.isNullOrBlank() || !button.confirmBody.isNullOrBlank()) {
            confirmConnectorAction = account to button
        } else {
            runConnectorButton(account, button)
        }
    }

    var overflowOpen by remember { mutableStateOf(false) }

    LaunchedEffect(connected) {
        if (connected) reloadInstalled()
    }

    LaunchedEffect(connected) {
        if (!connected) {
            connectorAccounts = emptyMap()
            followedOpIds = emptyMap()
            return@LaunchedEffect
        }
        val flow = backend.watchConnectorAccounts() ?: return@LaunchedEffect
        try {
            flow.collect { accounts ->
                connectorAccounts = accounts.associateBy { it.packageName }
                val activeKeys = accounts.map { it.key }.toSet()
                if (followedOpIds.keys.any { it !in activeKeys }) {
                    followedOpIds = followedOpIds.filterKeys { it in activeKeys }
                }
                accounts.forEach { acc ->
                    val followedId = followedOpIds[acc.key] ?: return@forEach
                    val op = acc.operation
                    val url = op?.takeIf { it.id == followedId }?.authorizationUrl
                    if (url != null && url !in openedAuthUrls) {
                        openedAuthUrls = openedAuthUrls + url
                        openConnectorAuthorizationUrl(context, url)?.let { err ->
                            feedback = err to false
                        }
                    }
                    if (op != null && op.id != followedId) {
                        followedOpIds = followedOpIds - acc.key
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            // Keep plugins page usable if connector stream is unavailable
        }
    }

    LaunchedEffect(connected, selectedTab) {
        if (connected && selectedTab == 1 && marketIndexes.isEmpty()) {
            reloadMarket()
        }
    }

    SettingsPageBody {
        if (!connected) {
            DshNotConnectedCard(backend)
            return@SettingsPageBody
        }

        DsSlidingSelector(
            options = listOf(
                DsSegmentOption(0, "已安装 (${bundles.count { it.readOnlyReason == null || it.optional }})"),
                DsSegmentOption(1, "插件市场")
            ),
            selected = selectedTab,
            onSelect = { selectedTab = it },
            equalWidth = true,
            style = DsSlidingSelectorStyle.HighContrast
        )

        feedback?.let { (msg, ok) ->
            DsHintBanner(
                text = msg,
                icon = if (ok) DsRoundedIcons.Success else DsRoundedIcons.Warning,
                tone = if (ok) DsStatusTone.SUCCESS else DsStatusTone.DANGER,
                actionLabel = "关闭",
                onAction = { feedback = null }
            )
        }

        if (installRequestId != null) {
            DsHintBanner(
                text = "正在安装插件，可随时取消。",
                icon = DsRoundedIcons.Warning,
                tone = DsStatusTone.WARNING,
                actionLabel = "取消安装",
                onAction = {
                    scope.launch {
                        backend.cancelPluginInstall()
                            .onSuccess { feedback = "已取消插件安装" to true }
                            .onFailure { feedback = (it.message ?: "取消安装失败") to false }
                    }
                }
            )
        }

        DsSegmentedContent(
            selected = selectedTab,
            indexOf = { it },
            modifier = Modifier.fillMaxWidth(),
            label = "dsh_extensions_plugins_tab"
        ) { activeTab ->
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
        if (activeTab == 0) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                DsButton(
                    text = "安装插件",
                    leadingIcon = DsRoundedIcons.Download,
                    onClick = { showInstallDialog = true },
                    modifier = Modifier.weight(1f)
                )
                Box {
                    DsIconButton(
                        icon = DsRoundedIcons.More,
                        label = "更多操作",
                        onClick = { overflowOpen = true },
                    )
                    DsAnchoredPopup(expanded = overflowOpen, onDismissRequest = { overflowOpen = false }) {
                        DsActionItem(
                            text = { Text(if (marketLoading) "检查中…" else "检查更新") },
                            leadingIcon = { Icon(DsRoundedIcons.Search, null, tint = MaterialTheme.colorScheme.onSurfaceVariant) },
                            enabled = !loading && !marketLoading,
                            onClick = {
                                overflowOpen = false
                                checkUpdates()
                            },
                        )
                    }
                }
            }

            if (loading && bundles.isEmpty()) {
                DsLoadingRow("正在读取已安装插件…")
            } else if (bundles.isEmpty()) {
                DsEmptyState(
                    icon = DsRoundedIcons.Extensions,
                    title = "暂无可管理插件",
                    subtitle = "点击上方「安装插件」按 npm 包名或 Git 地址安装，或切换到「插件市场」浏览。"
                )
            } else {
                val installedThirdParty = remember(bundles) { bundles.filter { !it.optional && it.readOnlyReason == null } }
                val optionalOfficial = remember(bundles) { bundles.filter { it.optional } }
                val builtinReadOnly = remember(bundles) { bundles.filter { !it.optional && it.readOnlyReason != null } }
                var showBuiltinBundles by remember { mutableStateOf(false) }

                if (installedThirdParty.isNotEmpty()) {
                    Text("已安装插件", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    installedThirdParty.forEach { bundle ->
                        val connector = connectorAccounts[bundle.name]
                        DshBundleCard(
                            bundle = bundle,
                            busy = busyName == bundle.name,
                            connectorAccount = connector,
                            connectorBusy = connector != null && busyConnectorKey == connector.key,
                            onConnectorButton = { acc, btn -> handleConnectorButtonClick(acc, btn) },
                            onToggle = { next ->
                                scope.launch {
                                    busyName = bundle.name
                                    backend.setPluginBundleEnabled(bundle.name, next)
                                        .onSuccess { res ->
                                            val suffix = if (res.restartRequired) "（需重启引擎生效）" else ""
                                            feedback = if (res.applied) {
                                                "${if (next) "已启用" else "已停用"} ${bundle.displayTitle}$suffix" to true
                                            } else {
                                                (res.errorMessage ?: "操作被拒绝") to false
                                            }
                                            reloadInstalled()
                                        }
                                        .onFailure { feedback = (it.message ?: "切换插件失败") to false }
                                    busyName = null
                                }
                            },
                            onRemove = if (bundle.removable) { { confirmRemove = bundle } } else null,
                            latestVersion = marketVersions[bundle.name]?.takeIf { it.isNotBlank() && it != bundle.version },
                            onUpdate = { version ->
                                scope.launch {
                                    busyName = bundle.name
                                    backend.updatePluginBundle(bundle.name, version)
                                        .onSuccess { res ->
                                            val suffix = if (res.restartRequired) "（需重启引擎生效）" else ""
                                            feedback = if (res.applied) {
                                                "已更新 ${bundle.displayTitle} 到 v$version$suffix" to true
                                            } else {
                                                (res.errorMessage ?: "更新未生效") to false
                                            }
                                            reloadInstalled()
                                        }
                                        .onFailure { feedback = (it.message ?: "更新失败") to false }
                                    busyName = null
                                }
                            }
                        )
                    }
                }

                if (optionalOfficial.isNotEmpty()) {
                    Text("官方可选 / 实验性插件", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    optionalOfficial.forEach { bundle ->
                        val connector = connectorAccounts[bundle.name]
                        DshBundleCard(
                            bundle = bundle,
                            busy = busyName == bundle.name,
                            connectorAccount = connector,
                            connectorBusy = connector != null && busyConnectorKey == connector.key,
                            onConnectorButton = { acc, btn -> handleConnectorButtonClick(acc, btn) },
                            onToggle = { next ->
                                scope.launch {
                                    busyName = bundle.name
                                    backend.setPluginBundleEnabled(bundle.name, next)
                                        .onSuccess { res ->
                                            val suffix = if (res.restartRequired) "（需重启引擎生效）" else ""
                                            feedback = if (res.applied) {
                                                "${if (next) "已启用" else "已停用"} ${bundle.displayTitle}$suffix" to true
                                            } else {
                                                (res.errorMessage ?: "操作被拒绝") to false
                                            }
                                            reloadInstalled()
                                        }
                                        .onFailure { feedback = (it.message ?: "切换插件失败") to false }
                                    busyName = null
                                }
                            },
                            onRemove = null,
                            latestVersion = marketVersions[bundle.name]?.takeIf { it.isNotBlank() && it != bundle.version },
                            onUpdate = { version ->
                                scope.launch {
                                    busyName = bundle.name
                                    backend.updatePluginBundle(bundle.name, version)
                                        .onSuccess { res ->
                                            val suffix = if (res.restartRequired) "（需重启引擎生效）" else ""
                                            feedback = if (res.applied) {
                                                "已更新 ${bundle.displayTitle} 到 v$version$suffix" to true
                                            } else {
                                                (res.errorMessage ?: "更新未生效") to false
                                            }
                                            reloadInstalled()
                                        }
                                        .onFailure { feedback = (it.message ?: "更新失败") to false }
                                    busyName = null
                                }
                            }
                        )
                    }
                }

                if (builtinReadOnly.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                        DsGroupedCard {
                            DsDisclosureHeader(
                                title = "内置核心组件（${builtinReadOnly.size}，只读）",
                                expanded = showBuiltinBundles,
                                onToggle = { showBuiltinBundles = !showBuiltinBundles }
                            )
                        }
                        DsExpandableContent(expanded = showBuiltinBundles) {
                            Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                                builtinReadOnly.forEach { bundle ->
                                    DshBundleCard(
                                        bundle = bundle,
                                        busy = false,
                                        onToggle = {},
                                        onRemove = null
                                    )
                                }
                            }
                        }
                    }
                }

                if (pluginEntries.isNotEmpty()) {
                    Text("运行时插件条目", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    SettingsContentCard {
                        pluginEntries.forEachIndexed { index, entry ->
                            if (index > 0) DsHairlineDivider()
                            val entryBusy = busyEntryId == entry.entryId
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        entry.moduleName?.takeIf { it.isNotBlank() } ?: entry.entryId,
                                        style = AgclioDesign.typography.rowTitle,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    entry.rowId?.takeIf { it.isNotBlank() && it != entry.entryId }?.let { row ->
                                        Text(
                                            row,
                                            style = AgclioDesign.typography.rowSubtitle.copy(fontFamily = FontFamily.Monospace),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    entry.phase?.takeIf { it.isNotBlank() }?.let { phase ->
                                        Text(
                                            phase,
                                            style = AgclioDesign.typography.rowSubtitle,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    entry.diagnostic?.takeIf { it.isNotBlank() }?.let { diagnostic ->
                                        Text(
                                            diagnostic,
                                            style = AgclioDesign.typography.rowSubtitle,
                                            color = AppColors.danger
                                        )
                                    }
                                }
                                DsSwitch(
                                    checked = entry.enabled,
                                    enabled = !entryBusy && busyName == null,
                                    onCheckedChange = { next ->
                                        scope.launch {
                                            busyEntryId = entry.entryId
                                            backend.setPluginEntryEnabled(entry.entryId, next)
                                                .onSuccess { res ->
                                                    val suffix = if (res.restartRequired) "（需重启引擎生效）" else ""
                                                    feedback = if (res.applied) {
                                                        "${if (next) "已启用" else "已停用"} ${entry.moduleName ?: entry.entryId}$suffix" to true
                                                    } else {
                                                        (res.errorMessage ?: "操作被拒绝") to false
                                                    }
                                                    reloadInstalled()
                                                }
                                                .onFailure { feedback = (it.message ?: "切换插件条目失败") to false }
                                            busyEntryId = null
                                        }
                                    }
                                )
                            }
                        }
                    }
                }
            }
        } else {
            DshPluginMarketTab(
                marketQuery = marketQuery,
                onMarketQueryChange = { marketQuery = it },
                marketLoading = marketLoading,
                marketIndexes = marketIndexes,
                marketPlugins = marketPlugins,
                busyName = busyName,
                onSearch = { reloadMarket(query = marketQuery) },
                onInstallPlugin = { plugin ->
                    scope.launch {
                        busyName = plugin.name
                        backend.installPluginBundle(
                            spec = plugin.installSpec,
                            enabled = true,
                            registry = plugin.installRegistry ?: registries.mirror
                        ).onSuccess { res ->
                            feedback = if (res.applied) {
                                "已安装并启用 ${plugin.displayTitle}" to true
                            } else {
                                (res.errorMessage ?: "安装未生效") to false
                            }
                            reloadInstalled()
                            reloadMarket()
                        }.onFailure { feedback = (it.message ?: "安装失败") to false }
                        busyName = null
                    }
                },
                onUpdatePlugin = { plugin, updateTarget ->
                    scope.launch {
                        busyName = plugin.name
                        backend.updatePluginBundle(plugin.name, updateTarget)
                            .onSuccess { res ->
                                val suffix = if (res.restartRequired) "（需重启引擎生效）" else ""
                                feedback = if (res.applied) {
                                    "已更新 ${plugin.displayTitle} 到 v$updateTarget$suffix" to true
                                } else {
                                    (res.errorMessage ?: "更新未生效") to false
                                }
                                reloadInstalled()
                                reloadMarket()
                            }
                            .onFailure { feedback = (it.message ?: "更新失败") to false }
                        busyName = null
                    }
                }
            )
        }
            }
        }
    }

    if (showInstallDialog) {
        DshInstallPluginDialog(
            registries = registries,
            onDismiss = { showInstallDialog = false },
            onInstall = { spec, registry ->
                showInstallDialog = false
                scope.launch {
                    busyName = spec
                    feedback = "正在安装 $spec，请稍候…" to true
                    backend.installPluginBundle(spec = spec, enabled = true, registry = registry)
                        .onSuccess { res ->
                            feedback = if (res.applied) {
                                "已安装并启用 $spec" to true
                            } else {
                                (res.errorMessage ?: "安装失败") to false
                            }
                            reloadInstalled()
                        }
                        .onFailure { feedback = (it.message ?: "安装失败") to false }
                    busyName = null
                }
            }
        )
    }

    confirmRemove?.let { target ->
        DsConfirmDialog(
            title = "卸载插件",
            message = "确定要卸载「${target.displayTitle}」（${target.name}）吗？",
            confirmLabel = "卸载",
            dismissLabel = "取消",
            destructive = true,
            onConfirm = {
                confirmRemove = null
                scope.launch {
                    busyName = target.name
                    backend.removePluginBundle(target.name)
                        .onSuccess { res ->
                            feedback = if (res.applied) "已卸载 ${target.displayTitle}" to true
                            else (res.errorMessage ?: "卸载失败") to false
                            reloadInstalled()
                        }
                        .onFailure { feedback = (it.message ?: "卸载失败") to false }
                    busyName = null
                }
            },
            onDismiss = { confirmRemove = null }
        )
    }

    confirmConnectorAction?.let { (account, button) ->
        DsConfirmDialog(
            title = button.confirmTitle?.takeIf { it.isNotBlank() } ?: button.label,
            message = button.confirmBody?.takeIf { it.isNotBlank() },
            confirmLabel = button.confirmLabel?.takeIf { it.isNotBlank() } ?: "确认",
            dismissLabel = "取消",
            onConfirm = {
                confirmConnectorAction = null
                runConnectorButton(account, button)
            },
            onDismiss = { confirmConnectorAction = null }
        )
    }
}
