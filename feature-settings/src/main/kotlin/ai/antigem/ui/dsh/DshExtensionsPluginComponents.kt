package ai.antigem.ui.dsh

import ai.antigem.core.resources.R
import androidx.compose.ui.platform.LocalResources

import ai.antigem.protocol.dsh.DshConnectorAccount
import ai.antigem.protocol.dsh.DshConnectorButton
import ai.antigem.protocol.dsh.DshMarketIndexSummary
import ai.antigem.protocol.dsh.DshMarketPlugin
import ai.antigem.protocol.dsh.DshPluginBundle
import ai.antigem.protocol.dsh.DshPluginRegistries
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsOptionRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSearchField
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.SettingsSheet
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DshPluginMarketTab(
    marketQuery: String,
    onMarketQueryChange: (String) -> Unit,
    marketLoading: Boolean,
    marketIndexes: List<DshMarketIndexSummary>,
    marketPlugins: List<DshMarketPlugin>,
    busyName: String?,
    onSearch: () -> Unit,
    onInstallPlugin: (DshMarketPlugin) -> Unit,
    onUpdatePlugin: (DshMarketPlugin, String) -> Unit
) {
    val resources = LocalResources.current
    // Official Plugin Market tab
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        DsSearchField(
            value = marketQuery,
            onValueChange = onMarketQueryChange,
            placeholder = resources.getString(R.string.agclio_dsh_plugin_component_search_hint),
            clearDescription = resources.getString(R.string.custom_system_prompt_dialog_clear),
            modifier = Modifier.weight(1f),
            enabled = !marketLoading,
            onSearch = { if (!marketLoading) onSearch() }
        )
        DsButton(
            text = resources.getString(R.string.agclio_dsh_plugin_component_search),
            leadingIcon = DsRoundedIcons.Search,
            enabled = !marketLoading,
            onClick = onSearch
        )
    }

    if (marketLoading) {
        DsLoadingRow(resources.getString(R.string.agclio_dsh_plugin_component_market_loading))
    } else if (marketPlugins.isEmpty()) {
        DsEmptyState(
            icon = DsRoundedIcons.Store,
            title = if (marketIndexes.isEmpty()) resources.getString(R.string.agclio_dsh_plugin_component_market_no_index) else resources.getString(R.string.agclio_dsh_plugin_component_market_no_matches),
            subtitle = if (marketIndexes.isEmpty()) resources.getString(R.string.agclio_dsh_plugin_component_market_no_index_detail) else resources.getString(R.string.agclio_dsh_plugin_component_market_no_matches_detail)
        )
    } else {
        marketPlugins.forEach { plugin ->
            val isBusy = busyName == plugin.name
            val isInstalled = plugin.installationStatus == "installed" || plugin.installationStatus == "provided"
            val latestVersion = plugin.latestVersion?.takeIf { it.isNotBlank() }
            val installedVersion = plugin.installedVersion?.takeIf { it.isNotBlank() }
            val updateTarget = latestVersion?.takeIf { isInstalled && it != installedVersion }
            SettingsContentCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                            itemVerticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                plugin.displayTitle,
                                style = AgclioDesign.typography.rowTitle,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            plugin.latestVersion?.takeIf { it.isNotBlank() }?.let { v ->
                                DsStatusPill(label = "v$v", tone = DsStatusTone.NEUTRAL)
                            }
                            if (isInstalled) {
                                val installedLabel = installedVersion?.let { resources.getString(R.string.agclio_dsh_plugin_component_installed_version, it) } ?: resources.getString(R.string.agclio_dsh_plugin_component_installed)
                                DsStatusPill(label = installedLabel, tone = DsStatusTone.SUCCESS)
                            }
                            if (updateTarget != null) {
                                DsStatusPill(label = resources.getString(R.string.agclio_dsh_plugin_component_can_update), tone = DsStatusTone.WARNING)
                            }
                        }
                        Text(
                            plugin.name,
                            style = AgclioDesign.typography.rowSubtitle.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        plugin.description?.takeIf { it.isNotBlank() }?.let { desc ->
                            Text(desc, style = AgclioDesign.typography.rowSubtitle)
                        }
                    }
                    if (!isInstalled || updateTarget != null) {
                        val buttonText = if (!isInstalled) {
                            if (isBusy) resources.getString(R.string.agclio_dsh_plugin_component_installing)
                            else resources.getString(R.string.agclio_dsh_plugin_component_install)
                        } else {
                            if (isBusy) resources.getString(R.string.agclio_dsh_plugin_component_updating)
                            else resources.getString(R.string.agclio_dsh_plugin_component_update_version, updateTarget!!)
                        }
                        DsButton(
                            text = buttonText,
                            leadingIcon = if (!isInstalled) DsRoundedIcons.Download else DsRoundedIcons.Refresh,
                            enabled = !isBusy && plugin.compatible,
                            onClick = {
                                if (!isInstalled) onInstallPlugin(plugin)
                                else onUpdatePlugin(plugin, updateTarget!!)
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun DshBundleCard(
    bundle: DshPluginBundle,
    busy: Boolean,
    connectorAccount: DshConnectorAccount? = null,
    connectorBusy: Boolean = false,
    onConnectorButton: (DshConnectorAccount, DshConnectorButton) -> Unit = { _, _ -> },
    onToggle: (Boolean) -> Unit,
    onRemove: (() -> Unit)?,
    latestVersion: String? = null,
    onUpdate: ((String) -> Unit)? = null
) {
    val resources = LocalResources.current
    val readableError = bundle.errorMessage?.takeIf { it.isNotBlank() }?.let { err ->
        when (err) {
            "unsupported-platform" -> resources.getString(R.string.agclio_dsh_plugin_component_unsupported_platform)
            "missing-dependency" -> resources.getString(R.string.agclio_dsh_plugin_component_missing_dependency)
            else -> err
        }
    }
    val account = connectorAccount
    val hasMenuActions = !account?.buttons.isNullOrEmpty() ||
        (latestVersion != null && onUpdate != null) ||
        onRemove != null
    ai.antigem.ui.designsystem.DsObjectCard(
        title = bundle.displayTitle,
        meta = buildString {
            append(bundle.name)
            bundle.version?.takeIf { it.isNotBlank() }?.let { append(" · v").append(it) }
            if (bundle.official) append(resources.getString(R.string.agclio_dsh_plugin_component_official_suffix))
        },
        menuLabel = resources.getString(R.string.agclio_dsh_plugin_component_actions),
        checked = bundle.enabled,
        onCheckedChange = onToggle.takeIf { !busy && bundle.readOnlyReason == null },
        menu = if (hasMenuActions) {
            {
                account?.buttons?.forEach { button ->
                    val buttonEnabled = !connectorBusy && when (button.commandKind) {
                        "open" -> !account.operation?.authorizationUrl.isNullOrBlank()
                        "cancel" -> account.operation != null
                        else -> true
                    }
                    val leading = when (button.commandKind) {
                        "open" -> DsRoundedIcons.External
                        "cancel" -> DsRoundedIcons.Close
                        "start" -> DsRoundedIcons.Link
                        else -> null
                    }
                    ai.antigem.ui.designsystem.DsActionItem(
                        text = { Text(button.label) },
                        leadingIcon = leading?.let { icon -> { Icon(icon, null) } },
                        enabled = buttonEnabled,
                        onClick = { onConnectorButton(account, button) },
                    )
                }
                if (latestVersion != null && onUpdate != null) {
                    ai.antigem.ui.designsystem.DsActionItem(
                        text = { Text(resources.getString(R.string.agclio_dsh_plugin_component_update_version, latestVersion)) },
                        leadingIcon = { Icon(DsRoundedIcons.Download, null) },
                        enabled = !busy,
                        onClick = { onUpdate.invoke(latestVersion) },
                    )
                }
                if (onRemove != null) {
                    ai.antigem.ui.designsystem.DsActionItem(
                        text = { Text(resources.getString(R.string.agclio_dsh_plugin_component_uninstall)) },
                        leadingIcon = { Icon(DsRoundedIcons.Delete, null) },
                        destructive = true,
                        enabled = !busy,
                        onClick = onRemove,
                    )
                }
            }
        } else null,
        footer = {
            readableError?.let { err ->
                Text(err, style = AgclioDesign.typography.rowSubtitle, color = AppColors.danger)
            }
            bundle.readOnlyReason?.takeIf { it.isNotBlank() }?.let {
                Text(it, style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            bundle.description?.takeIf { it.isNotBlank() }?.let {
                Text(it, style = AgclioDesign.typography.rowSubtitle)
            }
            account?.let { acc ->
                Text(
                    text = resources.getString(R.string.agclio_dsh_plugin_component_connector_status, acc.badge?.takeIf { it.isNotBlank() } ?: connectorPhaseLabel(resources, acc.phase)),
                    style = MaterialTheme.typography.labelLarge,
                )
                listOfNotNull(acc.statusText, acc.detail, acc.noticeText, acc.failureText)
                    .filter { it.isNotBlank() }
                    .forEach { line ->
                        Text(
                            text = line,
                            style = AgclioDesign.typography.rowSubtitle,
                            color = if (line == acc.failureText) AppColors.danger else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
            }
        },
    )
}

private fun connectorPhaseLabel(resources: android.content.res.Resources, phase: String): String = when (phase) {
    "connected" -> resources.getString(R.string.agclio_dsh_plugin_component_connector_connected)
    "connecting" -> resources.getString(R.string.agclio_dsh_plugin_component_connector_connecting)
    "checking" -> resources.getString(R.string.agclio_dsh_plugin_component_connector_checking)
    "unavailable" -> resources.getString(R.string.agclio_dsh_plugin_component_connector_unavailable)
    "disconnected" -> resources.getString(R.string.agclio_dsh_plugin_component_connector_disconnected)
    else -> phase
}

private val CONNECTOR_LOOPBACK_HOSTS = setOf("127.0.0.1", "localhost", "::1", "[::1]")

internal fun openConnectorAuthorizationUrl(context: Context, rawUrl: String): String? {
    val uri = runCatching { Uri.parse(rawUrl) }.getOrNull() ?: return context.getString(R.string.agclio_dsh_plugin_component_connector_invalid_link)
    val scheme = uri.scheme?.lowercase()
    val host = uri.host?.lowercase()
    val allowed = scheme == "https" || (scheme == "http" && host != null && host in CONNECTOR_LOOPBACK_HOSTS)
    if (!allowed) return context.getString(R.string.agclio_dsh_plugin_component_connector_bad_scheme)
    return runCatching {
        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        null
    }.getOrElse { err ->
        err.message ?: context.getString(R.string.agclio_dsh_plugin_component_connector_browser_failed)
    }
}

@Composable
internal fun DshInstallPluginDialog(
    registries: DshPluginRegistries,
    onDismiss: () -> Unit,
    onInstall: (spec: String, registry: String?) -> Unit
) {
    val resources = LocalResources.current
    var spec by remember { mutableStateOf("") }
    var regTab by remember { mutableIntStateOf(0) } // 0: mirror, 1: official, 2: default

    SettingsSheet(
        title = resources.getString(R.string.agclio_dsh_plugin_component_dialog_install),
        onDismiss = onDismiss,
        footer = {
            DsActionPair(
                secondaryLabel = resources.getString(R.string.accounts_ui_cancel),
                primaryLabel = resources.getString(R.string.agclio_dsh_plugin_component_install),
                primaryEnabled = spec.trim().isNotEmpty(),
                onSecondary = onDismiss,
                onPrimary = {
                    val reg = when (regTab) {
                        0 -> registries.mirror
                        1 -> registries.official
                        else -> null
                    }
                    onInstall(spec.trim(), reg)
                }
            )
        }
    ) {
        DsTextField(
            value = spec,
            onValueChange = { spec = it },
            label = resources.getString(R.string.agclio_dsh_plugin_component_source_label),
            placeholder = resources.getString(R.string.agclio_dsh_plugin_component_source_placeholder)
        )
        DsSettingsGroup(1) {
            DsOptionRow(
                title = resources.getString(R.string.agclio_dsh_plugin_component_source_title),
                options = listOf(
                    DsSegmentOption(0, resources.getString(R.string.agclio_dsh_plugin_component_source_mirror)),
                    DsSegmentOption(1, resources.getString(R.string.agclio_dsh_plugin_component_source_npm)),
                    DsSegmentOption(2, resources.getString(R.string.agclio_dsh_plugin_component_source_default))
                ),
                selected = regTab,
                onSelect = { regTab = it }
            )
        }
    }
}
