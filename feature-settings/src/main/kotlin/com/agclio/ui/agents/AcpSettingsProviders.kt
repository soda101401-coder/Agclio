package com.agclio.ui.agents

import com.agclio.ui.designsystem.DsInsetDivider
import com.agclio.theme.rememberDsPopupTriggerState
import com.agclio.ui.designsystem.dsPopupMenuTrigger
import com.agclio.ui.designsystem.DsPopupSourceKind
import com.agclio.core.resources.R
import com.agclio.data.agent.acp.AcpAgentInstaller
import com.agclio.data.agent.acp.AcpCatalogEntry
import com.agclio.data.agent.acp.AcpSessionFacade
import com.agclio.data.agent.acp.AcpInstallState
import com.agclio.data.agent.acp.AcpPreferences
import com.agclio.data.agent.acp.AcpProvider
import com.agclio.data.local.LocalCliJobs
import com.agclio.data.local.RuntimeEnvironment
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.local.RuntimeLibc
import com.agclio.domain.model.AgentKind
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppColors
import com.agclio.theme.QuotaGreen
import com.agclio.ui.components.AcpAgentIcon
import com.agclio.ui.components.AgentBrandLogo
import com.agclio.ui.components.BrandLogoTone
import com.agclio.ui.components.label
import com.agclio.ui.designsystem.DsActionItem
import com.agclio.ui.designsystem.DsAnchoredPopup
import com.agclio.ui.designsystem.DsGroupedCard
import com.agclio.ui.designsystem.DsHairlineDivider
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsIconButton
import com.agclio.ui.designsystem.DsOptionRow
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsSegmentOption
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.designsystem.DsSwitch
import com.agclio.ui.settings.SettingsContentCard
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.key
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.agclio.ui.designsystem.DsExpandableContent

@Composable
internal fun AcpBuiltInModesCard(
    enabledList: List<AgentKind>,
    preferences: AcpPreferences,
    backend: AcpSessionFacade,
    runtime: RuntimeEnvironment,
    executables: Map<String, String>?,
    discovered: List<AcpProvider>,
    checking: Boolean,
) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current

    DsGroupedCard {
        Column(modifier = Modifier.padding(vertical = 16.dp)) {
            Text(
                text = stringResource(R.string.agclio_acp_providers_connection_modes),
                style = AgclioDesign.typography.rowTitle,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
            Spacer(Modifier.height(12.dp))
            DsInsetDivider(startIndent = 16.dp, endIndent = 16.dp)

            val managedAgy = LocalCliJobs.available(context) &&
                RuntimeEnvironments.independentDistro(runtime)?.libc == RuntimeLibc.GLIBC
            for ((index, agent) in enabledList.withIndex()) key(agent) {
                val builtIn = AcpPreferences.builtIn(agent)
                var selected by remember(preferences, agent) { mutableStateOf(preferences.selection(agent)) }
                val builtInInstalled = builtIn?.command?.firstOrNull()?.let { command ->
                    executables?.containsKey(command)
                }
                val nativeLabel = stringResource(R.string.agclio_acp_overview_native)
                val options = buildList {
                    add("" to nativeLabel)
                    if (builtIn != null) add("acp" to "ACP")
                }

                Column(modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        AgentBrandLogo(
                            agent = agent,
                            size = com.agclio.ui.components.BrandLogoSizes.Menu,
                            tone = BrandLogoTone.BrandColor,
                        )
                        val detectedBuiltIn = builtIn?.let { spec ->
                            discovered.firstOrNull { found ->
                                found.id == spec.id ||
                                    (spec.registryId != null && found.registryId == spec.registryId) ||
                                    found.command.firstOrNull()?.substringAfterLast('/') == spec.command.firstOrNull()
                            }
                        }
                        val builtInCmdLabel = builtIn?.command?.joinToString(" ").orEmpty()
                        val detectionLabel = stringResource(when {
                            detectedBuiltIn != null || builtInInstalled == true -> R.string.agclio_acp_providers_detected
                            checking || builtInInstalled == null -> R.string.agclio_acp_providers_checking
                            else -> R.string.agclio_acp_providers_not_detected
                        })
                        Spacer(Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = agent.label(),
                                style = AgclioDesign.typography.rowTitle,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            if (builtInCmdLabel.isNotEmpty()) {
                                Text(
                                    text = "$builtInCmdLabel · $detectionLabel",
                                    style = AgclioDesign.typography.rowSubtitle,
                                    color = if (detectedBuiltIn != null || builtInInstalled == true) QuotaGreen else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    DsOptionRow(
                        title = stringResource(R.string.agclio_acp_overview_transport),
                        options = options.map { (id, label) -> DsSegmentOption(id, label) },
                        selected = selected.takeIf { value -> options.any { it.first == value } } ?: "",
                        onSelect = { id ->
                            preferences.select(agent, id)
                            selected = id
                        },
                    )

                    val guide = builtInAcpDownloadInfo(agent)
                    val showMissingNotice = selected == "acp" && builtInInstalled == false &&
                        !(agent == AgentKind.AGY && managedAgy) && guide != null
                    DsExpandableContent(expanded = showMissingNotice) {
                        if (guide != null) {
                            Box(modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp)) {
                                com.agclio.ui.designsystem.DsConnectionNotice(
                                    title = stringResource(R.string.agclio_connection_disconnected),
                                    detail = stringResource(R.string.agclio_connection_missing_service, guide.binary),
                                    actionLabel = stringResource(R.string.agclio_connection_install_guide),
                                    onAction = { runCatching { uriHandler.openUri(guide.url) } }
                                )
                            }
                        }
                    }
                }

                if (index < enabledList.lastIndex) {
                    DsInsetDivider(startIndent = 16.dp, endIndent = 16.dp)
                }
            }
        }
    }
}

@Composable
internal fun AcpInstalledProvidersSection(
    providers: List<AcpProvider>,
    catalogById: Map<String, AcpCatalogEntry>,
    installStates: Map<String, AcpInstallState>,
    runningSessionsByProvider: Map<String, Int>,
    backend: AcpSessionFacade,
    onOpenDetail: (AcpProvider) -> Unit,
    onOpenAccount: (AcpProvider) -> Unit,
    onDelete: (AcpProvider) -> Unit,
) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current

    DsSectionHeader(stringResource(R.string.agclio_acp_providers_added_count, providers.size))
    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
        for (provider in providers) key(provider.id) {
            val catalogEntry = provider.registryId?.let { catalogById[it] }
            val running = runningSessionsByProvider[provider.id] ?: 0
            val hasUpdate = catalogEntry != null &&
                catalogEntry.version.isNotBlank() &&
                !provider.version.isNullOrBlank() &&
                catalogEntry.version != provider.version
            val installKey = provider.registryId ?: provider.id
            val installState = installStates[installKey]
            val busy = installState?.running == true
            var providerMenuOpen by remember(provider.id) { mutableStateOf(false) }

            SettingsContentCard {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onOpenDetail(provider) },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        AcpAgentIcon(
                            registryId = provider.registryId,
                            name = provider.name,
                            iconUrl = provider.iconUrl ?: catalogEntry?.iconUrl,
                        )
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = provider.name,
                                style = AgclioDesign.typography.rowTitle,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                        DsSwitch(
                            checked = provider.enabled,
                            onCheckedChange = { nextEnabled ->
                                val updated = provider.copy(enabled = nextEnabled)
                                backend.saveRegistryProvider(updated)
                            },
                            enabled = !busy
                        )
                        Box {
                            val popupTrigger = rememberDsPopupTriggerState()
                            var afterClose by remember { mutableStateOf<(() -> Unit)?>(null) }
                            val openMenu = { afterClose = null; providerMenuOpen = true }
                            DsIconButton(
                                icon = DsRoundedIcons.More,
                                label = stringResource(R.string.agclio_acp_providers_actions, provider.name),
                                onClick = openMenu,
                                modifier = Modifier.dsPopupMenuTrigger(
                                    expanded = providerMenuOpen,
                                    trigger = popupTrigger,
                                    onOpen = openMenu,
                                    kind = DsPopupSourceKind.BARE,
                                ),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            DsAnchoredPopup(
                                expanded = providerMenuOpen,
                                trigger = popupTrigger,
                                onDismissRequest = { providerMenuOpen = false },
                                onClosed = { val action = afterClose; afterClose = null; action?.invoke() },
                                fitContent = true
                            ) {
                                DsActionItem(
                                    text = { Text(stringResource(R.string.agclio_acp_providers_account)) },
                                    leadingIcon = { Icon(DsRoundedIcons.External, null) },
                                    enabled = !busy,
                                    onClick = {
                                        afterClose = { onOpenAccount(provider) }
                                        providerMenuOpen = false
                                    }
                                )
                                if (catalogEntry != null && catalogEntry.supportedOnArm64) {
                                    DsActionItem(
                                        text = { Text(if (hasUpdate) stringResource(R.string.agclio_acp_providers_update_version, catalogEntry.version) else stringResource(R.string.agclio_acp_providers_reinstall)) },
                                        leadingIcon = { Icon(DsRoundedIcons.Download, null) },
                                        enabled = !busy,
                                        onClick = {
                                            afterClose = { AcpAgentInstaller.install(context, catalogEntry, force = !hasUpdate) }
                                            providerMenuOpen = false
                                        }
                                    )
                                }
                                catalogEntry?.website?.let { url ->
                                    DsActionItem(
                                        text = { Text(stringResource(R.string.agclio_acp_providers_website)) },
                                        leadingIcon = { Icon(DsRoundedIcons.External, null) },
                                        onClick = {
                                            afterClose = { runCatching { uriHandler.openUri(url) } }
                                            providerMenuOpen = false
                                        }
                                    )
                                }
                                if (running > 0) {
                                    DsActionItem(
                                        text = { Text(stringResource(R.string.agclio_acp_providers_disconnect)) },
                                        leadingIcon = { Icon(DsRoundedIcons.Stop, null) },
                                        onClick = { afterClose = { backend.disconnectProvider(provider.id) }; providerMenuOpen = false }
                                    )
                                }
                                DsHairlineDivider()
                                DsActionItem(
                                    text = { Text(stringResource(if (provider.managedInstallDir != null) R.string.agclio_acp_providers_uninstall_remove else R.string.agclio_acp_providers_remove), color = AppColors.danger) },
                                    leadingIcon = { Icon(DsRoundedIcons.Delete, null, tint = AppColors.danger) },
                                    onClick = { afterClose = { onDelete(provider) }; providerMenuOpen = false }
                                )
                            }
                        }
                    }
                    if (busy) {
                        AcpInstallProgressBar(installState)
                    } else {
                        val install = when {
                            running > 0 -> pluralStringResource(R.plurals.agclio_acp_providers_active_sessions, running, running)
                            provider.managedInstallDir != null -> stringResource(R.string.agclio_acp_providers_managed)
                            else -> provider.command.firstOrNull()?.substringAfterLast('/')
                        }
                        val version = when {
                            hasUpdate && catalogEntry != null -> "v${provider.version} → v${catalogEntry.version}"
                            !provider.version.isNullOrBlank() -> "v${provider.version}"
                            else -> null
                        }
                        val subtitle = listOfNotNull(version, install).filter { it.isNotBlank() }.joinToString(" · ")
                        if (subtitle.isNotBlank()) Text(
                            text = subtitle,
                            style = AgclioDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    installState?.error?.let { err ->
                        DsHintBanner(text = err, tone = DsStatusTone.DANGER)
                    }
                }
            }
        }
    }
}
