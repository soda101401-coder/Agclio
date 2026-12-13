package ai.antigem.ui.agents

import android.text.format.Formatter
import ai.antigem.core.resources.R
import ai.antigem.data.agent.acp.AcpAgentInstaller
import ai.antigem.data.agent.acp.AcpCatalogEntry
import ai.antigem.data.agent.acp.AcpChatBackend
import ai.antigem.data.agent.acp.AcpInstallState
import ai.antigem.data.agent.acp.AcpPreferences
import ai.antigem.data.agent.acp.AcpProvider
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.QuotaGreen
import ai.antigem.ui.components.AcpAgentIcon
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSlidingSelector
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsTextFieldColors
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.SettingsDesign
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

private enum class AcpCatalogFilter(val label: String) {
    ALL("全部"),
    INSTALLED("已安装"),
    BINARY("二进制"),
    PACKAGE("npx / uvx"),
}

@Composable
internal fun AcpDiscoveredCandidatesSection(
    discovered: List<AcpProvider>,
    enabledList: List<AgentKind>,
    providers: List<AcpProvider>,
    catalogById: Map<String, AcpCatalogEntry>,
    preferences: AcpPreferences,
    backend: AcpChatBackend,
    onRunAction: (suspend () -> String) -> Unit,
) {
    val enabledBuiltIns = enabledList.mapNotNull { AcpPreferences.builtIn(it) }
    val newCandidates = discovered.filterNot { found ->
        found.id == "agy" || found.usesAgyAccount ||
            enabledBuiltIns.any { spec ->
                found.id == spec.id ||
                    (spec.registryId != null && found.registryId == spec.registryId) ||
                    found.command.firstOrNull()?.substringAfterLast('/') == spec.command.firstOrNull()
            } ||
            providers.any {
                it.command == found.command || (found.registryId != null && it.registryId == found.registryId)
            }
    }
    if (newCandidates.isEmpty()) return

    DsSectionHeader("本机已检测到 (${newCandidates.size})")
    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
        newCandidates.forEach { candidate ->
            val catalogEntry = candidate.registryId?.let { catalogById[it] }
            SettingsContentCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    AcpAgentIcon(
                        registryId = candidate.registryId,
                        name = candidate.name,
                        iconUrl = candidate.iconUrl ?: catalogEntry?.iconUrl,
                    )
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = candidate.name,
                            style = AgclioDesign.typography.rowTitle,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = candidate.command.joinToString(" "),
                            style = AgclioDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    DsButton(
                        text = "一键添加",
                        kind = DsButtonKind.PRIMARY,
                        minHeight = 34.dp,
                        onClick = {
                            val saved = candidate.copy(
                                id = AcpPreferences.newId(),
                                enabled = true,
                                iconUrl = candidate.iconUrl ?: catalogEntry?.iconUrl,
                            )
                            preferences.save(saved)
                            onRunAction {
                                val result = backend.probe(saved)
                                val auth = result.authState ?: if (result.offersLogin) "需登录" else "已就绪"
                                listOfNotNull("已添加 ${saved.name}", result.version, "ACP v${result.protocol}", auth).joinToString(" · ")
                            }
                        }
                    )
                }
            }
        }
    }
}

@Composable
internal fun AcpOfficialCatalogSection(
    catalog: List<AcpCatalogEntry>,
    providersByRegistryId: Map<String, AcpProvider>,
    installStates: Map<String, AcpInstallState>,
    registryLoaded: Boolean,
    registryAvailable: Boolean,
    checking: Boolean,
    isMusl: Boolean,
    hasNode: Boolean,
    hasUv: Boolean,
    onOpenAccount: (AcpProvider) -> Unit,
    onDelete: (AcpProvider) -> Unit,
) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    var searchQuery by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf(AcpCatalogFilter.ALL) }

    DsSectionHeader("ACP 官方目录 (${catalog.size})")
    if (!registryLoaded && checking) {
        DsLoadingRow("正在加载官方 ACP 目录…")
    } else if (!registryAvailable && catalog.isEmpty()) {
        DsHintBanner(
            text = "无法连接到 ACP 官方目录，请检查网络后下拉本页重试。",
            tone = DsStatusTone.WARNING,
        )
    } else if (catalog.isNotEmpty()) {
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
            DsTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = "搜索 ${catalog.size} 个 ACP 智能体（如 Cursor、Cline、Gemini…）",
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                colors = dsTextFieldColors(dsGroupedCardColor()),
            )
            DsSlidingSelector(
                options = AcpCatalogFilter.entries.map { DsSegmentOption(it.name, it.label) },
                selected = filter.name,
                onSelect = { name ->
                    AcpCatalogFilter.entries.firstOrNull { it.name == name }?.let { filter = it }
                },
                style = DsSlidingSelectorStyle.HighContrast,
                modifier = Modifier.fillMaxWidth(),
                equalWidth = true,
            )

            if (visibleCatalog.isEmpty()) {
                SettingsContentCard {
                    Text(
                        text = "未找到匹配的 ACP 智能体",
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                DsSettingsGroup(visibleCatalog.size) { index ->
                    val entry = visibleCatalog[index]
                    val installedProvider = providersByRegistryId[entry.id]
                    val installState = installStates[entry.id]
                    val busy = installState?.running == true
                    val retry = installState?.retryInstall == true
                    val hasUpdate = installedProvider != null &&
                        entry.version.isNotBlank() &&
                        !installedProvider.version.isNullOrBlank() &&
                        installedProvider.version != entry.version
                    var menuOpen by remember(entry.id) { mutableStateOf(false) }

                    val downloadedBytes = installState?.downloadedBytes
                    val totalBytes = installState?.totalBytes
                    val extracting = installState?.extracting == true
                    val downloadFraction = if (downloadedBytes != null && totalBytes != null && totalBytes > 0L && !extracting) {
                        (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
                    } else null

                    val needsGlibcOnly = isMusl &&
                        entry.hasDownloadableBinary &&
                        entry.binaries.none { it.platform == "linux-aarch64-musl" && !it.archiveUrl.isNullOrBlank() } &&
                        entry.npx == null &&
                        entry.uvx == null

                    val metaLine = when {
                        busy && extracting -> stringResource(R.string.acp_install_extracting)
                        busy && downloadFraction != null -> stringResource(R.string.acp_install_percent, (downloadFraction * 100).toInt())
                        busy && downloadedBytes != null -> stringResource(R.string.component_transfer_received, Formatter.formatFileSize(context, downloadedBytes))
                        busy -> installState?.phase?.takeIf { it.isNotBlank() }
                            ?: stringResource(R.string.claude_settings_screen_installing)
                        installedProvider != null && hasUpdate -> "v${installedProvider.version} → v${entry.version} · ${entry.primaryDistributionLabel}"
                        installedProvider != null -> buildList {
                            if (entry.version.isNotBlank()) add("v${entry.version}")
                            add(entry.primaryDistributionLabel)
                        }.joinToString(" · ")
                        !entry.supportedOnArm64 -> buildList {
                            if (entry.version.isNotBlank()) add("v${entry.version}")
                            add("暂仅支持 x86_64")
                        }.joinToString(" · ")
                        needsGlibcOnly -> buildList {
                            if (entry.version.isNotBlank()) add("v${entry.version}")
                            add("需 glibc（如 Ubuntu / Debian）")
                        }.joinToString(" · ")
                        else -> buildList {
                            if (entry.version.isNotBlank()) add("v${entry.version}")
                            add(entry.primaryDistributionLabel)
                            if (!entry.hasDownloadableBinary && entry.npx != null && !hasNode) add("需 Node.js")
                            else if (!entry.hasDownloadableBinary && entry.uvx != null && !hasUv) add("需 uv")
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
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = entry.name,
                                    style = AgclioDesign.typography.rowTitle,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    if (installedProvider != null) {
                                        Box(
                                            Modifier
                                                .size(6.dp)
                                                .clip(CircleShape)
                                                .background(QuotaGreen)
                                        )
                                    }
                                    Text(
                                        text = metaLine,
                                        style = AgclioDesign.typography.rowSubtitle,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                if (entry.description.isNotBlank()) {
                                    Text(
                                        text = entry.description,
                                        style = AgclioDesign.typography.rowSubtitle,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }

                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                when {
                                    busy -> DsButton(
                                        text = stringResource(R.string.shared_tools_cancel),
                                        kind = DsButtonKind.SECONDARY,
                                        size = DsButtonSize.COMPACT,
                                        minHeight = 34.dp,
                                        onClick = { AcpAgentInstaller.cancel(entry.id) }
                                    )
                                    !entry.supportedOnArm64 || needsGlibcOnly -> DsButton(
                                        text = if (needsGlibcOnly) "需 glibc" else "暂不支持",
                                        kind = DsButtonKind.TEXT,
                                        size = DsButtonSize.COMPACT,
                                        minHeight = 34.dp,
                                        enabled = false,
                                        onClick = {}
                                    )
                                    retry -> DsButton(
                                        text = stringResource(R.string.shared_tools_retry),
                                        kind = DsButtonKind.PRIMARY,
                                        size = DsButtonSize.COMPACT,
                                        minHeight = 34.dp,
                                        onClick = { AcpAgentInstaller.install(context, entry) }
                                    )
                                    installedProvider == null -> DsButton(
                                        text = stringResource(R.string.shared_tools_install),
                                        kind = DsButtonKind.PRIMARY,
                                        size = DsButtonSize.COMPACT,
                                        minHeight = 34.dp,
                                        onClick = { AcpAgentInstaller.install(context, entry) }
                                    )
                                    hasUpdate -> DsButton(
                                        text = "更新",
                                        kind = DsButtonKind.PRIMARY,
                                        size = DsButtonSize.COMPACT,
                                        minHeight = 34.dp,
                                        onClick = { AcpAgentInstaller.install(context, entry) }
                                    )
                                    else -> DsButton(
                                        text = "账号",
                                        kind = DsButtonKind.TEXT,
                                        size = DsButtonSize.COMPACT,
                                        minHeight = 34.dp,
                                        onClick = { onOpenAccount(installedProvider) }
                                    )
                                }

                                if (!busy && (installedProvider != null || entry.website != null)) {
                                    Box {
                                        DsIconButton(
                                            icon = DsRoundedIcons.More,
                                            label = "${entry.name} 更多操作",
                                            onClick = { menuOpen = true },
                                            modifier = Modifier.width(32.dp).height(40.dp),
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        DsAnchoredPopup(
                                            expanded = menuOpen,
                                            onDismissRequest = { menuOpen = false },
                                            fitContent = true,
                                        ) {
                                            entry.website?.let { url ->
                                                DsActionItem(
                                                    text = { Text("打开项目主页") },
                                                    leadingIcon = { Icon(DsRoundedIcons.External, null) },
                                                    onClick = {
                                                        menuOpen = false
                                                        runCatching { uriHandler.openUri(url) }
                                                    }
                                                )
                                            }
                                            if (installedProvider != null && entry.supportedOnArm64) {
                                                DsActionItem(
                                                    text = { Text("重新安装") },
                                                    leadingIcon = { Icon(DsRoundedIcons.Download, null) },
                                                    onClick = {
                                                        menuOpen = false
                                                        AcpAgentInstaller.install(context, entry)
                                                    }
                                                )
                                                DsHairlineDivider()
                                                DsActionItem(
                                                    text = { Text("卸载并移除", color = AppColors.danger) },
                                                    leadingIcon = { Icon(DsRoundedIcons.Delete, null, tint = AppColors.danger) },
                                                    onClick = {
                                                        menuOpen = false
                                                        onDelete(installedProvider)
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
                        }
                        installState?.error?.let { err ->
                            DsHintBanner(text = err, tone = DsStatusTone.DANGER)
                        }
                    }
                }
            }
        }
    }
}
