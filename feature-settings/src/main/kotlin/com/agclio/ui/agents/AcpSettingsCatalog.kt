package com.agclio.ui.agents

import com.agclio.theme.rememberDsPopupTriggerState
import com.agclio.ui.designsystem.dsPopupMenuTrigger
import com.agclio.core.resources.R
import com.agclio.data.agent.acp.AcpAgentInstaller
import com.agclio.data.agent.acp.AcpCatalogEntry
import com.agclio.data.agent.acp.AcpInstallState
import com.agclio.data.agent.acp.AcpProvider
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppColors
import com.agclio.theme.QuotaGreen
import com.agclio.ui.components.AcpAgentIcon
import com.agclio.ui.designsystem.DsActionItem
import com.agclio.ui.designsystem.DsEmptyState
import com.agclio.ui.designsystem.DsEmptyStateKind
import com.agclio.ui.designsystem.DsAnchoredPopup
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsButtonSize
import com.agclio.ui.designsystem.DsHairlineDivider
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsIconButton
import com.agclio.ui.designsystem.DsLoadingRow
import com.agclio.ui.designsystem.DsFilterPickerButton
import com.agclio.ui.designsystem.DsFilterPickerStyle
import com.agclio.ui.designsystem.DsPopupSourceKind
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsSegmentOption
import com.agclio.ui.designsystem.DsSettingsGroup
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.designsystem.DsSearchField
import com.agclio.ui.settings.SettingsDesign
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

private enum class AcpCatalogFilter(val labelRes: Int) {
    ALL(R.string.agclio_acp_catalog_all),
    INSTALLED(R.string.agclio_acp_catalog_installed),
    BINARY(R.string.agclio_acp_catalog_binary),
    PACKAGE(R.string.agclio_acp_catalog_package),
}

@Composable
internal fun AcpCatalogEntry.localizedDistributionLabel(): String = when {
    hasDownloadableBinary -> stringResource(R.string.agclio_acp_catalog_binary)
    npx != null -> "npx"
    uvx != null -> "uvx"
    localCommands.isNotEmpty() -> stringResource(R.string.agclio_acp_catalog_local_cli)
    else -> stringResource(R.string.agclio_acp_catalog_arm64_unavailable)
}

@Composable
internal fun AcpOfficialCatalogSection(
    catalog: List<AcpCatalogEntry>,
    providersByRegistryId: Map<String, AcpProvider>,
    installStates: Map<String, AcpInstallState>,
    loading: Boolean,
    registryAvailable: Boolean,
    onRefresh: () -> Unit,
    isMusl: Boolean,
    hasNode: Boolean?,
    hasUv: Boolean?,
    onOpenAccount: (AcpProvider) -> Unit,
    onDelete: (AcpProvider) -> Unit,
) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    var searchQuery by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf(AcpCatalogFilter.ALL) }

    DsSectionHeader(
        title = if (catalog.isEmpty()) stringResource(R.string.agclio_acp_catalog_title)
            else stringResource(R.string.agclio_acp_catalog_catalog_count, catalog.size),
        trailingAction = {
            DsIconButton(
                icon = DsRoundedIcons.Refresh,
                label = stringResource(R.string.agclio_acp_catalog_refresh),
                loading = loading && catalog.isNotEmpty(),
                enabled = !loading,
                onClick = onRefresh,
            )
        },
    )
    if (loading && catalog.isEmpty()) {
        DsLoadingRow(stringResource(R.string.agclio_acp_catalog_loading))
    }
    if (!registryAvailable && !loading) {
        DsHintBanner(
            text = stringResource(if (catalog.isEmpty()) R.string.agclio_acp_catalog_registry_failed
                else R.string.agclio_acp_catalog_cached),
            tone = DsStatusTone.WARNING,
            actionLabel = stringResource(R.string.shared_tools_retry),
            onAction = onRefresh,
        )
    }
    if (catalog.isEmpty() && registryAvailable && !loading) {
        DsEmptyState(
            icon = DsRoundedIcons.Download,
            title = stringResource(R.string.agclio_acp_catalog_empty),
            kind = DsEmptyStateKind.INLINE,
        )
    }
    if (catalog.isNotEmpty()) {
        val visibleCatalog = remember(catalog, providersByRegistryId, searchQuery, filter) {
            val q = searchQuery.trim().lowercase()
            catalog
                .filter { entry ->
                    if (entry.id == "agy" || entry.id == "antigravity-acp") return@filter false
                    val matchesFilter = when (filter) {
                        AcpCatalogFilter.ALL -> true
                        AcpCatalogFilter.INSTALLED -> entry.id in providersByRegistryId
                        AcpCatalogFilter.BINARY -> entry.hasDownloadableBinary
                        AcpCatalogFilter.PACKAGE -> entry.npx != null || entry.uvx != null
                    }
                    if (!matchesFilter) return@filter false
                    if (q.isEmpty()) true
                    else entry.name.lowercase().contains(q) ||
                        entry.id.lowercase().contains(q) ||
                        entry.description.lowercase().contains(q)
                }
                .sortedWith(
                    compareByDescending<AcpCatalogEntry> { it.id in providersByRegistryId }
                        .thenByDescending { it.supportedOnArm64 }
                        .thenBy { it.name.lowercase() }
                )
        }

        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            DsSearchField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = stringResource(R.string.agclio_acp_catalog_search),
                clearDescription = stringResource(R.string.custom_system_prompt_dialog_clear),
                modifier = Modifier.fillMaxWidth(),
            )
            DsFilterPickerButton(
                label = stringResource(filter.labelRes),
                options = AcpCatalogFilter.entries.map { DsSegmentOption(it, stringResource(it.labelRes)) },
                selected = filter,
                onSelect = { filter = it },
                style = DsFilterPickerStyle.BARE,
                highlightActive = filter != AcpCatalogFilter.ALL,
                modifier = Modifier.align(Alignment.End),
            )

            if (visibleCatalog.isEmpty()) {
                DsEmptyState(
                    icon = DsRoundedIcons.Search,
                    title = stringResource(R.string.agclio_acp_catalog_no_results),
                    kind = DsEmptyStateKind.SEARCH,
                )
            } else {
                DsSettingsGroup(visibleCatalog.size, itemKey = { visibleCatalog[it].id }) { index ->
                    val entry = visibleCatalog[index]
                    val installedProvider = providersByRegistryId[entry.id]
                    val installState = installStates[entry.id]
                    val busy = installState?.running == true
                    val retry = installState?.retryInstall == true
                    val hasUpdate = installedProvider != null &&
                        entry.version.isNotBlank() &&
                        !installedProvider.version.isNullOrBlank() &&
                        installedProvider.version != entry.version

                    val needsGlibcOnly = isMusl &&
                        entry.hasDownloadableBinary &&
                        entry.binaries.none { it.platform == "linux-aarch64-musl" && !it.archiveUrl.isNullOrBlank() } &&
                        entry.npx == null &&
                        entry.uvx == null

                    val distribution = entry.localizedDistributionLabel()
                    val requirement = when {
                        !entry.supportedOnArm64 -> stringResource(R.string.agclio_acp_catalog_arm64_unavailable)
                        needsGlibcOnly -> stringResource(R.string.agclio_acp_catalog_glibc)
                        !entry.hasDownloadableBinary && entry.npx != null && hasNode == false -> stringResource(R.string.agclio_acp_catalog_node)
                        !entry.hasDownloadableBinary && entry.uvx != null && hasUv == false -> stringResource(R.string.agclio_acp_catalog_uv)
                        else -> null
                    }
                    val metaLine = when {
                        installedProvider != null && hasUpdate -> "v${installedProvider.version} → v${entry.version} · $distribution"
                        installedProvider != null -> buildList {
                            if (entry.version.isNotBlank()) add("v${entry.version}")
                            add(distribution)
                        }.joinToString(" · ")
                        !entry.supportedOnArm64 -> buildList {
                            if (entry.version.isNotBlank()) add("v${entry.version}")
                            if (requirement != null) add(requirement)
                        }.joinToString(" · ")
                        needsGlibcOnly -> buildList {
                            if (entry.version.isNotBlank()) add("v${entry.version}")
                            if (requirement != null) add(requirement)
                        }.joinToString(" · ")
                        else -> buildList {
                            if (entry.version.isNotBlank()) add("v${entry.version}")
                            add(distribution)
                            if (requirement != null) add(requirement)
                        }.joinToString(" · ")
                    }

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = SettingsDesign.PageGutter, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            AcpAgentIcon(
                                registryId = entry.id,
                                name = entry.name,
                                iconUrl = entry.iconUrl,
                            )
                            Text(
                                text = entry.name,
                                modifier = Modifier.weight(1f),
                                style = AgclioDesign.typography.rowTitle,
                                color = MaterialTheme.colorScheme.onSurface,
                            )

                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                val installAvailable = entry.supportedOnArm64 && !needsGlibcOnly
                                val account = installedProvider?.takeIf { !installAvailable || (!retry && !hasUpdate) }
                                val actionLabel = when {
                                    busy -> stringResource(R.string.shared_tools_working)
                                    account != null -> stringResource(R.string.agclio_acp_catalog_account)
                                    !installAvailable -> stringResource(R.string.agclio_acp_catalog_unavailable)
                                    retry -> stringResource(R.string.shared_tools_retry)
                                    hasUpdate -> stringResource(R.string.agclio_acp_providers_update)
                                    else -> stringResource(R.string.shared_tools_install)
                                }
                                val actionKind = when {
                                    busy -> DsButtonKind.SECONDARY
                                    account != null || !installAvailable -> DsButtonKind.TEXT
                                    else -> DsButtonKind.PRIMARY
                                }
                                val actionEnabled = !busy && (account != null || installAvailable)
                                val actionClick: () -> Unit = {
                                    if (account != null) onOpenAccount(account)
                                    else if (installAvailable) AcpAgentInstaller.install(context, entry)
                                }
                                DsButton(
                                    text = actionLabel,
                                    kind = actionKind,
                                    size = DsButtonSize.COMPACT,
                                    minHeight = 34.dp,
                                    enabled = actionEnabled,
                                    onClick = actionClick,
                                )

                                if (!busy && (installedProvider != null || entry.website != null)) {
                                    Box {
                                        var menuOpen by remember { mutableStateOf(false) }
                                        val popupTrigger = rememberDsPopupTriggerState()
                                        var afterClose by remember { mutableStateOf<(() -> Unit)?>(null) }
                                        val openMenu = { afterClose = null; menuOpen = true }
                                        DsIconButton(
                                            icon = DsRoundedIcons.More,
                                            label = stringResource(R.string.agclio_acp_providers_actions, entry.name),
                                            onClick = openMenu,
                                            modifier = Modifier.width(32.dp).height(40.dp).dsPopupMenuTrigger(expanded = menuOpen, trigger = popupTrigger, onOpen = openMenu, kind = DsPopupSourceKind.BARE),
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        DsAnchoredPopup(
                                            expanded = menuOpen, trigger = popupTrigger,
                                            onDismissRequest = { menuOpen = false },
                                            onClosed = { val action = afterClose; afterClose = null; action?.invoke() },
                                            fitContent = true,
                                        ) {
                                            entry.website?.let { url ->
                                                DsActionItem(
                                                    text = { Text(stringResource(R.string.agclio_acp_providers_website)) },
                                                    leadingIcon = { Icon(DsRoundedIcons.External, null) },
                                                    onClick = {
                                                        afterClose = { runCatching { uriHandler.openUri(url) } }
                                                        menuOpen = false
                                                    }
                                                )
                                            }
                                            if (installedProvider != null) {
                                                if (account == null) DsActionItem(
                                                    text = { Text(stringResource(R.string.agclio_acp_catalog_account)) },
                                                    leadingIcon = { Icon(DsRoundedIcons.Key, null) },
                                                    onClick = {
                                                        afterClose = { onOpenAccount(installedProvider) }
                                                        menuOpen = false
                                                    },
                                                )
                                                if (installAvailable) DsActionItem(
                                                    text = { Text(stringResource(R.string.agclio_acp_providers_reinstall)) },
                                                    leadingIcon = { Icon(DsRoundedIcons.Download, null) },
                                                    onClick = {
                                                        afterClose = { AcpAgentInstaller.install(context, entry, force = true) }
                                                        menuOpen = false
                                                    },
                                                )
                                                if (account == null || installAvailable || entry.website != null) DsHairlineDivider()
                                                DsActionItem(
                                                    text = { Text(stringResource(R.string.agclio_acp_providers_uninstall_remove), color = AppColors.danger) },
                                                    leadingIcon = { Icon(DsRoundedIcons.Delete, null, tint = AppColors.danger) },
                                                    onClick = {
                                                        afterClose = { onDelete(installedProvider) }
                                                        menuOpen = false
                                                    }
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        if (busy) {
                            AcpInstallProgressBar(installState)
                        } else {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                if (installedProvider != null) {
                                    Box(Modifier.size(6.dp).clip(CircleShape).background(QuotaGreen))
                                }
                                Text(
                                    text = metaLine,
                                    modifier = Modifier.weight(1f),
                                    style = AgclioDesign.typography.rowSubtitle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        if (entry.description.isNotBlank()) Text(
                            text = entry.description,
                            style = AgclioDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        installState?.error?.let { err ->
                            DsHintBanner(text = err, tone = DsStatusTone.DANGER)
                        }
                    }
                }
            }
        }
    }
}
