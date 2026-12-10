package ai.antigem.ui.settings

import ai.antigem.data.agent.agy.AgyMarketplacePlugin
import ai.antigem.data.agent.agy.AgyNativePluginManager
import ai.antigem.data.agent.agy.AgyNativePluginSnapshot
import ai.antigem.data.agent.agy.AgyPluginMarketplace
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.designsystem.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.decode.SvgDecoder
import coil.request.ImageRequest
import kotlin.math.abs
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
    var installFromGitHub by remember(runtime.id) { mutableStateOf(false) }
    var installFeedback by remember(runtime.id) { mutableStateOf(false) }
    var name by remember(runtime.id) { mutableStateOf("") }
    var marketplace by remember(runtime.id) { mutableStateOf(AgyPluginMarketplace.GOOGLE) }
    var pending by remember(runtime.id) { mutableStateOf<Pair<String, String>?>(null) }

    // Official cloud marketplace catalog state
    var browseMarketplace by remember { mutableStateOf(AgyPluginMarketplace.GOOGLE) }
    var searchQuery by remember { mutableStateOf("") }
    var catalogs by remember {
        mutableStateOf(
            AgyPluginMarketplace.entries.mapNotNull { market ->
                manager.cachedMarketplaceCatalog(market)?.let { market to it }
            }.toMap()
        )
    }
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
        catalogLoading = true
        catalogError = null
        try {
            val fetched = manager.fetchMarketplaceCatalog(browseMarketplace, forceRefresh = catalogRefresh > 0)
            catalogs = catalogs + (browseMarketplace to fetched)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (catalogs[browseMarketplace].isNullOrEmpty()) {
                catalogError = failure.message ?: "加载官方插件市场失败。"
            }
        } finally {
            catalogLoading = false
        }
    }

    val canRunLocalCli = !ai.antigem.data.preferences.AuthPreferences.currentRemoteMode &&
        runtime.isInstalled && runtime.supportsStdio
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
            .padding(horizontal = SettingsDesign.PageGutter, vertical = SettingsDesign.GroupSpacing),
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
        error?.let {
            DsHintBanner(
                text = it,
                tone = DsStatusTone.DANGER,
                actionLabel = "重试",
                onAction = { if (!busy) perform { manager.inspect() } }
            )
        }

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
                    val zhName = AgentCatalogText.name(item.displayName).lowercase()
                    val zhDesc = AgentCatalogText.description(item.description).lowercase()
                    val zhCat = item.category?.let { AgentCatalogText.category(it).lowercase() }.orEmpty()
                    item.displayName.lowercase().contains(query) ||
                        zhName.contains(query) ||
                        item.name.lowercase().contains(query) ||
                        item.description.lowercase().contains(query) ||
                        zhDesc.contains(query) ||
                        zhCat.contains(query) ||
                        (item.author?.lowercase()?.contains(query) == true) ||
                        item.keywords.any { it.lowercase().contains(query) }
                }
            }

            if (catalogLoading && currentList.isEmpty()) {
                DsLoadingRow(label = "正在拉取 Google 官方插件市场…")
            }
            catalogError?.let { msg ->
                DsHintBanner(
                    text = msg,
                    tone = DsStatusTone.WARNING,
                    actionLabel = "重试",
                    onAction = { if (!catalogLoading) catalogRefresh++ }
                )
            }

            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 8.dp),
                verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)
            ) {
                if (!catalogLoading && catalogError == null && filtered.isEmpty()) {
                    item(key = "empty") {
                        DsEmptyState(
                            icon = DsRoundedIcons.Skills,
                            title = if (query.isNotEmpty()) "未找到匹配的插件" else "暂无可用插件",
                            kind = DsEmptyStateKind.INLINE
                        )
                    }
                }

                itemsIndexed(
                    items = filtered,
                    key = { index, item -> "${browseMarketplace.name}_${item.name}_$index" }
                ) { _, item ->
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
                                AgyPluginLogo(
                                    displayName = item.displayName,
                                    logoUrl = item.logoUrl
                                )
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    val localizedTitle = AgentCatalogText.name(item.displayName)
                                    Text(
                                        text = localizedTitle,
                                        style = AntiGemDesign.typography.rowTitle,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    val subtitle = listOfNotNull(
                                        item.category?.let { AgentCatalogText.category(it) },
                                        item.author,
                                        item.version?.let { "v$it" },
                                        item.name.takeIf { it != localizedTitle && it != item.displayName }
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
                                        enabled = !busy && (snapshot != null || canRunLocalCli),
                                        onClick = { confirmMarketplacePlugin = item }
                                    )
                                }
                            }
                            if (item.description.isNotBlank()) {
                                Text(
                                    text = AgentCatalogText.description(item.description),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 3,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }

                item(key = "actions") {
                    DsSettingsGroup(3) { index ->
                        when (index) {
                            0 -> DsSettingsRow(
                                title = "从 GitHub / 仓库安装",
                                subtitle = "自定义插件仓库链接或 owner/repo",
                                icon = DsRoundedIcons.Add,
                                enabled = !busy && (snapshot != null || canRunLocalCli),
                                showChevron = true,
                                onClick = { installFromGitHub = true }
                            )
                            1 -> DsSettingsRow(
                                title = "按官方名称手动安装",
                                icon = DsRoundedIcons.Add,
                                enabled = !busy && (snapshot != null || canRunLocalCli),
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
                }
            }
        } else {
            Column(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .navigationBarsPadding(),
                verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)
            ) {
            DsHintBanner(text = "使用 AGY 官方插件管理。插件中的自定义 Agent 可能增加额度消耗；建议优先使用内置 Agent、Rules 和 Skills。")
            DsSettingsGroup(1) {
                DsSettingsRow(
                    title = "安装原生反馈插件",
                    subtitle = "仅观察本应用启动的 AGY 会话 · 不添加 Agent 或 MCP",
                    icon = DsRoundedIcons.Add,
                    enabled = !busy && snapshot != null &&
                        runtime.identity.type == ai.antigem.data.local.RuntimeEnvironmentType.TERMUX &&
                        snapshot?.plugins?.none { it.name == ai.antigem.data.local.AgyNativeFeedbackLease.PLUGIN_NAME } == true,
                    onClick = { installFeedback = true }
                )
            }
            snapshot?.plugins?.let { plugins ->
                if (!busy && plugins.isEmpty()) DsEmptyState(
                    icon = DsRoundedIcons.Skills,
                    title = "未安装插件",
                    kind = DsEmptyStateKind.INLINE
                )
                val catalogByName = remember(catalogs) {
                    catalogs.values.flatten().associateBy { it.name }
                }
                plugins.forEach { plugin ->
                    val meta = catalogByName[plugin.name]
                    val title = meta?.let { AgentCatalogText.name(it.displayName) } ?: AgentCatalogText.name(plugin.name)
                    DsGroupedCard {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                AgyPluginLogo(
                                    displayName = title,
                                    logoUrl = meta?.logoUrl ?: CatalogLogoResolver.resolve(plugin.name, emptyMap()),
                                    fallbackSeed = plugin.name
                                )
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(title, style = AntiGemDesign.typography.rowTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    val details = listOfNotNull(plugin.name.takeIf { it != title }, plugin.version, plugin.source).joinToString(" · ")
                                    if (details.isNotBlank()) Text(
                                        details,
                                        style = AntiGemDesign.typography.rowSubtitle,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                DsStatusPill(
                                    label = when (plugin.enabled) {
                                        true -> "已启用"
                                        false -> "已停用"
                                        null -> "状态未知"
                                    },
                                    tone = if (plugin.enabled == true) DsStatusTone.SUCCESS else DsStatusTone.NEUTRAL
                                )
                            }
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
    }

    confirmMarketplacePlugin?.let { item ->
        DsConfirmDialog(
            title = "安装 ${AgentCatalogText.name(item.displayName)}？",
            message = "将通过官方 CLI 安装 ${item.name}@${item.marketplace.source}。插件可能包含 MCP 服务、Skills、Rules 或 Hooks，请确认来源可信。",
            confirmLabel = "安装",
            dismissLabel = "取消",
            confirmEnabled = !busy,
            onDismiss = { confirmMarketplacePlugin = null },
            onConfirm = {
                val targetRuntimeId = snapshot?.runtimeId ?: runtime.id
                confirmMarketplacePlugin = null
                installingPluginName = item.name
                perform { manager.installOfficial(targetRuntimeId, item.name, item.marketplace) }
            }
        )
    }

    if (installFromGitHub) {
        AgyGitHubPluginDialog(
            accent = ai.antigem.theme.AppColors.primary,
            onInstalled = { perform { manager.inspect() } },
            onDismiss = { installFromGitHub = false }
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
            val targetRuntimeId = snapshot?.runtimeId ?: runtime.id
            val target = name.trim()
            val source = marketplace
            install = false
            installingPluginName = target
            perform { manager.installOfficial(targetRuntimeId, target, source) }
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

private val AGY_FALLBACK_PALETTE = listOf(
    Color(0xFF4285F4),
    Color(0xFF34A853),
    Color(0xFFEA4335),
    Color(0xFFFBBC04),
    Color(0xFF7C4DFF),
    Color(0xFF00ACC1),
    Color(0xFFFF7043),
    Color(0xFF5C6BC0),
)

internal fun catalogAccentColor(seed: String): Color =
    AGY_FALLBACK_PALETTE[(seed.lowercase().hashCode() and Int.MAX_VALUE) % AGY_FALLBACK_PALETTE.size]

@Composable
internal fun AgyPluginLogo(displayName: String, logoUrl: String?, fallbackSeed: String = displayName) {
    val context = LocalContext.current
    val cleanUrl = logoUrl?.trim()?.takeIf { it.isNotEmpty() }
    val accent = remember(fallbackSeed) { catalogAccentColor(fallbackSeed) }
    var loadFailed by remember(cleanUrl) { mutableStateOf(false) }
    val bg = if (cleanUrl != null && !loadFailed) {
        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f)
    } else {
        accent.copy(alpha = 0.14f)
    }
    Box(
        modifier = Modifier
            .size(38.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(bg),
        contentAlignment = Alignment.Center
    ) {
        if (cleanUrl != null && !loadFailed) {
            val request = remember(context, cleanUrl) {
                ImageRequest.Builder(context)
                    .data(cleanUrl)
                    .decoderFactory(SvgDecoder.Factory())
                    .crossfade(false)
                    .build()
            }
            AsyncImage(
                model = request,
                contentDescription = displayName,
                contentScale = ContentScale.Fit,
                onError = { loadFailed = true },
                modifier = Modifier.size(26.dp).clip(RoundedCornerShape(6.dp))
            )
        } else {
            val initial = displayName.trim().firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "A"
            Text(
                text = initial,
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                color = accent
            )
        }
    }
}
