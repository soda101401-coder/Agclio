package ai.antigem.ui.claude

import ai.antigem.core.resources.R
import ai.antigem.data.agent.agy.AgyNativePluginManager
import ai.antigem.data.agent.claude.ClaudePluginAction
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsSearchField
import ai.antigem.ui.designsystem.DsSegmentedContent
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.LocalPageHeaderHeight
import ai.antigem.ui.settings.AgentCatalogText
import ai.antigem.ui.settings.AgyPluginLogo
import ai.antigem.ui.settings.CatalogLogoResolver
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.SettingsDesign
import ai.antigem.ui.settings.SettingsSection
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

// ======================================================================== Plugins

@Composable
internal fun PluginsPage(deps: ClaudeSettingsDeps) {
    val catalogText = AgentCatalogText.current()
    val data by deps.config.plugins.collectAsStateWithLifecycle()
    val pluginsError by deps.config.pluginsError.collectAsStateWithLifecycle()
    val ops by deps.config.pluginOps.collectAsStateWithLifecycle()
    var tab by remember { mutableIntStateOf(0) }
    var query by remember { mutableStateOf("") }
    var marketSource by remember { mutableStateOf("") }
    var addingMarket by remember { mutableStateOf<String?>(null) }
    var expandedInstalled by remember { mutableStateOf<String?>(null) }
    // Marketplaces tab: the marketplace whose plugins are shown under it, and the filter of that list
    var expandedMarket by remember { mutableStateOf<String?>(null) }
    var pendingUninstall by remember { mutableStateOf<Triple<String, String?, String>?>(null) }
    var pendingRemoveMarket by remember { mutableStateOf<String?>(null) }
    var marketQuery by remember { mutableStateOf("") }
    var namesBeforeAdd by remember { mutableStateOf<Set<String>>(emptySet()) }
    var scrollToMarket by remember { mutableStateOf<String?>(null) }
    // a repository Claude couldn't add as a marketplace: offer the "Set up with AI" request (the CLI's error is a toast)
    var aiSetup by remember { mutableStateOf<String?>(null) }
    var lastFailed by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    val pluginManager = remember(context) { AgyNativePluginManager(context) }
    var officialLogos by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    LaunchedEffect(pluginManager) {
        officialLogos = runCatching { pluginManager.loadOfficialLogoMap() }.getOrDefault(emptyMap())
    }
    LaunchedEffect(Unit) { deps.config.loadPlugins() }
    // the field empties once the marketplace add has finished, and the marketplace just added opens with its
    // plugins (the list is reloaded before the action ends), so they can be installed right there
    LaunchedEffect(ops) {
        addingMarket?.let { src ->
            if (src !in ops) {
                val markets = data?.marketplaces.orEmpty()
                val added = markets.firstOrNull { it.name !in namesBeforeAdd } ?: markets.firstOrNull { sameMarketSource(it, src) }
                added?.let { expandedMarket = it.name; marketQuery = ""; scrollToMarket = it.name }
                if (added == null) { aiSetup = src; lastFailed = src } else lastFailed = null
                addingMarket = null
                marketSource = ""
            }
        }
    }

    // the catalog has thousands of plugins: search once typing pauses, off the main thread
    val available = data?.plugins?.available.orEmpty()
    val searchIndex = remember(available, catalogText) {
        available.map { p ->
            val zhName = catalogText.name(p.name)
            val zhDesc = catalogText.description(p.description)
            val zhCat = p.category?.let { catalogText.category(it) }.orEmpty()
            "${p.name}\n$zhName\n${p.description}\n$zhDesc\n${p.category.orEmpty()}\n$zhCat".lowercase()
        }
    }
    var results by remember { mutableStateOf(available) }
    var searching by remember { mutableStateOf(false) }
    LaunchedEffect(query, available, searchIndex) {
        searching = true
        if (query.isNotBlank()) kotlinx.coroutines.delay(300)
        val q = query.trim().lowercase()
        results = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            if (q.isEmpty()) available else available.filterIndexed { i, _ -> searchIndex[i].contains(q) }
        }
        searching = false
    }

    val installedLabel = stringResource(R.string.claude_settings_screen_installed)
    val discoverLabel = stringResource(R.string.agclio_claude_plugins_tab_discover)
    val marketplacesLabel = stringResource(R.string.agclio_claude_plugins_tab_marketplaces)
    Column(Modifier.fillMaxSize().padding(top = LocalPageHeaderHeight.current)) {
        ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector(
            options = remember(installedLabel, discoverLabel, marketplacesLabel) {
                listOf(
                    ai.antigem.ui.designsystem.DsSegmentOption(0, installedLabel),
                    ai.antigem.ui.designsystem.DsSegmentOption(1, discoverLabel),
                    ai.antigem.ui.designsystem.DsSegmentOption(2, marketplacesLabel)
                )
            },
            selected = tab,
            onSelect = { tab = it },
            modifier = Modifier.padding(horizontal = SettingsDesign.PageGutter, vertical = AgclioDesign.spacing.sm),
            textStyle = AgclioDesign.typography.rowSubtitle
        )
        val d = data
        if (d == null || pluginsError != null) {
            Box(Modifier.padding(SettingsDesign.PageGutter)) {
                if (pluginsError != null) {
                    DsHintBanner(text = pluginsError.orEmpty(), tone = DsStatusTone.DANGER)
                } else {
                    DsLoadingRow(stringResource(R.string.claude_settings_screen_loading_plugins_the_catalog_can_take_a))
                }
            }
        }
        if (d == null) return@Column
        val installedIds = remember(d) { d.plugins.installed.map { it.key }.toSet() }
        // every marketplace's plugins (ids are name@marketplace), the installed ones included
        val byMarket = remember(d) {
            val availableIds = d.plugins.available.map { it.key }.toSet()
            (d.plugins.available + d.plugins.installed.filter { it.key !in availableIds })
                .groupBy { it.key.substringAfter('@', "") }
                .mapValues { (_, list) -> list.sortedBy { it.name.lowercase() } }
        }
        val listState = androidx.compose.foundation.lazy.rememberLazyListState()
        val bounce = ai.antigem.ui.components.rememberBouncyLazyScroll(listState)
        LaunchedEffect(scrollToMarket, d) {
            val name = scrollToMarket ?: return@LaunchedEffect
            val i = d.marketplaces.indexOfFirst { it.name == name }
            // the Marketplaces tab lists "add" first; only the opened marketplace has rows under it
            if (tab == 2 && i >= 0) listState.animateScrollToItem(1 + i)
            scrollToMarket = null
        }
        DsSegmentedContent(
            selected = tab,
            indexOf = { it },
            modifier = Modifier.fillMaxSize(),
            label = "claude_plugins_tab"
        ) { activeTab ->
            val tabListState = if (activeTab == 2) listState else androidx.compose.foundation.lazy.rememberLazyListState()
            androidx.compose.foundation.lazy.LazyColumn(
                Modifier.fillMaxSize().then(bounce.modifier),
                state = tabListState,
                contentPadding = androidx.compose.foundation.layout.PaddingValues(
                    start = 16.dp,
                    end = 16.dp,
                    top = 16.dp,
                    bottom = 16.dp + WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
                ),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                userScrollEnabled = bounce.userScrollEnabled,
                overscrollEffect = bounce.overscrollEffect
            ) {
                when (activeTab) {
                    0 -> {
                        if (d.plugins.installed.isEmpty()) item { Hint(stringResource(R.string.claude_settings_screen_no_plugins_installed_find_some_in_discover)) }
                        items(d.plugins.installed.size, key = { "i_${d.plugins.installed[it].key}_${d.plugins.installed[it].scope}_$it" }) { i ->
                            val p = d.plugins.installed[i]
                            val op = ops[p.key]
                            val rawName = p.name.ifBlank { p.key }
                            val displayName = catalogText.name(rawName)
                            val marketLabel = p.key.substringAfter('@', "").takeIf { it.isNotBlank() }?.let { catalogText.name(it) }
                            val logoUrl = remember(p.key, rawName, officialLogos) {
                                CatalogLogoResolver.resolve(name = rawName, officialLogos = officialLogos, extraCandidates = listOf(p.key))
                            }
                            val sub = listOfNotNull(
                                p.version?.let { "v$it" },
                                p.scope?.let { scopeLabel(it) },
                                marketLabel
                            ).joinToString(" · ").ifBlank { null }
                            val pEnabled = p.enabled
                            val rowKey = "${p.key}_${p.scope}"
                            val isOpen = expandedInstalled == rowKey

                            DsGroupedCard {
                                // Compact ≤ 2 lines + 1 right control (Switch or busy indicator); tap row for details/actions
                                DsSettingsRow(
                                    title = displayName,
                                    subtitle = sub,
                                    leading = { AgyPluginLogo(displayName = displayName, logoUrl = logoUrl, fallbackSeed = p.key) },
                                    trailing = when {
                                        op != null -> { { PluginProgress(op) } }
                                        pEnabled != null -> {
                                            {
                                                DsSwitch(
                                                    checked = pEnabled,
                                                    onCheckedChange = {
                                                        deps.config.pluginAction(
                                                            if (it) "enable" else "disable",
                                                            ClaudePluginAction(plugin = p.key, scope = p.scope)
                                                        )
                                                    }
                                                )
                                            }
                                        }
                                        else -> null
                                    },
                                    expanded = if (op == null && pEnabled == null) isOpen else null,
                                    onClick = { expandedInstalled = if (isOpen) null else rowKey }
                                )
                                DsExpandableContent(expanded = isOpen) {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                                        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                                    ) {
                                        if (p.description.isNotBlank()) {
                                            Text(
                                                text = catalogText.description(p.description),
                                                style = AgclioDesign.typography.rowSubtitle,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                        DsActionPair(
                                            secondaryLabel = stringResource(R.string.claude_settings_screen_update),
                                            primaryLabel = stringResource(R.string.claude_settings_screen_uninstall),
                                            destructive = true,
                                            primaryEnabled = op == null,
                                            secondaryEnabled = op == null,
                                            onSecondary = {
                                                deps.config.pluginAction("update", ClaudePluginAction(plugin = p.key))
                                            },
                                            onPrimary = {
                                                pendingUninstall = Triple(p.key, p.scope, p.name)
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                    1 -> {
                        item(key = "search") {
                            DsSearchField(
                                value = query,
                                onValueChange = { query = it },
                                placeholder = stringResource(R.string.claude_settings_screen_search_plugins, available.size.toString()),
                                clearDescription = stringResource(R.string.accounts_ui_close),
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        item(key = "count") { Hint(if (searching) stringResource(R.string.claude_settings_screen_searching) else stringResource(R.string.claude_settings_screen_plugin_s, results.size.toString())) }
                        items(results.size, key = { "a_" + results[it].key }) { i ->
                            val p = results[i]
                            val op = ops[p.key]
                            val displayName = catalogText.name(p.name)
                            val marketLabel = p.key.substringAfter('@', "").takeIf { it.isNotBlank() }?.let { catalogText.name(it) }
                            val logoUrl = remember(p.key, p.name, officialLogos) {
                                CatalogLogoResolver.resolve(name = p.name, officialLogos = officialLogos, extraCandidates = listOf(p.key))
                            }
                            val subtitle = listOfNotNull(
                                p.category?.let { catalogText.category(it) },
                                marketLabel,
                                p.description.takeIf { it.isNotBlank() }?.let { catalogText.description(it) }
                            ).joinToString(" · ").ifBlank { null }
                            DsGroupedCard {
                                DsSettingsRow(
                                    title = displayName,
                                    subtitle = subtitle,
                                    leading = { AgyPluginLogo(displayName = displayName, logoUrl = logoUrl, fallbackSeed = p.key) },
                                    trailing = {
                                        when {
                                            op != null -> PluginProgress(op)
                                            p.key in installedIds -> DsStatusPill(label = stringResource(R.string.claude_settings_screen_installed), tone = DsStatusTone.SUCCESS)
                                            else -> DsButton(
                                                text = stringResource(R.string.claude_settings_screen_install),
                                                onClick = { deps.config.pluginAction("install", ClaudePluginAction(plugin = p.key, scope = "user")) },
                                                kind = DsButtonKind.PRIMARY,
                                                size = DsButtonSize.COMPACT
                                            )
                                        }
                                    }
                                )
                            }
                        }
                    }
                    else -> {
                        item(key = "add") {
                            SettingsSection(
                                title = stringResource(R.string.claude_settings_screen_add_a_marketplace),
                                footer = stringResource(R.string.claude_settings_screen_github_owner_repo_a_git_url_or),
                            ) {
                                SettingsContentCard {
                                    lastFailed?.let { failed ->
                                        ai.antigem.ui.settings.SetupWithAiLink(AppColors.primary) { aiSetup = failed }
                                        Spacer(Modifier.height(6.dp))
                                    }
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        DsTextField(value = marketSource, onValueChange = { marketSource = it.trim() }, placeholder = "owner/repo", modifier = Modifier.weight(1f))
                                        Spacer(Modifier.width(8.dp))
                                        val adding = addingMarket != null
                                        DsButton(
                                            text = stringResource(R.string.browser_screen_add),
                                            kind = DsButtonKind.PRIMARY,
                                            enabled = marketSource.isNotBlank() && !adding,
                                            loading = adding,
                                            onClick = {
                                                namesBeforeAdd = d.marketplaces.map { it.name }.toSet()
                                                addingMarket = marketSource
                                                deps.config.pluginAction("marketplace-add", ClaudePluginAction(source = marketSource))
                                            }
                                        )
                                    }
                                }
                            }
                        }
                        d.marketplaces.forEach { m ->
                            val plugins = byMarket[m.name].orEmpty()
                            val open = expandedMarket == m.name
                            item(key = "m_" + m.name) {
                                val op = ops[m.name]
                                DsGroupedCard {
                                    DsSettingsRow(
                                        title = catalogText.name(m.name),
                                        subtitle = listOfNotNull(
                                            pluralStringResource(R.plurals.agclio_claude_plugins_marketplace_count, plugins.size, plugins.size),
                                            listOfNotNull(m.repo, m.url, m.source).firstOrNull()
                                        ).joinToString(" · "),
                                        trailing = if (op != null) { { PluginProgress(op) } } else null,
                                        expanded = if (op == null) open else null,
                                        onClick = { expandedMarket = if (open) null else m.name; marketQuery = "" }
                                    )
                                    DsExpandableContent(expanded = open && op == null) {
                                        Box(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp)) {
                                            DsActionPair(
                                                secondaryLabel = stringResource(R.string.claude_settings_screen_refresh_catalog),
                                                primaryLabel = stringResource(R.string.browser_screen_remove),
                                                destructive = true,
                                                onSecondary = {
                                                    deps.config.pluginAction("marketplace-update", ClaudePluginAction(name = m.name))
                                                },
                                                onPrimary = {
                                                    pendingRemoveMarket = m.name
                                                }
                                            )
                                        }
                                    }
                                }
                            }
                            if (open) {
                                // its plugins, to install right here (the same as from Discover)
                                if (plugins.size > 8) item(key = "mq_" + m.name) {
                                    DsSearchField(
                                        value = marketQuery,
                                        onValueChange = { marketQuery = it },
                                        placeholder = stringResource(R.string.claude_settings_screen_search_plugins_in, plugins.size.toString(), m.name.toString()),
                                        clearDescription = stringResource(R.string.accounts_ui_close),
                                        modifier = Modifier.fillMaxWidth().padding(start = 12.dp)
                                    )
                                }
                                val q = marketQuery.trim().lowercase()
                                val shown = if (q.isEmpty()) plugins else plugins.filter {
                                    "${it.name}\n${catalogText.name(it.name)}\n${it.description}\n${catalogText.description(it.description)}\n${it.category.orEmpty()}\n${it.category?.let { c -> catalogText.category(c) }.orEmpty()}".lowercase().contains(q)
                                }
                                if (plugins.isEmpty()) item(key = "me_" + m.name) {
                                    Box(Modifier.padding(start = 12.dp)) { Hint(stringResource(R.string.claude_settings_screen_no_plugins_in_this_marketplace_yet_refresh)) }
                                }
                                items(shown.size, key = { "mp_" + m.name + "_" + shown[it].key }) { j ->
                                    val p = shown[j]
                                    val pop = ops[p.key]
                                    val displayName = catalogText.name(p.name)
                                    val logoUrl = remember(p.key, p.name, officialLogos) {
                                        CatalogLogoResolver.resolve(name = p.name, officialLogos = officialLogos, extraCandidates = listOf(p.key))
                                    }
                                    val subtitle = listOfNotNull(
                                        p.category?.let { catalogText.category(it) },
                                        p.description.takeIf { it.isNotBlank() }?.let { catalogText.description(it) }
                                    ).joinToString(" · ").ifBlank { null }
                                    DsGroupedCard(Modifier.padding(start = 12.dp)) {
                                        DsSettingsRow(
                                            title = displayName,
                                            subtitle = subtitle,
                                            leading = { AgyPluginLogo(displayName = displayName, logoUrl = logoUrl, fallbackSeed = p.key) },
                                            trailing = {
                                                when {
                                                    pop != null -> PluginProgress(pop)
                                                    p.key in installedIds -> DsStatusPill(label = stringResource(R.string.claude_settings_screen_installed), tone = DsStatusTone.SUCCESS)
                                                    else -> DsButton(
                                                        text = stringResource(R.string.claude_settings_screen_install),
                                                        onClick = { deps.config.pluginAction("install", ClaudePluginAction(plugin = p.key, scope = "user")) },
                                                        kind = DsButtonKind.PRIMARY,
                                                        size = DsButtonSize.COMPACT
                                                    )
                                                }
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    pendingUninstall?.let { (key, scope, name) ->
        DsConfirmDialog(
            title = stringResource(R.string.claude_plugins_uninstall_confirm_title, name),
            message = stringResource(R.string.claude_plugins_uninstall_confirm_message),
            confirmLabel = stringResource(R.string.claude_settings_screen_uninstall),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onDismiss = { pendingUninstall = null },
            onConfirm = {
                pendingUninstall = null
                deps.config.pluginAction("uninstall", ClaudePluginAction(plugin = key, scope = scope))
            }
        )
    }
    pendingRemoveMarket?.let { name ->
        DsConfirmDialog(
            title = stringResource(R.string.claude_plugins_remove_market_confirm_title, name),
            message = stringResource(R.string.claude_plugins_remove_market_confirm_message),
            confirmLabel = stringResource(R.string.browser_screen_remove),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onDismiss = { pendingRemoveMarket = null },
            onConfirm = {
                pendingRemoveMarket = null
                deps.config.pluginAction("marketplace-remove", ClaudePluginAction(name = name))
            }
        )
    }
    aiSetup?.let { src ->
        ai.antigem.ui.settings.SetupWithAiDialog(src, ai.antigem.domain.model.AgentKind.CLAUDE, "Claude Code 在里面没找到插件市场") { aiSetup = null }
    }
}

/** Whether marketplace [m] is the one added from [source] (owner/repo, a GitHub URL or a git URL). */
private fun sameMarketSource(m: ai.antigem.data.agent.claude.ClaudeMarketplace, source: String): Boolean {
    fun norm(x: String) = x.trim().trimEnd('/').removeSuffix(".git").lowercase()
        .removePrefix("https://").removePrefix("http://").removePrefix("www.").removePrefix("github.com/")
    val src = norm(source)
    if (src.isEmpty()) return false
    return listOfNotNull(m.repo, m.url, m.source).map(::norm).any { it == src || it.endsWith("/$src") || src.endsWith("/$it") }
}

/** The running (or queued) action of one plugin / marketplace. */
@Composable
private fun PluginProgress(action: String) {
    DsLoadingRow(
        when (action) {
            "install" -> stringResource(R.string.claude_settings_screen_installing)
            "uninstall" -> stringResource(R.string.claude_settings_screen_removing)
            "enable" -> stringResource(R.string.claude_settings_screen_enabling)
            "disable" -> stringResource(R.string.claude_settings_screen_disabling)
            "update", "marketplace-update" -> stringResource(R.string.claude_settings_screen_updating)
            "marketplace-remove" -> stringResource(R.string.claude_settings_screen_removing)
            else -> stringResource(R.string.claude_settings_screen_working)
        }
    )
}
