package com.agclio.ui.settings

import com.agclio.core.resources.R
import com.agclio.data.agent.agy.AgyMarketplacePlugin
import com.agclio.data.agent.agy.AgyNativePluginManager
import com.agclio.data.agent.agy.AgyNativePluginSnapshot
import com.agclio.data.agent.agy.AgyPluginMarketplace
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.*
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.decode.SvgDecoder
import coil.request.ImageRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun AgyNativePluginsScreen() {
    val catalogText = AgentCatalogText.current()
    val context = LocalContext.current
    val uri = LocalUriHandler.current
    val manager = remember(context) { AgyNativePluginManager(context) }
    val scope = rememberCoroutineScope()
    val runtime by remember(context) { com.agclio.data.local.RuntimeEnvironments.observeCurrent(context) }
        .collectAsStateWithLifecycle(initialValue = com.agclio.data.local.RuntimeEnvironments.current(context))
    // Flat single-level sections: 0 = Google, 1 = Partners, 2 = Installed (eliminates nested sliding selectors)
    var selectedSection by remember { mutableIntStateOf(0) }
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

    val browseMarketplace = if (selectedSection == 1) AgyPluginMarketplace.PARTNER else AgyPluginMarketplace.GOOGLE
    var searchQuery by remember { mutableStateOf("") }
    var catalogs by remember { mutableStateOf(emptyMap<AgyPluginMarketplace, List<AgyMarketplacePlugin>>()) }
    var catalogLoading by remember { mutableStateOf(false) }
    var catalogError by remember { mutableStateOf<String?>(null) }
    var catalogRefresh by remember { mutableIntStateOf(0) }
    var confirmMarketplacePlugin by remember(runtime.id) { mutableStateOf<AgyMarketplacePlugin?>(null) }
    var installingPluginName by remember(runtime.id) { mutableStateOf<String?>(null) }

    fun perform(install: Boolean = false, operation: suspend () -> AgyNativePluginSnapshot) {
        val expected = runtime.id
        scope.launch(start = if (install) CoroutineStart.UNDISPATCHED else CoroutineStart.DEFAULT) {
            pageOperation.run {
                error = null
                try {
                    val result = operation()
                    if (result.runtimeId == expected) snapshot = result
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    error = failure.message ?: context.getString(R.string.agclio_agy_plugins_action_failed)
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
            if (browseMarketplace !in catalogs) {
                manager.cachedMarketplaceCatalog(browseMarketplace)?.let {
                    catalogs = catalogs + (browseMarketplace to it)
                }
            }
            val fetched = manager.fetchMarketplaceCatalog(browseMarketplace, forceRefresh = catalogRefresh > 0)
            catalogs = catalogs + (browseMarketplace to fetched)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (catalogs[browseMarketplace].isNullOrEmpty()) {
                catalogError = failure.message ?: context.getString(R.string.agclio_agy_plugins_catalog_failed)
            }
        } finally {
            catalogLoading = false
        }
    }

    val canRunLocalCli = !com.agclio.data.preferences.AuthPreferences.currentRemoteMode &&
        runtime.isInstalled && runtime.supportsStdio
    val installedById = remember(snapshot) {
        snapshot?.plugins.orEmpty().associateBy { it.qualifiedId }
    }
    val installedCount = snapshot?.plugins?.size
    val installedLabel = installedCount?.let {
        stringResource(R.string.agclio_agy_plugins_installed_count, it)
    } ?: stringResource(R.string.agclio_agy_plugins_installed)

    Column(
        Modifier
            .fillMaxSize()
            .padding(horizontal = SettingsDesign.PageGutter, vertical = SettingsDesign.GroupSpacing),
        verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)
    ) {
        DsAdaptiveSlidingSelector(
            options = listOf(
                DsSegmentOption(0, stringResource(R.string.agclio_agy_plugins_google)),
                DsSegmentOption(1, stringResource(R.string.agclio_agy_plugins_partners)),
                DsSegmentOption(2, installedLabel),
            ),
            selected = selectedSection,
            onSelect = { selectedSection = it },
            size = DsSlidingSelectorSize.Compact,
        )

        if (busy) DsLoadingRow(
            label = installingPluginName?.let { stringResource(R.string.component_transfer_installing_named, it) }
                ?: stringResource(R.string.agclio_agy_plugins_syncing)
        )
        error?.let {
            DsHintBanner(
                text = it,
                tone = DsStatusTone.DANGER,
                actionLabel = stringResource(R.string.chat_screen_retry),
                onAction = { if (!busy) perform { manager.inspect() } }
            )
        }

        if (selectedSection != 2) {
            Column(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)
            ) {
                DsSearchField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = stringResource(R.string.agclio_agy_plugins_search),
                    clearDescription = stringResource(R.string.custom_system_prompt_dialog_clear),
                    modifier = Modifier.fillMaxWidth()
                )
                val currentList = catalogs[browseMarketplace].orEmpty()
                val query = searchQuery.trim().lowercase()
                val filtered = remember(currentList, query, catalogText) {
                    if (query.isEmpty()) currentList
                    else currentList.filter { item ->
                        val zhName = catalogText.name(item.displayName).lowercase()
                        val zhDesc = catalogText.description(item.description).lowercase()
                        val zhCat = item.category?.let { catalogText.category(it).lowercase() }.orEmpty()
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
                    DsLoadingRow(label = stringResource(R.string.agclio_agy_plugins_loading_catalog))
                }
                catalogError?.let { msg ->
                    DsHintBanner(
                        text = msg,
                        tone = DsStatusTone.WARNING,
                        actionLabel = stringResource(R.string.chat_screen_retry),
                        onAction = { if (!catalogLoading) catalogRefresh++ }
                    )
                }

                LazyColumn(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentPadding = PaddingValues(bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 8.dp),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
                ) {
                    if (!catalogLoading && catalogError == null && filtered.isEmpty()) {
                        item(key = "empty") {
                            DsEmptyState(
                                icon = DsRoundedIcons.Skills,
                                title = if (query.isNotEmpty()) stringResource(R.string.agclio_agy_plugins_no_results) else stringResource(R.string.agclio_agy_plugins_none),
                                kind = DsEmptyStateKind.INLINE
                            )
                        }
                    }

                    itemsIndexed(
                        items = filtered,
                        key = { index, item -> "${browseMarketplace.name}_${item.name}_$index" }
                    ) { _, item ->
                        val installedPlugin = installedById["${item.name}@${item.marketplace.source}"]
                        val sourceUnconfirmed = installedById.containsKey(item.name)
                        val isInstallingThis = busy && installingPluginName == item.name
                        val localizedTitle = catalogText.name(item.displayName)
                        val details = listOfNotNull(
                            item.category?.let { catalogText.category(it) },
                            item.author,
                            item.version?.let { "v$it" },
                            item.name.takeIf { it != localizedTitle && it != item.displayName },
                        ).joinToString(" · ")
                        DsGroupedCard(
                            contentPadding = PaddingValues(AgclioDesign.spacing.cardPadding),
                            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                        ) {
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
                            ) {
                                AgyPluginLogo(
                                    displayName = item.displayName,
                                    logoUrl = item.logoUrl
                                )
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xxs)) {
                                    Text(
                                        text = localizedTitle,
                                        style = AgclioDesign.typography.rowTitle,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    if (details.isNotBlank()) {
                                        Text(
                                            text = details,
                                            style = AgclioDesign.typography.rowSubtitle,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                                if (installedPlugin != null) {
                                    DsStatusPill(
                                        label = if (installedPlugin.enabled == false) stringResource(R.string.agclio_agy_plugins_disabled) else stringResource(R.string.agclio_agy_plugins_installed),
                                        tone = if (installedPlugin.enabled == false) DsStatusTone.NEUTRAL else DsStatusTone.SUCCESS
                                    )
                                } else if (sourceUnconfirmed) {
                                    DsStatusPill(
                                        label = stringResource(R.string.agclio_agy_plugins_unknown),
                                        tone = DsStatusTone.NEUTRAL
                                    )
                                } else {
                                    DsButton(
                                        text = if (isInstallingThis) stringResource(R.string.agclio_agy_plugins_installing) else stringResource(R.string.shared_tools_install),
                                        kind = DsButtonKind.SECONDARY,
                                        size = DsButtonSize.COMPACT,
                                        enabled = !busy && (snapshot != null || canRunLocalCli),
                                        onClick = { confirmMarketplacePlugin = item }
                                    )
                                }
                            }
                            if (item.description.isNotBlank()) {
                                Text(
                                    text = catalogText.description(item.description),
                                    style = AgclioDesign.typography.rowSubtitle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }

                    item(key = "actions") {
                        DsSettingsGroup(3, dividerStartIndent = 54.dp) { index ->
                            when (index) {
                                0 -> DsSettingsRow(
                                    title = stringResource(R.string.agclio_agy_plugins_install_github),
                                    icon = DsRoundedIcons.Add,
                                    enabled = !busy && (snapshot != null || canRunLocalCli),
                                    showChevron = true,
                                    onClick = { installFromGitHub = true }
                                )
                                1 -> DsSettingsRow(
                                    title = stringResource(R.string.agclio_agy_plugins_install_by_name),
                                    icon = DsRoundedIcons.Add,
                                    enabled = !busy && (snapshot != null || canRunLocalCli),
                                    showChevron = true,
                                    onClick = { name = ""; marketplace = browseMarketplace; install = true }
                                )
                                else -> DsSettingsRow(
                                    title = stringResource(R.string.agclio_agy_plugins_official_site),
                                    icon = DsRoundedIcons.External,
                                    onClick = { uri.openUri("https://antigravity.google/docs/marketplace/") }
                                )
                            }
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
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
            ) {
                SettingsSection {
                    DsSettingsGroup(1) {
                        DsSettingsRow(
                            title = stringResource(R.string.agclio_agy_plugins_install_feedback),
                            subtitle = stringResource(R.string.agclio_agy_plugins_feedback_scope),
                            icon = DsRoundedIcons.Add,
                            enabled = !busy && snapshot != null &&
                                runtime.identity.type == com.agclio.data.local.RuntimeEnvironmentType.TERMUX &&
                                snapshot?.plugins?.none { it.name == com.agclio.data.local.AgyNativeFeedbackLease.PLUGIN_NAME } == true,
                            onClick = { installFeedback = true }
                        )
                    }
                }
                snapshot?.plugins?.let { plugins ->
                    if (!busy && plugins.isEmpty()) DsEmptyState(
                        icon = DsRoundedIcons.Skills,
                        title = stringResource(R.string.agclio_agy_plugins_not_installed),
                        kind = DsEmptyStateKind.INLINE
                    )
                    val catalogById = remember(catalogs) {
                        catalogs.values.flatten().associateBy { "${it.name}@${it.marketplace.source}" }
                    }
                    plugins.forEach { plugin ->
                        val meta = catalogById[plugin.qualifiedId]
                        val title = meta?.let { catalogText.name(it.displayName) } ?: plugin.name
                        // Omit "已启用/已禁用" text when DsSwitch is already shown on DsObjectCard.
                        val details = listOfNotNull(
                            plugin.name.takeIf { it != title },
                            plugin.version,
                            plugin.source,
                            if (plugin.enabled == null) stringResource(R.string.agclio_agy_plugins_unknown) else null
                        ).joinToString(" · ")
                        val nonEmptyComponents = plugin.components.filterValues { it.isNotEmpty() }
                        DsObjectCard(
                            title = title,
                            meta = details.ifBlank { null },
                            leading = {
                                AgyPluginLogo(
                                    displayName = title,
                                    logoUrl = meta?.logoUrl ?: CatalogLogoResolver.resolve(plugin.name, emptyMap()),
                                    fallbackSeed = plugin.name
                                )
                            },
                            checked = plugin.enabled,
                            onCheckedChange = if (!busy && plugin.enabled != null) {
                                { enabled -> pending = plugin.qualifiedId to if (enabled) "enable" else "disable" }
                            } else null,
                            menu = {
                                DsActionItem(
                                    text = { Text(stringResource(R.string.agclio_agy_plugins_uninstall)) },
                                    leadingIcon = { Icon(DsRoundedIcons.Delete, contentDescription = null) },
                                    destructive = true,
                                    enabled = !busy,
                                    onClick = { pending = plugin.qualifiedId to "uninstall" },
                                )
                            },
                            footer = if (nonEmptyComponents.isNotEmpty()) {
                                {
                                    nonEmptyComponents.forEach { (kind, names) ->
                                        Text("${catalogText.category(kind)} · ${names.size}", style = MaterialTheme.typography.labelLarge)
                                        Text(names.joinToString(", "), style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                            } else null,
                        )
                    }
                }
                SettingsSectionFooter(stringResource(R.string.agclio_agy_plugins_guide))
            }
        }
    }

    confirmMarketplacePlugin?.let { item ->
        DsConfirmDialog(
            title = stringResource(R.string.agclio_agy_plugins_install_title, catalogText.name(item.displayName)),
            message = stringResource(R.string.agclio_agy_plugins_install_warning, "${item.name}@${item.marketplace.source}"),
            confirmLabel = stringResource(R.string.shared_tools_install),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            confirmEnabled = !busy,
            onDismiss = { confirmMarketplacePlugin = null },
            onConfirm = {
                val targetRuntimeId = snapshot?.runtimeId ?: runtime.id
                confirmMarketplacePlugin = null
                installingPluginName = item.name
                perform(install = true) { manager.installOfficial(targetRuntimeId, item.name, item.marketplace) }
            }
        )
    }

    if (installFromGitHub) {
        AgyGitHubPluginDialog(
            accent = com.agclio.theme.AppColors.primary,
            onInstalled = { perform { manager.inspect() } },
            onDismiss = { installFromGitHub = false }
        )
    }

    if (installFeedback) DsConfirmDialog(
        title = stringResource(R.string.agclio_agy_plugins_feedback_title),
        message = stringResource(R.string.agclio_agy_plugins_feedback_warning),
        confirmLabel = stringResource(R.string.shared_tools_install),
        dismissLabel = stringResource(R.string.accounts_ui_cancel),
        confirmEnabled = !busy,
        onDismiss = { installFeedback = false },
        onConfirm = {
            val before = snapshot
            installFeedback = false
            if (before != null) perform(install = true) { manager.installFeedback(before) }
        }
    )

    if (install) DsConfirmDialog(
        title = if (marketplace == AgyPluginMarketplace.GOOGLE) stringResource(R.string.agclio_agy_plugins_install_google) else stringResource(R.string.agclio_agy_plugins_install_partner),
        message = stringResource(R.string.agclio_agy_plugins_source_warning, marketplace.source),
        confirmLabel = stringResource(R.string.shared_tools_install),
        dismissLabel = stringResource(R.string.accounts_ui_cancel),
        confirmEnabled = !busy && AgyNativePluginManager.validName(name.trim()),
        onDismiss = { install = false },
        onConfirm = {
            val targetRuntimeId = snapshot?.runtimeId ?: runtime.id
            val target = name.trim()
            val source = marketplace
            install = false
            installingPluginName = target
            perform(install = true) { manager.installOfficial(targetRuntimeId, target, source) }
        },
        content = {
            DsTextField(
                value = name,
                onValueChange = { name = it },
                label = stringResource(R.string.agclio_agy_plugins_plugin_name),
                placeholder = "google-cloud-developer",
                colors = dsTextFieldColors(dsGroupedCardColor())
            )
        }
    )

    pending?.let { (target, action) ->
        DsConfirmDialog(
            title = when (action) {
                "enable" -> stringResource(R.string.agclio_agy_plugins_enable_title, target)
                "disable" -> stringResource(R.string.agclio_agy_plugins_disable_title, target)
                else -> stringResource(R.string.agclio_agy_plugins_uninstall_title, target)
            },
            message = if (action == "enable") stringResource(R.string.agclio_agy_plugins_enable_warning) else stringResource(R.string.agclio_agy_plugins_cli_change),
            confirmLabel = when (action) {
                "enable" -> stringResource(R.string.agclio_agy_plugins_enable)
                "disable" -> stringResource(R.string.agclio_agy_plugins_disable)
                else -> stringResource(R.string.agclio_agy_plugins_uninstall)
            },
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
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

@Composable
internal fun AgyPluginLogo(displayName: String, logoUrl: String?, fallbackSeed: String = displayName) {
    val context = LocalContext.current
    val cleanUrl = logoUrl?.trim()?.takeIf { it.isNotEmpty() }
    var loadFailed by remember(cleanUrl) { mutableStateOf(false) }
    if (cleanUrl != null && !loadFailed) {
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f)),
            contentAlignment = Alignment.Center
        ) {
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
                modifier = Modifier.size(24.dp).clip(RoundedCornerShape(6.dp))
            )
        }
    } else {
        PluginMonogramBadge(
            name = displayName,
            seed = fallbackSeed,
            size = 36.dp
        )
    }
}
