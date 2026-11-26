package ai.antigem.ui.settings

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
    var selectedReadmeUrl by remember { mutableStateOf<Pair<String, String>?>(null) } // Pair(Title, URL)

    LaunchedEffect(Unit) {
        onSearch("")
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.95f)
                .fillMaxHeight(0.88f),
            shape = RoundedCornerShape(24.dp),
            color = dsGroupedCardColor(),
            tonalElevation = 0.dp
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(20.dp)
            ) {
                // Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(40.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(AppColors.primary.copy(alpha = 0.12f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Storefront,
                                contentDescription = null,
                                tint = AppColors.primary,
                                modifier = Modifier.size(22.dp)
                            )
                        }
                        Column {
                            Text(
                                text = stringResource(R.string.cascade_mcp_catalog_dialog_cascade_mcp_catalog),
                                fontSize = 18.sp,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = stringResource(R.string.cascade_mcp_catalog_dialog_1_click_model_context_protocol_integrations),
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                            )
                        }
                    }
                    DsIconButton(
                        icon = Icons.Default.Close,
                        label = stringResource(R.string.accounts_ui_close),
                        onClick = onDismiss
                    )
                }

                Spacer(modifier = Modifier.height(14.dp))

                SettingsSearch(
                    query = searchQuery,
                    onQueryChange = {
                        searchQuery = it
                        onSearch(it)
                    },
                    hint = stringResource(R.string.cascade_mcp_catalog_dialog_search_mcp_packages_e_g_firebase_bigquery)
                )

                Spacer(modifier = Modifier.height(14.dp))

                // Plugins List
                if (isLoading && availablePlugins.isEmpty()) {
                    Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        DsLoadingRow(label = stringResource(R.string.cascade_mcp_catalog_dialog_loading_available_mcp_catalog))
                    }
                } else if (availablePlugins.isEmpty()) {
                    Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        DsEmptyState(
                            icon = Icons.Outlined.Storefront,
                            title = stringResource(R.string.cascade_mcp_catalog_dialog_no_mcp_packages_found_matching, searchQuery.toString())
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        items(availablePlugins, key = { it.id.ifBlank { it.title } }) { plugin ->
                            val isAlreadyInstalled = existingServers.any {
                                it.name.equals(plugin.id, ignoreCase = true) ||
                                it.name.equals(plugin.title, ignoreCase = true)
                            }
                            val isInstalling = installingPluginId == plugin.id

                            CascadePluginCard(
                                plugin = plugin,
                                isInstalled = isAlreadyInstalled,
                                isInstalling = isInstalling,
                                onInstall = { onInstallPlugin(plugin) },
                                onViewReadme = {
                                    if (plugin.readme.isNotBlank()) {
                                        selectedReadmeUrl = plugin.title to plugin.readme
                                    }
                                }
                            )
                        }
                    }
                }
            }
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
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
        ),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = plugin.title,
                            fontSize = 14.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        if (plugin.trustLevel.isNotBlank()) {
                            DsStatusPill(
                                label = plugin.trustLevel,
                                tone = DsStatusTone.NEUTRAL
                            )
                        }
                    }
                    Text(
                        text = stringResource(R.string.cascade_mcp_catalog_dialog_id, plugin.id.toString()),
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                // Install or Installed badge
                if (isInstalled) {
                    DsStatusPill(
                        label = stringResource(R.string.claude_settings_screen_installed),
                        tone = DsStatusTone.SUCCESS,
                        icon = Icons.Default.Check
                    )
                } else {
                    DsButton(
                        text = stringResource(R.string.claude_settings_screen_install),
                        onClick = onInstall,
                        kind = DsButtonKind.PRIMARY,
                        enabled = !isInstalling,
                        loading = isInstalling,
                        leadingIcon = Icons.Default.Add,
                        minHeight = 32.dp
                    )
                }
            }

            Text(
                text = plugin.description,
                fontSize = 12.5.sp,
                lineHeight = 17.sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f)
            )

            // Transport type info & Readme button
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                val localPlugin = plugin.local
                val remoteTemplate = plugin.remote?.template
                if (localPlugin != null && localPlugin.commands.isNotEmpty()) {
                    val cmd = localPlugin.commands.values.firstOrNull()?.template
                    Text(
                        text = stringResource(R.string.cascade_mcp_catalog_dialog_stdio, (cmd?.command ?: "CLI").toString(), ((cmd?.args ?: emptyList()).take(2).joinToString(" ")).toString()),
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                } else if (remoteTemplate != null) {
                    Text(
                        text = stringResource(R.string.cascade_mcp_catalog_dialog_remote, remoteTemplate.serverUrl.toString()),
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = AppColors.info,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                }

                if (plugin.readme.isNotBlank()) {
                    DsButton(
                        text = "README",
                        onClick = onViewReadme,
                        kind = DsButtonKind.TEXT,
                        leadingIcon = Icons.Outlined.Description,
                        minHeight = 32.dp
                    )
                }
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

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.92f)
                .fillMaxHeight(0.82f),
            shape = RoundedCornerShape(20.dp),
            color = dsGroupedCardColor(),
            tonalElevation = 0.dp
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(18.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = title,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    DsIconButton(
                        icon = Icons.Default.Close,
                        label = stringResource(R.string.accounts_ui_close),
                        onClick = onDismiss
                    )
                }

                DsHairlineDivider(modifier = Modifier.padding(vertical = 10.dp))

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                ) {
                    if (isLoading) {
                        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            DsLoadingRow(label = "正在加载 README…")
                        }
                    } else if (error != null) {
                        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text(text = error ?: stringResource(R.string.markdown_content_error), color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
                        }
                    } else if (!content.isNullOrBlank()) {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .verticalScroll(rememberScrollState())
                        ) {
                            MarkdownContent(content = content ?: "")
                        }
                    }
                }
            }
        }
    }
}
