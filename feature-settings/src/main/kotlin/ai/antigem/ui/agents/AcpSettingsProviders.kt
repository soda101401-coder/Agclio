package ai.antigem.ui.agents

import ai.antigem.core.resources.R
import ai.antigem.data.agent.acp.AcpAgentInstaller
import ai.antigem.data.agent.acp.AcpCatalogEntry
import ai.antigem.data.agent.acp.AcpChatBackend
import ai.antigem.data.agent.acp.AcpInstallState
import ai.antigem.data.agent.acp.AcpPreferences
import ai.antigem.data.agent.acp.AcpProvider
import ai.antigem.data.local.LocalCliJobs
import ai.antigem.data.local.RuntimeEnvironment
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.RuntimeLibc
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.QuotaGreen
import ai.antigem.ui.components.AcpAgentIcon
import ai.antigem.ui.components.AgentBrandLogo
import ai.antigem.ui.components.BrandLogoTone
import ai.antigem.ui.components.label
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.settings.SettingsContentCard
import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ai.antigem.ui.designsystem.DsExpandableContent

@Composable
internal fun AcpBuiltInModesCard(
    enabledList: List<AgentKind>,
    preferences: AcpPreferences,
    backend: AcpChatBackend,
    discovered: List<AcpProvider>,
    registryLoaded: Boolean,
    checking: Boolean,
) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current

    DsGroupedCard {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = stringResource(R.string.agclio_acp_providers_connection_modes),
                style = AgclioDesign.typography.rowTitle,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.height(12.dp))
            DsHairlineDivider()

            val runtime by remember(context) { RuntimeEnvironments.observeCurrent(context) }
                .collectAsState(initial = RuntimeEnvironments.current(context))
            val cliJobs by remember(context) { LocalCliJobs.observe(context) }.collectAsState(initial = emptyMap())
            val managedAgy = LocalCliJobs.available(context) &&
                RuntimeEnvironments.independentDistro(runtime)?.libc == RuntimeLibc.GLIBC
            enabledList.forEachIndexed { index, agent ->
                val builtIn = AcpPreferences.builtIn(agent)
                var selected by remember(preferences, agent) { mutableStateOf(preferences.selection(agent)) }
                val agyCompletion = cliJobs["agy"]?.takeUnless { it.running }.takeIf { agent == AgentKind.AGY }
                val builtInInstalled by produceState<Boolean?>(null, builtIn, runtime, selected, agyCompletion) {
                    value = null
                    val bin = builtIn?.command?.firstOrNull()
                    if (selected == "acp" && bin != null) {
                        value = withContext(Dispatchers.IO) {
                            val executor = runtime
                            executor.isInstalled && executor.supportsStdio && try {
                                executor.resolveExecutable(bin, executor.homePath)
                                true
                            } catch (_: java.io.IOException) {
                                false
                            }
                        }
                    }
                }
                val nativeLabel = stringResource(R.string.agclio_acp_overview_native)
                val options = buildList {
                    add("" to nativeLabel)
                    if (builtIn != null) add("acp" to "ACP")
                }

                Column(modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        AgentBrandLogo(
                            agent = agent,
                            size = ai.antigem.ui.components.BrandLogoSizes.Menu,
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
                            detectedBuiltIn != null -> R.string.agclio_acp_providers_detected
                            !registryLoaded || checking -> R.string.agclio_acp_providers_checking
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
                                    color = if (detectedBuiltIn != null) QuotaGreen else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    DsAdaptiveSlidingSelector(
                        options = options.map { (id, label) -> DsSegmentOption(id, label) },
                        selected = selected.takeIf { value -> options.any { it.first == value } } ?: "",
                        onSelect = { id ->
                            preferences.select(agent, id)
                            selected = id
                            if (agent == AgentKind.AGY && id == "acp") backend.prepareAgyConnection()
                        },
                        style = DsSlidingSelectorStyle.HighContrast,
                    )

                    val guide = builtInAcpDownloadInfo(agent)
                    val showMissingNotice = selected == "acp" && builtInInstalled == false &&
                        !(agent == AgentKind.AGY && managedAgy) && guide != null
                    DsExpandableContent(expanded = showMissingNotice) {
                        if (guide != null) {
                            Spacer(Modifier.height(8.dp))
                            ai.antigem.ui.designsystem.DsConnectionNotice(
                                title = stringResource(R.string.agclio_connection_disconnected),
                                detail = stringResource(R.string.agclio_connection_missing_service, guide.binary),
                                actionLabel = stringResource(R.string.agclio_connection_install_guide),
                                onAction = { runCatching { uriHandler.openUri(guide.url) } }
                            )
                        }
                    }
                }

                if (index < enabledList.lastIndex) {
                    DsHairlineDivider()
                }
            }
        }
    }
}

@Composable
internal fun AcpInstalledProvidersSection(
    providers: List<AcpProvider>,
    catalogById: Map<String, AcpCatalogEntry>,
    sessions: Map<String, AcpChatBackend.SessionState>,
    installStates: Map<String, AcpInstallState>,
    providerProbes: Map<String, AcpChatBackend.Probe>,
    currentRuntime: RuntimeEnvironment,
    preferences: AcpPreferences,
    backend: AcpChatBackend,
    checking: Boolean,
    onRunAction: (suspend () -> String) -> Unit,
    onOpenDetail: (AcpProvider) -> Unit,
    onOpenAccount: (AcpProvider) -> Unit,
    onEdit: (AcpProvider) -> Unit,
    onDelete: (AcpProvider) -> Unit,
) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current

    DsSectionHeader(stringResource(R.string.agclio_acp_providers_added_count, providers.size))
    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
        providers.forEach { provider ->
            val catalogEntry = provider.registryId?.let { catalogById[it] }
            val running = sessions.values.count {
                it.transcript.provider.id == provider.id && (it.busy || it.connected)
            }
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
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                if (provider.enabled) {
                                    Box(
                                        Modifier
                                            .size(7.dp)
                                            .clip(CircleShape)
                                            .background(QuotaGreen)
                                    )
                                }
                                Text(
                                    text = provider.name,
                                    style = AgclioDesign.typography.rowTitle,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                            }
                        }
                        if (hasUpdate && catalogEntry != null && !busy) {
                            DsButton(
                                text = stringResource(R.string.agclio_acp_providers_update),
                                kind = DsButtonKind.PRIMARY,
                                minHeight = 32.dp,
                                onClick = { AcpAgentInstaller.install(context, catalogEntry) },
                            )
                        } else {
                            DsSwitch(
                                checked = provider.enabled,
                                onCheckedChange = { preferences.save(provider.copy(enabled = it)) }
                            )
                        }
                        Box {
                            DsIconButton(
                                icon = DsRoundedIcons.More,
                                label = stringResource(R.string.agclio_acp_providers_actions, provider.name),
                                onClick = { providerMenuOpen = true },
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            DsAnchoredPopup(
                                expanded = providerMenuOpen,
                                onDismissRequest = { providerMenuOpen = false },
                                fitContent = true
                            ) {
                                DsActionItem(
                                    text = { Text(stringResource(R.string.agclio_acp_providers_account)) },
                                    leadingIcon = { Icon(DsRoundedIcons.External, null) },
                                    enabled = !busy,
                                    onClick = {
                                        providerMenuOpen = false
                                        onOpenAccount(provider)
                                    }
                                )
                                DsActionItem(
                                    text = { Text(stringResource(R.string.agclio_acp_providers_check)) },
                                    leadingIcon = { Icon(DsRoundedIcons.Refresh, null) },
                                    enabled = !checking && !busy,
                                    onClick = {
                                        providerMenuOpen = false
                                        onRunAction {
                                            val result = backend.probe(provider)
                                            val auth = when {
                                                result.authState.equals("authenticated", ignoreCase = true) -> context.getString(R.string.agclio_acp_providers_signed_in)
                                                result.authState.equals("unauthenticated", ignoreCase = true) -> context.getString(R.string.agclio_acp_providers_signed_out)
                                                result.authState != null -> result.authState
                                                result.offersLogin -> context.getString(R.string.agclio_acp_providers_login_unknown)
                                                else -> context.getString(R.string.agclio_acp_providers_login_unreported)
                                            }
                                            listOfNotNull(provider.name, result.version, "ACP v${result.protocol}", auth).joinToString(" · ")
                                        }
                                    }
                                )
                                if (catalogEntry != null && catalogEntry.supportedOnArm64) {
                                    DsActionItem(
                                        text = { Text(if (hasUpdate) stringResource(R.string.agclio_acp_providers_update_version, catalogEntry.version) else stringResource(R.string.agclio_acp_providers_reinstall)) },
                                        leadingIcon = { Icon(DsRoundedIcons.Download, null) },
                                        enabled = !busy,
                                        onClick = {
                                            providerMenuOpen = false
                                            AcpAgentInstaller.install(context, catalogEntry)
                                        }
                                    )
                                }
                                DsActionItem(
                                    text = { Text(stringResource(R.string.agclio_acp_providers_edit)) },
                                    leadingIcon = { Icon(DsRoundedIcons.Edit, null) },
                                    onClick = { providerMenuOpen = false; onEdit(provider) }
                                )
                                catalogEntry?.website?.let { url ->
                                    DsActionItem(
                                        text = { Text(stringResource(R.string.agclio_acp_providers_website)) },
                                        leadingIcon = { Icon(DsRoundedIcons.External, null) },
                                        onClick = {
                                            providerMenuOpen = false
                                            runCatching { uriHandler.openUri(url) }
                                        }
                                    )
                                }
                                if (running > 0) {
                                    DsActionItem(
                                        text = { Text(stringResource(R.string.agclio_acp_providers_disconnect)) },
                                        leadingIcon = { Icon(DsRoundedIcons.Stop, null) },
                                        onClick = { providerMenuOpen = false; backend.disconnectProvider(provider.id) }
                                    )
                                }
                                DsHairlineDivider()
                                DsActionItem(
                                    text = { Text(stringResource(if (provider.managedInstallDir != null) R.string.agclio_acp_providers_uninstall_remove else R.string.agclio_acp_providers_remove), color = AppColors.danger) },
                                    leadingIcon = { Icon(DsRoundedIcons.Delete, null, tint = AppColors.danger) },
                                    onClick = { providerMenuOpen = false; onDelete(provider) }
                                )
                            }
                        }
                    }
                    if (busy) {
                        AcpInstallProgressBar(installState)
                    } else {
                        val cachedProbe = providerProbes["${currentRuntime.id}:${provider.id}"]
                        val auth = when {
                            cachedProbe?.authState.equals("authenticated", ignoreCase = true) ->
                                cachedProbe?.accountLabel?.let { stringResource(R.string.agclio_acp_providers_signed_in_as, it) }
                                    ?: stringResource(R.string.agclio_acp_providers_signed_in)
                            cachedProbe?.authState.equals("unauthenticated", ignoreCase = true) -> stringResource(R.string.agclio_acp_providers_signed_out)
                            else -> null
                        }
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
                        val subtitle = listOfNotNull(auth, version, install).filter { it.isNotBlank() }.joinToString(" · ")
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
