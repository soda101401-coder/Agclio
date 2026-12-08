package ai.antigem.ui.settings

import androidx.compose.ui.text.font.FontWeight
import ai.antigem.data.agent.agy.AgyMarketplacePlugin
import ai.antigem.data.agent.agy.AgyNativePluginManager
import ai.antigem.data.agent.agy.AgyNativePluginSnapshot
import ai.antigem.data.agent.agy.AgyPluginMarketplace
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.designsystem.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun AgyNativePluginsScreen() {
    val context = LocalContext.current
    val uri = LocalUriHandler.current
    val manager = remember(context) { AgyNativePluginManager(context) }
    val scope = rememberCoroutineScope()
    val runtime by remember(context) { ai.antigem.data.local.RuntimeEnvironments.observeCurrent(context) }
        .collectAsState(initial = ai.antigem.data.local.RuntimeEnvironments.current(context))
    var selectedTab by remember { mutableIntStateOf(0) } // 0: 插件市场, 1: 已安装
    var snapshot by remember(runtime.id) { mutableStateOf<AgyNativePluginSnapshot?>(null) }
    val pageOperation = rememberSettingsOperation(runtime.id)
    val busy by pageOperation.busy
    var error by remember(runtime.id) { mutableStateOf<String?>(null) }
    var install by remember(runtime.id) { mutableStateOf(false) }
    var installFeedback by remember(runtime.id) { mutableStateOf(false) }
    var name by remember(runtime.id) { mutableStateOf("") }
    var marketplace by remember(runtime.id) { mutableStateOf(AgyPluginMarketplace.GOOGLE) }
    var pending by remember(runtime.id) { mutableStateOf<Pair<String, String>?>(null) }

    // Official cloud marketplace catalog state
    var browseMarketplace by remember { mutableStateOf(AgyPluginMarketplace.GOOGLE) }
    var searchQuery by remember { mutableStateOf("") }
    var catalogs by remember { mutableStateOf<Map<AgyPluginMarketplace, List<AgyMarketplacePlugin>>>(emptyMap()) }
    var catalogLoading by remember { mutableStateOf(false) }
    var catalogError by remember { mutableStateOf<String?>(null) }
    var catalogRefresh by remember { mutableIntStateOf(0) }
    var confirmMarketplacePlugin by remember(runtime.id) { mutableStateOf<AgyMarketplacePlugin?>(null) }
    var installingPluginName by remember(runtime.id) { mutableStateOf<String?>(null) }

    fun perform(operation: suspend () -> AgyNativePluginSnapshot) {
        val expected = runtime.id
        scope.launch {
            pageOperation.run {
                error = null
                try {
                    val result = operation()
                    if (result.runtimeId == expected) snapshot = result
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    error = failure.message ?: "AGY 插件操作失败。"
                } finally {
                    installingPluginName = null
                }
            }
        }
    }

    LaunchedEffect(runtime.id) { perform { manager.inspect() } }

    LaunchedEffect(browseMarketplace, catalogRefresh) {
        if (catalogRefresh == 0 && catalogs[browseMarketplace] != null) return@LaunchedEffect
        catalogLoading = true
        catalogError = null
        try {
            val fetched = manager.fetchMarketplaceCatalog(browseMarketplace)
            catalogs = catalogs + (browseMarketplace to fetched)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            catalogError = failure.message ?: "加载官方插件市场失败。"
        } finally {
            catalogLoading = false
        }
    }

    val installedByName = remember(snapshot) {
        snapshot?.plugins.orEmpty().associateBy { it.name }
    }
    val installedCount = snapshot?.plugins?.size
    val tabOptions = remember(installedCount) {
        listOf(
            DsSegmentOption(0, "插件市场"),
            DsSegmentOption(1, if (installedCount != null) "已安装 ($installedCount)" else "已安装")
        )
    }
    val marketplaceOptions = remember {
        listOf(
            DsSegmentOption(AgyPluginMarketplace.GOOGLE, "Google 官方"),
            DsSegmentOption(AgyPluginMarketplace.PARTNER, "合作伙伴")
        )
    }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .padding(SettingsDesign.PageGutter),
        verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)
    ) {
        DsSlidingSelector(
            options = tabOptions,
            selected = selectedTab,
            onSelect = { selectedTab = it },
            equalWidth = true,
            style = DsSlidingSelectorStyle.HighContrast,
            modifier = Modifier.fillMaxWidth()
        )

        if (busy) DsLoadingRow(
            label = installingPluginName?.let { "正在安装 $it…" } ?: "正在同步 AGY CLI…"
        )
        error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }

        if (selectedTab == 0) {
            DsSlidingSelector(
                options = marketplaceOptions,
                selected = browseMarketplace,
                onSelect = { browseMarketplace = it },
                equalWidth = true,
                size = DsSlidingSelectorSize.Compact,
                modifier = Modifier.fillMaxWidth()
            )
            DsTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                label = "搜索官方插件",
                placeholder = "按名称、功能或关键词筛选…",
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            val currentList = catalogs[browseMarketplace].orEmpty()
            val query = searchQuery.trim().lowercase()
            val filtered = remember(currentList, query) {
                if (query.isEmpty()) currentList
                else currentList.filter { item ->
                    item.displayName.lowercase().contains(query) ||
                        item.name.lowercase().contains(query) ||
                        item.description.lowercase().contains(query) ||
                        (item.author?.lowercase()?.contains(query) == true) ||
                        item.keywords.any { it.lowercase().contains(query) }
                }
            }

            if (catalogLoading && currentList.isEmpty()) {
                DsLoadingRow(label = "正在拉取 Google 官方插件市场…")
            }
            catalogError?.let { msg ->
                DsHintBanner(text = msg, tone = DsStatusTone.WARNING)
                DsButton(
                    text = "重新加载市场目录",
                    kind = DsButtonKind.SECONDARY,
                    enabled = !catalogLoading,
                    onClick = { catalogRefresh++ }
                )
            }

            if (!catalogLoading && catalogError == null && filtered.isEmpty()) {
                DsEmptyState(
                    icon = DsRoundedIcons.Skills,
                    title = if (query.isNotEmpty()) "未找到匹配的插件" else "暂无可用插件",
                    kind = DsEmptyStateKind.INLINE
                )
            }

            filtered.forEach { item ->
                val installedPlugin = installedByName[item.name]
                val isInstallingThis = busy && installingPluginName == item.name
                DsGroupedCard {
                    Column(
                        Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            AgyPluginIcon(
                                displayName = item.displayName,
                                logoUrl = item.logoUrl
                            )
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = item.displayName,
                                    style = AntiGemDesign.typography.rowTitle,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                val subtitle = listOfNotNull(
                                    item.author,
                                    item.version?.let { "v$it" },
                                    item.name.takeIf { it != item.displayName }
                                ).joinToString(" · ")
                                if (subtitle.isNotBlank()) {
                                    Text(
                                        text = subtitle,
                                        style = AntiGemDesign.typography.rowSubtitle,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                            if (installedPlugin != null) {
                                DsStatusPill(
                                    label = if (installedPlugin.enabled == false) "已停用" else "已安装",
                                    tone = if (installedPlugin.enabled == false) DsStatusTone.NEUTRAL else DsStatusTone.SUCCESS
                                )
                            } else {
                                DsButton(
                                    text = if (isInstallingThis) "安装中" else "安装",
                                    kind = DsButtonKind.SECONDARY,
                                    size = ai.antigem.ui.designsystem.DsButtonSize.COMPACT,
                                    enabled = !busy && snapshot != null,
                                    onClick = { confirmMarketplacePlugin = item }
                                )
                            }
                        }
                        if (item.description.isNotBlank()) {
                            Text(
                                text = item.description,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            DsSettingsGroup(3) { index ->
                when (index) {
                    0 -> DsSettingsRow(
                        title = "刷新市场目录",
                        icon = DsRoundedIcons.Refresh,
                        enabled = !catalogLoading,
                        trailingText = currentList.takeIf { it.isNotEmpty() }?.size?.toString(),
                        onClick = { catalogRefresh++ }
                    )
                    1 -> DsSettingsRow(
                        title = "按名称手动安装",
                        icon = DsRoundedIcons.Add,
                        enabled = !busy && snapshot != null,
                        showChevron = true,
                        onClick = { name = ""; marketplace = browseMarketplace; install = true }
                    )
                    else -> DsSettingsRow(
                        title = "查看官方网页目录",
                        icon = DsRoundedIcons.External,
                        onClick = { uri.openUri("https://antigravity.google/docs/marketplace/") }
                    )
                }
            }
        } else {
            DsHintBanner(text = "使用 AGY 官方插件管理。插件中的自定义 Agent 可能增加额度消耗；建议优先使用内置 Agent、Rules 和 Skills。")
            DsSettingsGroup(2) { index ->
                when (index) {
                    0 -> DsSettingsRow(
                        title = "刷新已安装插件",
                        icon = DsRoundedIcons.Refresh,
                        enabled = !busy,
                        trailingText = snapshot?.plugins?.size?.toString(),
                        onClick = { perform { manager.inspect() } }
                    )
                    else -> DsSettingsRow(
                        title = "安装原生反馈插件",
                        subtitle = "仅观察本应用启动的 AGY 会话 · 不添加 Agent 或 MCP",
                        icon = DsRoundedIcons.Add,
                        enabled = !busy && snapshot != null &&
                            runtime.identity.type == ai.antigem.data.local.RuntimeEnvironmentType.TERMUX &&
                            snapshot?.plugins?.none { it.name == ai.antigem.data.local.AgyNativeFeedbackLease.PLUGIN_NAME } == true,
                        onClick = { installFeedback = true }
                    )
                }
            }
            snapshot?.plugins?.let { plugins ->
                if (!busy && plugins.isEmpty()) DsEmptyState(
                    icon = DsRoundedIcons.Skills,
                    title = "未安装插件",
                    kind = DsEmptyStateKind.INLINE
                )
                plugins.forEach { plugin ->
                    DsGroupedCard {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(plugin.name, style = MaterialTheme.typography.titleMedium)
                            val details = listOfNotNull(plugin.version, plugin.source).joinToString(" · ")
                            if (details.isNotBlank()) Text(details, style = MaterialTheme.typography.bodySmall)
                            DsStatusPill(
                                label = when (plugin.enabled) {
                                    true -> "已启用"
                                    false -> "已停用"
                                    null -> "状态未知"
                                },
                                tone = if (plugin.enabled == true) DsStatusTone.SUCCESS else DsStatusTone.NEUTRAL
                            )
                            plugin.components.filterValues { it.isNotEmpty() }.forEach { (kind, names) ->
                                Text("$kind · ${names.size}", style = MaterialTheme.typography.labelLarge)
                                Text(names.joinToString("、"), style = MaterialTheme.typography.bodySmall)
                            }
                            DsActionGroup(actions = buildList {
                                add(DsAction("卸载", { pending = plugin.name to "uninstall" }, DsButtonKind.TEXT, enabled = !busy))
                                plugin.enabled?.let { enabled ->
                                    add(DsAction(
                                        if (enabled) "停用" else "启用",
                                        { pending = plugin.name to if (enabled) "disable" else "enable" },
                                        enabled = !busy
                                    ))
                                }
                            })
                        }
                    }
                }
            }
            DsHintBanner(text = "本页管理 CLI 已安装插件。独立 Skills、Rules、Hooks 在扩展管理另一页编辑；实际加载和任务面板仍由 AGY CLI 确认。")
        }
    }

    confirmMarketplacePlugin?.let { item ->
        DsConfirmDialog(
            title = "安装 ${item.displayName}？",
            message = "将通过官方 CLI 安装 ${item.name}@${item.marketplace.source}。插件可能包含 MCP 服务、Skills、Rules 或 Hooks，请确认来源可信。",
            confirmLabel = "安装",
            dismissLabel = "取消",
            confirmEnabled = !busy,
            onDismiss = { confirmMarketplacePlugin = null },
            onConfirm = {
                val before = snapshot
                confirmMarketplacePlugin = null
                if (before != null) {
                    installingPluginName = item.name
                    perform { manager.installOfficial(before, item.name, item.marketplace) }
                }
            }
        )
    }

    if (installFeedback) DsConfirmDialog(
        title = "启用 AGY 生命周期反馈？",
        message = "通过官方 CLI 安装仅含观察 Hooks 的本地插件。只记录本应用新启动进程的生命周期、步骤、工具名称及错误，不修改现有 Hooks，不注入提示或权限。可在此停用或卸载。",
        confirmLabel = "安装",
        dismissLabel = "取消",
        confirmEnabled = !busy,
        onDismiss = { installFeedback = false },
        onConfirm = {
            val before = snapshot
            installFeedback = false
            if (before != null) perform { manager.installFeedback(before) }
        }
    )

    if (install) DsConfirmDialog(
        title = if (marketplace == AgyPluginMarketplace.GOOGLE) "安装 Google 官方插件" else "安装合作伙伴插件",
        message = "从 ${marketplace.source} 安装。插件可能包含可执行 Hooks、MCP 服务及额外 Agent，请先核对来源和权限。",
        confirmLabel = "安装",
        dismissLabel = "取消",
        confirmEnabled = !busy && AgyNativePluginManager.validName(name.trim()),
        onDismiss = { install = false },
        onConfirm = {
            val before = snapshot
            val target = name.trim()
            val source = marketplace
            install = false
            if (before != null) {
                installingPluginName = target
                perform { manager.installOfficial(before, target, source) }
            }
        },
        content = {
            DsTextField(
                value = name,
                onValueChange = { name = it },
                label = "官方插件名称",
                placeholder = "例如 google-cloud-developer",
                colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor())
            )
        }
    )

    pending?.let { (target, action) ->
        DsConfirmDialog(
            title = when (action) {
                "enable" -> "启用 $target？"
                "disable" -> "停用 $target？"
                else -> "卸载 $target？"
            },
            message = if (action == "enable") "启用插件可能增加工具和自定义 Agent 的额度消耗。" else "由 AGY CLI 修改原生插件配置。",
            confirmLabel = when (action) {
                "enable" -> "启用"
                "disable" -> "停用"
                else -> "卸载"
            },
            dismissLabel = "取消",
            destructive = action == "uninstall",
            confirmEnabled = !busy,
            onDismiss = { pending = null },
            onConfirm = {
                val before = snapshot
                pending = null
                if (before != null) perform { manager.change(before, target, action) }
            }
        )
    }
}

private val AgyPluginAccentPalette = listOf(
    androidx.compose.ui.graphics.Color(0xFF4285F4),
    androidx.compose.ui.graphics.Color(0xFF34A853),
    androidx.compose.ui.graphics.Color(0xFFFBBC05),
    androidx.compose.ui.graphics.Color(0xFFEA4335),
    androidx.compose.ui.graphics.Color(0xFF8B5CF6),
    androidx.compose.ui.graphics.Color(0xFF0EA5E9),
    androidx.compose.ui.graphics.Color(0xFF14B8A6),
    androidx.compose.ui.graphics.Color(0xFFF97316)
)

@Composable
private fun AgyPluginIcon(displayName: String, logoUrl: String?) {
    val cleanUrl = logoUrl?.trim()?.takeIf { it.isNotEmpty() }
    var loadFailed by remember(cleanUrl) { mutableStateOf(false) }
    val accent = remember(displayName) {
        val idx = (displayName.hashCode() and 0x7FFFFFFF) % AgyPluginAccentPalette.size
        AgyPluginAccentPalette[idx]
    }
    val showFallback = cleanUrl == null || loadFailed
    Box(
        modifier = Modifier
            .size(38.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(
                if (showFallback) accent.copy(alpha = 0.14f)
                else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f)
            ),
        contentAlignment = Alignment.Center
    ) {
        if (!showFallback) {
            AsyncImage(
                model = cleanUrl,
                contentDescription = displayName,
                contentScale = ContentScale.Fit,
                onError = { loadFailed = true },
                modifier = Modifier.size(26.dp).clip(RoundedCornerShape(6.dp))
            )
        } else {
            val initial = displayName.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "P"
            Text(
                text = initial,
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                color = accent
            )
        }
    }
}
