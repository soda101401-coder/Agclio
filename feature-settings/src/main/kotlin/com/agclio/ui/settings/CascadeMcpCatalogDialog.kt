package com.agclio.ui.settings

import com.agclio.core.resources.R
import com.agclio.data.agent.agy.AgyNativePluginManager
import com.agclio.data.remote.dto.AvailableCascadePluginDto
import com.agclio.domain.model.McpServerState
import com.agclio.theme.*
import com.agclio.ui.components.MarkdownContent
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsEmptyState
import com.agclio.ui.designsystem.DsGroupedCard
import com.agclio.ui.designsystem.DsGroupedListRow
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsLoadingRow
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSearchField
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsStatusPill
import com.agclio.ui.designsystem.DsStatusTone
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URL

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CascadeMcpCatalogDialog(
    availablePlugins: List<AvailableCascadePluginDto>,
    isLoading: Boolean,
    errorMessage: String? = null,
    installingPluginId: String?,
    existingServers: List<McpServerState>,
    onSearch: (String) -> Unit,
    onInstallPlugin: (AvailableCascadePluginDto) -> Unit,
    onDismiss: () -> Unit
) {
    val catalogText = AgentCatalogText.current()
    val context = LocalContext.current
    val pluginManager = remember(context) { AgyNativePluginManager(context) }
    var officialLogos by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var searchQuery by remember { mutableStateOf("") }
    var selectedReadmeUrl by remember { mutableStateOf<Pair<String, String>?>(null) }
    var selectedPlugin by remember { mutableStateOf<AvailableCascadePluginDto?>(null) }
    fun installed(plugin: AvailableCascadePluginDto) = existingServers.any {
        it.name.equals(plugin.id, ignoreCase = true) || it.name.equals(plugin.title, ignoreCase = true)
    }

    LaunchedEffect(Unit) {
        onSearch("")
    }
    LaunchedEffect(pluginManager) {
        officialLogos = runCatching { pluginManager.loadOfficialLogoMap() }.getOrDefault(emptyMap())
    }

    SettingsSubPage(title = stringResource(R.string.agclio_mcp_catalog_title), onBack = onDismiss, scrollContent = false) {
        DsSearchField(
            value = searchQuery,
            onValueChange = { searchQuery = it; onSearch(it) },
            placeholder = stringResource(R.string.agclio_mcp_catalog_search),
            clearDescription = stringResource(R.string.custom_system_prompt_dialog_clear),
            modifier = Modifier.fillMaxWidth()
        )
        when {
            isLoading && availablePlugins.isEmpty() -> DsLoadingRow(label = stringResource(R.string.cascade_mcp_catalog_dialog_loading_available_mcp_catalog))
            !errorMessage.isNullOrBlank() && availablePlugins.isEmpty() -> DsHintBanner(
                text = errorMessage,
                icon = DsRoundedIcons.Warning,
                tone = DsStatusTone.WARNING,
                actionLabel = "重试",
                onAction = { onSearch(searchQuery) }
            )
            availablePlugins.isEmpty() -> DsEmptyState(icon = DsRoundedIcons.Mcp, title = stringResource(R.string.agclio_mcp_catalog_empty))
            else -> LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(SettingsDesign.ItemSpacing)
            ) {
                itemsIndexed(availablePlugins, key = { index, plugin -> "${plugin.id.ifBlank { plugin.title }}_$index" }) { index, plugin ->
                    val isInstalled = installed(plugin)
                    val isInstalling = installingPluginId == plugin.id
                    val displayTitle = catalogText.name(plugin.title.ifBlank { plugin.id })
                    val logoUrl = remember(plugin.id, plugin.title, plugin.link, plugin.remote?.template?.serverUrl, officialLogos) {
                        resolveCascadeMcpLogoUrl(plugin, officialLogos)
                    }
                    DsGroupedListRow(index = index, count = availablePlugins.size) {
                        DsSettingsRow(
                            title = displayTitle,
                            subtitle = listOfNotNull(
                                plugin.id.takeIf { it.isNotBlank() },
                                if (plugin.remote?.template != null) stringResource(R.string.agclio_mcp_catalog_remote) else "Stdio"
                            ).joinToString(" · "),
                            leading = {
                                AgyPluginLogo(
                                    displayName = displayTitle,
                                    logoUrl = logoUrl,
                                    fallbackSeed = plugin.id.ifBlank { plugin.title }
                                )
                            },
                            showChevron = true,
                            trailingText = when {
                                isInstalled -> stringResource(R.string.agclio_ui_runtime_installed)
                                isInstalling -> stringResource(R.string.full_screen_local_tools_installer_installing)
                                else -> null
                            },
                            onClick = { selectedPlugin = plugin }
                        )
                    }
                }
            }
        }
    }

    selectedPlugin?.let { plugin ->
        val displayTitle = catalogText.name(plugin.title.ifBlank { plugin.id })
        val logoUrl = remember(plugin.id, plugin.title, plugin.link, plugin.remote?.template?.serverUrl, officialLogos) {
            resolveCascadeMcpLogoUrl(plugin, officialLogos)
        }
        SettingsSubPage(title = displayTitle, onBack = { selectedPlugin = null }) {
            CascadePluginCard(
                plugin = plugin,
                displayTitle = displayTitle,
                logoUrl = logoUrl,
                isInstalled = installed(plugin),
                isInstalling = installingPluginId == plugin.id,
                onInstall = { onInstallPlugin(plugin) },
                onViewReadme = { selectedReadmeUrl = displayTitle to plugin.readme }
            )
        }
    }

    // Readme viewer dialog
    selectedReadmeUrl?.let { (title, url) ->
        ReadmePreviewDialog(
            title = stringResource(R.string.settings_mcp_docs, title),
            readmeUrl = url,
            onDismiss = { selectedReadmeUrl = null }
        )
    }
}

private val GOOGLE_CLOUD_OFFICIAL_LOGO =
    "https://www.gstatic.com/antigravity/plugins/google-cloud-developer/assets/logo.svg?v=a32f73299138"
private val GENERIC_FAVICON_HOSTS = setOf(
    "github.com", "www.github.com", "raw.githubusercontent.com",
    "npmjs.com", "www.npmjs.com", "pypi.org", "localhost", "127.0.0.1"
)

private fun resolveCascadeMcpLogoUrl(
    plugin: AvailableCascadePluginDto,
    officialLogos: Map<String, String>,
): String? {
    val rawCandidates = listOf(
        plugin.id,
        plugin.title,
        plugin.title.substringBefore(" ("),
        plugin.id.removePrefix("google-cloud-").removeSuffix("-mcp"),
    )
    for (raw in rawCandidates) {
        val key = AgyNativePluginManager.normalizeCatalogKey(raw)
        if (key.isEmpty()) continue
        officialLogos[key]?.let { return it }
    }
    val idLower = plugin.id.lowercase()
    val titleLower = plugin.title.lowercase()
    if (idLower.startsWith("google-cloud-") || idLower in setOf("cloudrun", "cloud-run", "bigquery", "gke", "gcloud") ||
        titleLower.startsWith("cloud ") || titleLower.startsWith("google cloud")) {
        return officialLogos["googleclouddeveloper"] ?: GOOGLE_CLOUD_OFFICIAL_LOGO
    }
    val candidateUrls = listOfNotNull(
        plugin.link.takeIf { it.isNotBlank() },
        plugin.remote?.template?.serverUrl?.takeIf { it.isNotBlank() }
    )
    for (rawUrl in candidateUrls) {
        val host = runCatching { URL(rawUrl).host.lowercase() }.getOrNull() ?: continue
        if (host.isBlank() || host in GENERIC_FAVICON_HOSTS) continue
        val rootDomain = host.removePrefix("mcp.").removePrefix("api.").removePrefix("docs.").removePrefix("www.")
        if (rootDomain.isNotBlank()) {
            return "https://www.google.com/s2/favicons?domain=$rootDomain&sz=128"
        }
    }
    return null
}

@Composable
private fun CascadePluginCard(
    plugin: AvailableCascadePluginDto,
    displayTitle: String,
    logoUrl: String?,
    isInstalled: Boolean,
    isInstalling: Boolean,
    onInstall: () -> Unit,
    onViewReadme: () -> Unit
) {
    val catalogText = AgentCatalogText.current()
    val secondaryMeta = listOfNotNull(
        plugin.id.takeIf { it.isNotBlank() && it != displayTitle },
        plugin.trustLevel.takeIf { it.isNotBlank() }?.let {
            stringResource(R.string.agclio_mcp_catalog_trust, catalogText.trustLevel(it))
        }
    ).joinToString(" · ")

    DsGroupedCard(
        contentPadding = PaddingValues(AgclioDesign.spacing.cardPadding),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
        ) {
            AgyPluginLogo(
                displayName = displayTitle,
                logoUrl = logoUrl,
                fallbackSeed = plugin.id.ifBlank { plugin.title }
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xxs)) {
                if (secondaryMeta.isNotBlank()) {
                    Text(
                        text = secondaryMeta,
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (plugin.description.isNotBlank()) {
                    Text(
                        text = catalogText.description(plugin.description),
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }
        if (isInstalled) DsStatusPill(label = stringResource(R.string.agclio_ui_runtime_installed), tone = DsStatusTone.SUCCESS)
        else DsButton(text = stringResource(R.string.agclio_mcp_catalog_install), onClick = onInstall, kind = DsButtonKind.PRIMARY,
            enabled = !isInstalling, loading = isInstalling, modifier = Modifier.fillMaxWidth())
    }
    val localPlugin = plugin.local
    val remoteTemplate = plugin.remote?.template
    val hasCommandOrRemote = (localPlugin != null && localPlugin.commands.isNotEmpty()) || remoteTemplate != null
    if (hasCommandOrRemote || plugin.readme.isNotBlank()) {
        DsGroupedCard {
            if (hasCommandOrRemote) {
                Column(Modifier.padding(AgclioDesign.spacing.cardPadding), verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                    if (localPlugin != null && localPlugin.commands.isNotEmpty()) {
                        val cmd = localPlugin.commands.values.firstOrNull()?.template
                        Text(
                            text = "Stdio",
                            style = AgclioDesign.typography.rowTitle,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(listOfNotNull(cmd?.command, cmd?.args?.joinToString(" ")).joinToString(" "),
                            style = AgclioDesign.typography.codeInline, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (remoteTemplate != null) {
                        Text(
                            text = stringResource(R.string.agclio_mcp_catalog_remote),
                            style = AgclioDesign.typography.rowTitle,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(remoteTemplate.serverUrl.toString(), style = AgclioDesign.typography.codeInline, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            if (hasCommandOrRemote && plugin.readme.isNotBlank()) {
                com.agclio.ui.designsystem.DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
            }
            if (plugin.readme.isNotBlank()) {
                DsSettingsRow(title = "README", icon = DsRoundedIcons.File, showChevron = true, onClick = onViewReadme)
            }
        }
    }
}

@Composable
fun ReadmePreviewDialog(
    title: String,
    readmeUrl: String,
    onDismiss: () -> Unit
) {
    var content by remember { mutableStateOf<String?>(null) }
    var isLoading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }

    val coroutineScope = rememberCoroutineScope()

    LaunchedEffect(readmeUrl) {
        coroutineScope.launch {
            isLoading = true
            error = null
            try {
                val text = withContext(Dispatchers.IO) {
                    com.agclio.data.local.GitHubNetworkHelper.fetchTextWithFailover(
                        directUrl = readmeUrl,
                        userAgent = "Agclio-Android"
                    ).getOrThrow()
                }
                content = text
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: e.javaClass.simpleName
            } finally {
                isLoading = false
            }
        }
    }

    SettingsSubPage(title = title, onBack = onDismiss) {
        when {
            isLoading -> DsLoadingRow(label = stringResource(R.string.agclio_mcp_catalog_readme_loading))
            error != null -> DsHintBanner(text = stringResource(R.string.agclio_mcp_catalog_readme_error, error.orEmpty()), tone = DsStatusTone.DANGER)
            !content.isNullOrBlank() -> SettingsContentCard { MarkdownContent(content = content.orEmpty()) }
            else -> DsEmptyState(icon = DsRoundedIcons.File, title = stringResource(R.string.agclio_mcp_catalog_readme_empty))
        }
    }
}
