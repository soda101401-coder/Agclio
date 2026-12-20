package ai.antigem.ui.settings.marketplace

import ai.antigem.core.resources.R
import ai.antigem.data.agent.claude.ClaudeConfigManager
import ai.antigem.data.agent.extensions.marketplace.ClaudePlazaDirectory
import ai.antigem.data.agent.extensions.marketplace.PlazaPicks
import ai.antigem.data.agent.extensions.marketplace.PluginMarketplaceSourcePreset
import ai.antigem.data.agent.extensions.marketplace.PluginsPlazaAggregator
import ai.antigem.data.agent.extensions.marketplace.PluginsPlazaCatalog
import ai.antigem.data.agent.extensions.marketplace.UnifiedPluginItem
import ai.antigem.domain.model.AgentKind
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsEmptyStateKind
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsKeyValueItem
import ai.antigem.ui.designsystem.DsLoadingState
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsStatusTone
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource

private const val PAGE = 20

/** Load the public index only on request. Search stays on this device, independent of npm. */
@Composable
internal fun ClaudeOfficialPlaza(
    query: String,
    manager: ClaudeConfigManager?,
    busyKeys: Map<String, Boolean>,
    onAddSource: (PluginMarketplaceSourcePreset) -> Unit,
    onInstall: (UnifiedPluginItem) -> Unit,
    onManage: () -> Unit,
    showDetail: (PlazaItemDetailSpec?) -> Unit
) {
    val context = LocalContext.current
    var attempt by remember { mutableIntStateOf(0) }
    var entries by remember(attempt) { mutableStateOf<List<ClaudePlazaDirectory.Entry>?>(null) }
    LaunchedEffect(attempt) { entries = ClaudePlazaDirectory.load().getOrDefault(emptyList()) }
    val catalog = entries
    if (catalog == null) {
        DsLoadingState(label = stringResource(R.string.ext_plaza_claude_library))
        return
    }
    if (catalog.isEmpty()) {
        DsHintBanner(stringResource(R.string.ext_plaza_catalog_failed), tone = DsStatusTone.DANGER)
        DsButton(stringResource(R.string.ext_plaza_retry), { attempt++ }, kind = DsButtonKind.SECONDARY, size = DsButtonSize.COMPACT)
        return
    }

    val source = PluginsPlazaCatalog.curatedMarketplaceSources.single { it.repo == PlazaPicks.CLAUDE_SOURCE }
    val native = manager?.plugins?.collectAsState()?.value
    val inventory = remember(native) {
        native?.let { PluginsPlazaAggregator.claudeItems(it) }.orEmpty().associateBy { it.installSpec }
    }
    val registered = native?.marketplaces?.any { it.name == PlazaPicks.CLAUDE_MARKET } == true ||
        inventory.keys.any { it.endsWith("@${PlazaPicks.CLAUDE_MARKET}") }
    val hint = stringResource(R.string.ext_plaza_claude_conditions)
    DsHintBanner(hint, tone = DsStatusTone.NEUTRAL)
    when {
        manager == null -> DsHintBanner(stringResource(R.string.ext_plaza_claude_browse_only), tone = DsStatusTone.NEUTRAL)
        native == null -> DsButton(
            stringResource(R.string.ext_plaza_claude_reload), { manager.loadPlugins() },
            kind = DsButtonKind.SECONDARY, size = DsButtonSize.COMPACT
        )
        !registered -> DsButton(
            stringResource(R.string.ext_plaza_plugins_add_source), { onAddSource(source) },
            kind = DsButtonKind.SECONDARY, size = DsButtonSize.COMPACT,
            loading = busyKeys["src:${source.id}:${AgentKind.CLAUDE.name}"] == true
        )
        else -> DsButton(
            stringResource(R.string.ext_plaza_claude_reload), { manager.loadPlugins() },
            kind = DsButtonKind.TEXT, size = DsButtonSize.COMPACT
        )
    }
    val matched = remember(catalog, query) { catalog.filter { it.matches(query) } }
    var limit by remember(query) { mutableIntStateOf(PAGE) }
    DsSectionHeader(title = stringResource(R.string.ext_plaza_claude_count, matched.size, catalog.size))
    if (matched.isEmpty()) {
        DsEmptyState(DsRoundedIcons.Extensions, stringResource(R.string.ext_plaza_empty_results), kind = DsEmptyStateKind.INLINE)
        return
    }
    DsGroupedCard(Modifier.fillMaxWidth()) {
        matched.take(limit).forEachIndexed { index, entry ->
            if (index > 0) DsHairlineDivider()
            val item = entry.resolve(inventory)
            val busy = busyKeys["plug:${item.id}"] == true
            val browseOnly = !item.installed && !item.canInstall
            val detail: () -> Unit = {
                showDetail(PlazaItemDetailSpec(
                    title = item.displayName,
                    subtitle = listOfNotNull(PlazaPicks.CLAUDE_MARKET, item.nativeVersion).joinToString(" · "),
                    description = item.description + "\n\n" + if (browseOnly) context.getString(R.string.ext_plaza_not_offered) else hint,
                    brandHint = "Claude ${item.name}",
                    fallbackKind = "plugin",
                    metadata = buildList {
                        add(DsKeyValueItem(context.getString(R.string.ext_plaza_detail_repo), entry.spec, monospace = true))
                        if (entry.category.isNotBlank()) add(DsKeyValueItem(context.getString(R.string.ext_plaza_detail_category), entry.category))
                    },
                    primaryLabel = context.getString(when {
                        item.installed -> R.string.ext_plaza_installed_configure
                        browseOnly -> R.string.ext_plaza_cancel
                        else -> R.string.ext_plaza_skills_install_action
                    }),
                    primaryBusy = busy,
                    onPrimaryClick = {
                        showDetail(null)
                        if (item.installed) onManage() else if (!browseOnly) onInstall(item)
                    }
                ))
            }
            UnifiedNativePluginRow(
                item = item, busy = busy, browseOnly = browseOnly,
                onOpenDetail = detail, onInstall = detail,
                onConfigure = if (browseOnly) detail else onManage
            )
        }
    }
    if (matched.size > limit) {
        DsButton(stringResource(R.string.ext_plaza_action_load_more), { limit += PAGE },
            kind = DsButtonKind.SECONDARY, size = DsButtonSize.COMPACT)
    }
}
