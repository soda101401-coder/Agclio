package ai.antigem.ui.settings

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsHintBanner
import androidx.compose.foundation.lazy.itemsIndexed

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.animation.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import ai.antigem.data.remote.dto.AvailableCascadePluginDto
import ai.antigem.domain.model.McpServerState
import ai.antigem.theme.*
import ai.antigem.ui.components.MarkdownContent
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.dsGroupedCardColor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URL

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CascadeMcpCatalogDialog(
    availablePlugins: List<AvailableCascadePluginDto>,
    isLoading: Boolean,
    installingPluginId: String?,
    existingServers: List<McpServerState>,
    onSearch: (String) -> Unit,
    onInstallPlugin: (AvailableCascadePluginDto) -> Unit,
    onDismiss: () -> Unit
) {
    var searchQuery by remember { mutableStateOf("") }
    var selectedReadmeUrl by remember { mutableStateOf<Pair<String, String>?>(null) }
    var selectedPlugin by remember { mutableStateOf<AvailableCascadePluginDto?>(null) }
    fun installed(plugin: AvailableCascadePluginDto) = existingServers.any {
        it.name.equals(plugin.id, ignoreCase = true) || it.name.equals(plugin.title, ignoreCase = true)
    }

    LaunchedEffect(Unit) {
        onSearch("")
    }

    SettingsSubPage(title = stringResource(R.string.agclio_mcp_catalog_title), onBack = onDismiss, scrollContent = false) {
        SettingsSearch(query = searchQuery, onQueryChange = { searchQuery = it; onSearch(it) }, hint = stringResource(R.string.agclio_mcp_catalog_search))
        when {
            isLoading && availablePlugins.isEmpty() -> DsLoadingRow(label = stringResource(R.string.cascade_mcp_catalog_dialog_loading_available_mcp_catalog))
            availablePlugins.isEmpty() -> DsEmptyState(icon = DsRoundedIcons.Mcp, title = stringResource(R.string.agclio_mcp_catalog_empty))
            else -> LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(SettingsDesign.ItemSpacing)
            ) {
                itemsIndexed(availablePlugins, key = { _, plugin -> plugin.id.ifBlank { plugin.title } }) { index, plugin ->
                    val isInstalled = installed(plugin)
                    val isInstalling = installingPluginId == plugin.id
                    Surface(shape = SettingsDesign.groupShape(index, availablePlugins.size),
                        color = dsGroupedCardColor(), modifier = Modifier.fillMaxWidth()) {
                        DsSettingsRow(title = plugin.title.ifBlank { plugin.id },
                            subtitle = listOfNotNull(plugin.id.takeIf { it.isNotBlank() },
                                if (plugin.remote?.template != null) "远程" else "Stdio").joinToString(" · "),
                            icon = DsRoundedIcons.Mcp, showChevron = true,
                            trailingText = when {
                                isInstalled -> stringResource(R.string.agclio_ui_runtime_installed)
                                isInstalling -> stringResource(R.string.full_screen_local_tools_installer_installing)
                                else -> null
                            },
                            onClick = { selectedPlugin = plugin })
                    }
                }
            }
        }
    }

    selectedPlugin?.let { plugin ->
        SettingsSubPage(title = plugin.title.ifBlank { plugin.id }, onBack = { selectedPlugin = null }) {
            CascadePluginCard(plugin = plugin, isInstalled = installed(plugin), isInstalling = installingPluginId == plugin.id,
                onInstall = { onInstallPlugin(plugin) },
                onViewReadme = { selectedReadmeUrl = plugin.title to plugin.readme })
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

@Composable
private fun CascadePluginCard(
    plugin: AvailableCascadePluginDto,
    isInstalled: Boolean,
    isInstalling: Boolean,
    onInstall: () -> Unit,
    onViewReadme: () -> Unit
) {
    SettingsGroupCard {
        Column(Modifier.padding(SettingsDesign.PageGutter), verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)) {
            if (plugin.id.isNotBlank() && plugin.id != plugin.title)
                Text(plugin.id, style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (plugin.trustLevel.isNotBlank()) Text(stringResource(R.string.agclio_mcp_catalog_trust, plugin.trustLevel), style = MaterialTheme.typography.bodySmall)
            if (plugin.description.isNotBlank()) Text(plugin.description, style = MaterialTheme.typography.bodyMedium)
            if (isInstalled) DsStatusPill(label = stringResource(R.string.agclio_ui_runtime_installed), tone = DsStatusTone.SUCCESS)
            else DsButton(text = stringResource(R.string.agclio_mcp_catalog_install), onClick = onInstall, kind = DsButtonKind.PRIMARY,
                enabled = !isInstalling, loading = isInstalling, modifier = Modifier.fillMaxWidth())
        }
    }
    SettingsGroupCard {
        Column(Modifier.padding(SettingsDesign.PageGutter), verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
            val localPlugin = plugin.local
            val remoteTemplate = plugin.remote?.template
            if (localPlugin != null && localPlugin.commands.isNotEmpty()) {
                val cmd = localPlugin.commands.values.firstOrNull()?.template
                Text("Stdio", style = AntiGemDesign.typography.rowTitle)
                Text(listOfNotNull(cmd?.command, cmd?.args?.joinToString(" ")).joinToString(" "),
                    style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
            }
            if (remoteTemplate != null) {
                Text("远程", style = AntiGemDesign.typography.rowTitle)
                Text(remoteTemplate.serverUrl.toString(), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
            }
            if (plugin.readme.isNotBlank()) DsSettingsRow(title = "README", icon = DsRoundedIcons.File,
                showChevron = true, onClick = onViewReadme)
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
                    val conn = URL(readmeUrl).openConnection()
                    conn.connectTimeout = 8000
                    conn.readTimeout = 8000
                    conn.getInputStream().bufferedReader().use { it.readText() }
                }
                content = text
            } catch (e: Exception) {
                error = "无法加载 README：${e.message}"
            } finally {
                isLoading = false
            }
        }
    }

    SettingsSubPage(title = title, onBack = onDismiss) {
        when {
            isLoading -> DsLoadingRow(label = stringResource(R.string.agclio_mcp_catalog_readme_loading))
            error != null -> DsHintBanner(text = error.orEmpty(), tone = DsStatusTone.DANGER)
            !content.isNullOrBlank() -> SettingsContentCard { MarkdownContent(content = content.orEmpty()) }
            else -> DsEmptyState(icon = DsRoundedIcons.File, title = stringResource(R.string.agclio_mcp_catalog_readme_empty))
        }
    }
}
