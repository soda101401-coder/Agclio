package ai.antigem.ui.settings.marketplace

import ai.antigem.core.resources.R
import ai.antigem.data.agent.extensions.marketplace.McpPlazaAuthType
import ai.antigem.data.agent.extensions.marketplace.McpPlazaPreset
import ai.antigem.data.agent.extensions.marketplace.McpPlazaRegion
import ai.antigem.data.agent.extensions.marketplace.McpRegistryEntry
import ai.antigem.data.agent.extensions.marketplace.OpenCodeNpmPluginItem
import ai.antigem.data.agent.extensions.marketplace.PluginMarketplaceSourcePreset
import ai.antigem.data.agent.extensions.marketplace.SkillsDirectoryItem
import ai.antigem.data.agent.extensions.marketplace.SkillsPlazaCategory
import ai.antigem.data.agent.extensions.marketplace.SkillsPlazaRepoPreset
import ai.antigem.data.agent.extensions.marketplace.UnifiedPluginItem
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsAction
import ai.antigem.ui.designsystem.DsActionGroup
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.dsGroupedCanvasColor
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import ai.antigem.ui.designsystem.DsSpacedColumn

@Composable
private fun PlazaItemAction(
    configured: Boolean,
    onConfigure: () -> Unit,
    onInstall: () -> Unit,
    busy: Boolean = false,
    expanded: Boolean = false
) {
    val label = when {
        configured -> R.string.ext_plaza_installed_configure
        expanded -> R.string.ext_plaza_collapse
        else -> R.string.ext_plaza_skills_install_action
    }
    DsButton(
        text = stringResource(label),
        onClick = if (configured) onConfigure else onInstall,
        kind = if (configured) DsButtonKind.TEXT else DsButtonKind.SECONDARY,
        size = DsButtonSize.COMPACT,
        loading = !configured && busy
    )
}

@Composable
private fun PlazaDrawerActions(
    busy: Boolean,
    valid: Boolean,
    onCancel: () -> Unit,
    onConfirm: () -> Unit
) {
    DsActionGroup(
        actions = listOf(
            DsAction(stringResource(R.string.ext_plaza_cancel), onCancel, enabled = !busy),
            DsAction(
                stringResource(R.string.ext_plaza_confirm_add), onConfirm,
                kind = DsButtonKind.PRIMARY, enabled = !busy && valid, loading = busy
            )
        ),
        size = DsButtonSize.COMPACT
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun UnifiedMcpPresetRow(
    preset: McpPlazaPreset,
    installed: Boolean,
    drawerOpen: Boolean,
    prefilledKey: String,
    busy: Boolean,
    onInstallClick: () -> Unit,
    onConfirmKeyInstall: (String) -> Unit,
    onCloseDrawer: () -> Unit,
    onConfigure: () -> Unit,
    onOpenDetail: (() -> Unit)? = null
) {
    var apiKey by remember(preset.id, prefilledKey) { mutableStateOf(prefilledKey) }

    DsSpacedColumn(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (onOpenDetail != null) Modifier.clickable(onClick = onOpenDetail) else Modifier)
            .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
        verticalSpacing = AgclioDesign.spacing.xs
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
        ) {
            PlazaBrandIcon(brandHint = "${preset.id} ${preset.name}", fallbackKind = "mcp")
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                ) {
                    Text(
                        text = preset.name,
                        style = AgclioDesign.typography.rowTitle,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    PlazaItemAction(installed, onConfigure, onInstallClick, busy, drawerOpen)
                }

                Text(
                    text = preset.description,
                    style = AgclioDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
                ) {
                    DsStatusPill(
                        label = stringResource(if (preset.region == McpPlazaRegion.CN) R.string.ext_plaza_region_cn else R.string.ext_plaza_region_global),
                        tone = DsStatusTone.NEUTRAL
                    )
                    when (preset.authType) {
                        McpPlazaAuthType.NONE -> DsStatusPill(stringResource(R.string.ext_plaza_badge_no_key), DsStatusTone.SUCCESS, lifecycleDot = true)
                        McpPlazaAuthType.API_KEY_HEADER, McpPlazaAuthType.API_KEY_QUERY -> DsStatusPill(stringResource(R.string.ext_plaza_badge_api_key), DsStatusTone.WARNING, lifecycleDot = true)
                        McpPlazaAuthType.OAUTH -> DsStatusPill(stringResource(R.string.ext_plaza_badge_oauth), DsStatusTone.NEUTRAL, lifecycleDot = true)
                    }
                }
            }
        }

        DsExpandableContent(expanded = drawerOpen && !installed) {
            DsGroupedCard(
                modifier = Modifier.padding(top = AgclioDesign.spacing.sm),
                containerColor = dsGroupedCanvasColor(),
                contentPadding = PaddingValues(AgclioDesign.spacing.md),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
            ) {
                if (preset.sharedKeyGroup.isNotBlank()) {
                    DsHintBanner(
                        text = stringResource(R.string.ext_plaza_shared_key_hint, preset.sharedKeyGroup),
                        tone = DsStatusTone.NEUTRAL
                    )
                }
                DsTextField(
                    value = apiKey,
                    onValueChange = { apiKey = it },
                    label = stringResource(R.string.ext_plaza_api_key_label),
                    placeholder = preset.keyPlaceholder,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !busy
                )
                PlazaDrawerActions(busy, apiKey.isNotBlank(), onCloseDrawer) {
                    onConfirmKeyInstall(apiKey.trim())
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun OnlineRegistryRow(
    entry: McpRegistryEntry,
    installed: Boolean,
    drawerOpen: Boolean,
    busy: Boolean,
    onToggleDrawer: () -> Unit,
    onInstallDirect: () -> Unit,
    onInstallWithInputs: (customUrl: String?, headers: Map<String, String>) -> Unit,
    onConfigure: () -> Unit,
    onOpenDetail: (() -> Unit)? = null
) {
    val firstRemote = entry.remotes.firstOrNull { it.type.lowercase() in setOf("streamable-http", "http") } ?: entry.remotes.firstOrNull()
    val requiredHeaders = firstRemote?.requiredHeaders.orEmpty()
    val needsDrawer = entry.isHostedPersonal || firstRemote == null || requiredHeaders.any { it.isRequired }
    var customUrl by remember(entry.id) { mutableStateOf(firstRemote?.url.orEmpty()) }
    val headerMap = remember(entry.id) { mutableStateMapOf<String, String>() }

    DsSpacedColumn(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (onOpenDetail != null) Modifier.clickable(onClick = onOpenDetail) else Modifier)
            .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
        verticalSpacing = AgclioDesign.spacing.xs
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
        ) {
            PlazaBrandIcon(
                brandHint = "${entry.source} ${entry.name} ${entry.title}",
                fallbackKind = "mcp"
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                ) {
                    Text(
                        text = entry.title.ifBlank { entry.name },
                        style = AgclioDesign.typography.rowTitle,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    if (!installed && firstRemote != null && firstRemote.type.lowercase() !in setOf("http", "streamable-http")) {
                        DsStatusPill(stringResource(R.string.ext_plaza_transport), DsStatusTone.NEUTRAL)
                    } else {
                        PlazaItemAction(installed, onConfigure, if (needsDrawer) onToggleDrawer else onInstallDirect, busy, drawerOpen)
                    }
                }
                if (entry.description.isNotBlank()) {
                    Text(
                        text = entry.description,
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
                ) {
                    if (entry.isHostedPersonal) {
                        DsStatusPill(stringResource(R.string.ext_plaza_badge_hosted_personal), DsStatusTone.WARNING, lifecycleDot = true)
                    } else if (firstRemote != null) {
                        DsStatusPill(firstRemote.type, DsStatusTone.NEUTRAL)
                    }
                    if (entry.version.isNotBlank()) {
                        DsStatusPill("v${entry.version}", DsStatusTone.NEUTRAL)
                    }
                }
            }
        }

        DsExpandableContent(expanded = drawerOpen && !installed) {
            DsGroupedCard(
                modifier = Modifier.padding(top = AgclioDesign.spacing.sm),
                containerColor = dsGroupedCanvasColor(),
                contentPadding = PaddingValues(AgclioDesign.spacing.md),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
            ) {
                if (entry.isHostedPersonal || firstRemote == null) {
                    DsTextField(
                        value = customUrl,
                        onValueChange = { customUrl = it },
                        label = "MCP Endpoint URL",
                        placeholder = "https://...",
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !busy
                    )
                }
                requiredHeaders.forEach { spec ->
                    DsTextField(
                        value = headerMap[spec.name].orEmpty(),
                        onValueChange = { headerMap[spec.name] = it },
                        label = spec.name,
                        placeholder = spec.description.ifBlank { spec.valueTemplate },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !busy
                    )
                }
                val urlOk = customUrl.trim().startsWith("https://") || customUrl.trim().startsWith("http://")
                val headersOk = requiredHeaders.none { it.isRequired && headerMap[it.name].isNullOrBlank() }
                PlazaDrawerActions(busy, urlOk && headersOk, onToggleDrawer) {
                    onInstallWithInputs(customUrl.trim(), headerMap.filterValues { it.isNotBlank() })
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun UnifiedSkillRepoRow(
    repo: SkillsPlazaRepoPreset,
    installed: Boolean,
    onInstall: () -> Unit,
    onOpenDetail: (() -> Unit)? = null
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (onOpenDetail != null) Modifier.clickable(onClick = onOpenDetail) else Modifier)
            .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
    ) {
        PlazaBrandIcon(brandHint = "${repo.id} ${repo.repo} ${repo.title}", fallbackKind = "skills")
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(repo.title, style = AgclioDesign.typography.rowTitle, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(repo.repo, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                PlazaItemAction(installed, onInstall, onInstall)
            }
            Text(repo.description, style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs), verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)) {
                DsStatusPill(
                    stringResource(when {
                        repo.pinnedSkill != null -> R.string.ext_plaza_picks
                        repo.category == SkillsPlazaCategory.CN_DEV -> R.string.ext_plaza_skills_filter_cn
                        else -> R.string.ext_plaza_skills_filter_official
                    }),
                    DsStatusTone.NEUTRAL
                )
                if (repo.skillCountHint > 0) {
                    DsStatusPill(stringResource(R.string.ext_plaza_skills_repo_skills_count, repo.skillCountHint), DsStatusTone.NEUTRAL, numeric = true)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TrendingSkillRow(
    item: SkillsDirectoryItem,
    installed: Boolean,
    onInstall: () -> Unit,
    onConfigure: () -> Unit,
    onOpenDetail: (() -> Unit)? = null
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (onOpenDetail != null) Modifier.clickable(onClick = onOpenDetail) else Modifier)
            .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
    ) {
        PlazaBrandIcon(brandHint = "trending skills.sh ${item.sourceRepo}", fallbackKind = "skills")
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(item.name.ifBlank { item.skillId }, style = AgclioDesign.typography.rowTitle, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(item.sourceRepo, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                PlazaItemAction(installed, onConfigure, onInstall)
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)) {
                DsStatusPill(stringResource(R.string.ext_plaza_skills_filter_trending), DsStatusTone.NEUTRAL)
                if (item.installs > 0L) {
                    DsStatusPill(stringResource(R.string.ext_plaza_skills_installs_count, formatCompactCount(item.installs)), DsStatusTone.NEUTRAL, numeric = true)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun UnifiedPluginSourceRow(
    preset: PluginMarketplaceSourcePreset,
    availableTargets: List<AgentKind>,
    isBusy: (AgentKind) -> Boolean,
    onAddSource: (AgentKind) -> Unit,
    onOpenRepo: () -> Unit,
    onOpenDetail: (() -> Unit)? = null
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (onOpenDetail != null) Modifier.clickable(onClick = onOpenDetail) else Modifier)
            .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
    ) {
        PlazaBrandIcon(brandHint = "${preset.id} ${preset.repo} ${preset.name}", fallbackKind = "plugin")
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(preset.name, style = AgclioDesign.typography.rowTitle, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(preset.repo, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (availableTargets.size <= 1) {
                    val target = availableTargets.singleOrNull()
                    DsButton(
                        text = stringResource(if (target == null) R.string.ext_plaza_action_open_docs else R.string.ext_plaza_skills_install_action),
                        onClick = { if (target == null) onOpenRepo() else onAddSource(target) },
                        kind = if (target == null) DsButtonKind.TEXT else DsButtonKind.SECONDARY,
                        size = DsButtonSize.COMPACT,
                        loading = target != null && isBusy(target)
                    )
                }
            }
            Text(preset.description, style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs), verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)) {
                preset.targetAgents.forEach { DsStatusPill(plazaAgentLabel(it), DsStatusTone.NEUTRAL) }
                if (availableTargets.size > 1) {
                    availableTargets.forEach { target ->
                        DsButton(
                            text = "${stringResource(R.string.ext_plaza_plugins_add_source)} (${plazaAgentLabel(target)})",
                            onClick = { onAddSource(target) },
                            kind = DsButtonKind.SECONDARY,
                            size = DsButtonSize.COMPACT,
                            loading = isBusy(target)
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun UnifiedNativePluginRow(
    item: UnifiedPluginItem,
    busy: Boolean,
    browseOnly: Boolean = false,
    onInstall: () -> Unit,
    onConfigure: () -> Unit,
    onOpenDetail: (() -> Unit)? = null
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (onOpenDetail != null) Modifier.clickable(onClick = onOpenDetail) else Modifier)
            .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
    ) {
        PlazaBrandIcon(
            brandHint = "${item.targetAgent.name} ${item.name} ${item.displayName}",
            fallbackKind = "plugin",
            logoUrl = item.logoUrl
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                Text(item.displayName.ifBlank { item.name }, style = AgclioDesign.typography.rowTitle, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                if (browseOnly) {
                    DsButton(stringResource(R.string.ext_plaza_details), onConfigure, kind = DsButtonKind.TEXT, size = DsButtonSize.COMPACT)
                } else {
                    PlazaItemAction(item.installed || !item.canInstall, onConfigure, onInstall, busy)
                }
            }
            if (item.description.isNotBlank()) {
                Text(item.description, style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs), verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)) {
                if (item.installed) {
                    val state = when (item.enabled) {
                        true -> R.string.ext_plaza_enabled
                        false -> R.string.ext_plaza_disabled
                        null -> R.string.ext_plaza_skills_installed_badge
                    }
                    DsStatusPill(stringResource(state), DsStatusTone.SUCCESS, lifecycleDot = item.enabled == true)
                }
                DsStatusPill(plazaAgentLabel(item.targetAgent), DsStatusTone.NEUTRAL)
                if (item.sourceLabel.isNotBlank()) DsStatusPill(item.sourceLabel, DsStatusTone.NEUTRAL)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun OpenCodeNpmRow(
    item: OpenCodeNpmPluginItem,
    onInstall: (() -> Unit)?,
    onCopy: () -> Unit,
    onOpenDetail: (() -> Unit)? = null
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (onOpenDetail != null) Modifier.clickable(onClick = onOpenDetail) else Modifier)
            .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
    ) {
        PlazaBrandIcon(brandHint = "opencode npm ${item.packageName}", fallbackKind = "plugin")
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                Text(item.packageName, style = AgclioDesign.typography.rowTitle, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                if (onInstall != null) {
                    DsButton(stringResource(R.string.agclio_opencode_native_plugin_install), onInstall, kind = DsButtonKind.SECONDARY, size = DsButtonSize.COMPACT)
                } else {
                    DsButton("npm", onCopy, kind = DsButtonKind.SECONDARY, size = DsButtonSize.COMPACT, leadingIcon = DsRoundedIcons.Copy)
                }
            }
            if (item.description.isNotBlank()) {
                Text(item.description, style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)) {
                DsStatusPill("OpenCode npm", DsStatusTone.NEUTRAL)
                if (item.version.isNotBlank()) DsStatusPill("v${item.version}", DsStatusTone.NEUTRAL)
            }
        }
    }
}
