package ai.antigem.ui.settings.marketplace

import ai.antigem.theme.rememberDsPopupTriggerState
import ai.antigem.ui.designsystem.dsPopupMenuTrigger
import ai.antigem.core.resources.R
import ai.antigem.data.agent.extensions.marketplace.McpPlazaPreset
import ai.antigem.data.agent.extensions.marketplace.McpRegistryEntry
import ai.antigem.data.agent.extensions.marketplace.OpenCodeNpmPluginItem
import ai.antigem.data.agent.extensions.marketplace.PluginMarketplaceSourcePreset
import ai.antigem.data.agent.extensions.marketplace.SkillsDirectoryItem
import ai.antigem.data.agent.extensions.marketplace.SkillsPlazaRepoPreset
import ai.antigem.data.agent.extensions.marketplace.UnifiedPluginItem
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsAction
import ai.antigem.ui.designsystem.DsActionGroup
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSheetScrollColumn
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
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
import ai.antigem.ui.designsystem.DsFormGroup
import ai.antigem.ui.designsystem.DsPasswordFormFieldRow
import ai.antigem.ui.designsystem.DsDisclosureHeader
import ai.antigem.ui.designsystem.DsExpandableContent

/**
 * Unified Plaza list row template:
 * leading brand icon + 1-line title + 1-line concise subtitle + single trailing action/status.
 */
@Composable
private fun PlazaUnifiedRow(
    title: String,
    subtitle: String,
    leading: @Composable () -> Unit,
    trailing: @Composable () -> Unit,
    onClick: (() -> Unit)? = null
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
    ) {
        leading()
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xxs)
        ) {
            Text(
                text = title,
                style = AgclioDesign.typography.rowTitle,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (subtitle.isNotBlank()) {
                Text(
                    text = subtitle,
                    style = AgclioDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        trailing()
    }
}

internal class PlazaItemActionState(val configured: Boolean, busy: Boolean) {
    val label = if (configured) R.string.ext_plaza_installed_configure else R.string.ext_plaza_skills_install_action
    val loading = !configured && busy

    fun onClick(onConfigure: () -> Unit, onInstall: () -> Unit): () -> Unit =
        if (configured) onConfigure else onInstall
}

internal fun UnifiedPluginItem.plazaAction(busy: Boolean) =
    PlazaItemActionState(installed || !canInstall, busy)

@Composable
private fun PlazaItemAction(
    configured: Boolean,
    onConfigure: () -> Unit,
    onInstall: () -> Unit,
    busy: Boolean = false
) {
    PlazaItemAction(PlazaItemActionState(configured, busy), onConfigure, onInstall)
}

@Composable
private fun PlazaItemAction(state: PlazaItemActionState, onConfigure: () -> Unit, onInstall: () -> Unit) {
    DsButton(
        text = stringResource(state.label),
        onClick = state.onClick(onConfigure, onInstall),
        kind = if (state.configured) DsButtonKind.TEXT else DsButtonKind.SECONDARY,
        size = DsButtonSize.COMPACT,
        loading = state.loading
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

@OptIn(ExperimentalMaterial3Api::class)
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

    PlazaUnifiedRow(
        title = preset.name,
        subtitle = preset.description,
        leading = { PlazaBrandIcon(brandHint = "${preset.id} ${preset.name}", fallbackKind = "mcp") },
        trailing = { PlazaItemAction(installed, onConfigure, onInstallClick, busy) },
        onClick = onOpenDetail
    )

    if (drawerOpen && !installed) {
        DsBottomSheet(onDismiss = onCloseDrawer, skipPartiallyExpanded = true) {
            DsSheetScrollColumn(
                contentPadding = PaddingValues(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
            ) {
                Text(
                    text = preset.name,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                DsFormGroup {
                    DsPasswordFormFieldRow(
                        label = stringResource(R.string.ext_plaza_api_key_label),
                        value = apiKey,
                        onValueChange = { apiKey = it },
                        placeholder = preset.keyPlaceholder,
                        supportingText=if(preset.sharedKeyGroup.isNotBlank())stringResource(R.string.extension_form_shared_key,preset.sharedKeyGroup)else null,
                        showDescription = stringResource(R.string.memory_manage_api_key_show),
                        hideDescription = stringResource(R.string.memory_manage_api_key_hide),
                        enabled = !busy,
                        showDivider = false
                    )
                }
                PlazaDrawerActions(busy, apiKey.isNotBlank(), onCloseDrawer) {
                    onConfirmKeyInstall(apiKey.trim())
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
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
    val firstRemote = entry.preferredRemote
    val requiredHeaders = firstRemote?.requiredHeaders.orEmpty()
    val needsDrawer = entry.isHostedPersonal || firstRemote == null || requiredHeaders.isNotEmpty()
    var customUrl by remember(entry.id) { mutableStateOf(firstRemote?.url.orEmpty()) }
    val headerMap = remember(entry.id) { mutableStateMapOf<String, String>() }
    val title = entry.title.ifBlank { entry.name }
    val subtitle = entry.description.ifBlank {
        listOfNotNull(
            firstRemote?.type?.takeIf { it.isNotBlank() },
            entry.version.takeIf { it.isNotBlank() }?.let { "v$it" }
        ).joinToString(" · ")
    }

    PlazaUnifiedRow(
        title = title,
        subtitle = subtitle,
        leading = {
            PlazaBrandIcon(
                brandHint = "${entry.source} ${entry.name} ${entry.title}",
                fallbackKind = "mcp"
            )
        },
        trailing = {
            if (!entry.canConfigureOrInstall(installed)) {
                DsStatusPill(stringResource(R.string.ext_plaza_transport), DsStatusTone.NEUTRAL)
            } else {
                PlazaItemAction(installed, onConfigure, if (needsDrawer) onToggleDrawer else onInstallDirect, busy)
            }
        },
        onClick = onOpenDetail
    )

    if (drawerOpen && !installed) {
        val showUrlField = entry.isHostedPersonal || firstRemote == null
        var optionalOpen by remember(entry.id){mutableStateOf(false)}
        val required=requiredHeaders.filter{it.isRequired}
        val optional=requiredHeaders.filterNot{it.isRequired}
        val fieldCount=(if(showUrlField)1 else 0)+required.size
        DsBottomSheet(onDismiss = onToggleDrawer, skipPartiallyExpanded = true) {
            DsSheetScrollColumn(
                contentPadding = PaddingValues(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (fieldCount > 0) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                    ) {
                        if (showUrlField) {
                            DsTextField(
                                value = customUrl,
                                onValueChange = { customUrl = it },
                                label = "MCP Endpoint URL",
                                placeholder = "https://...",
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                                enabled = !busy
                            )
                        }
                        required.forEach { spec ->
                            DsTextField(
                                value = headerMap[spec.name].orEmpty(),
                                onValueChange = { headerMap[spec.name] = it },
                                label = spec.name,
                                placeholder = spec.valueTemplate.ifBlank { spec.description.lineSequence().firstOrNull().orEmpty().take(80) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                                enabled = !busy
                            )
                        }
                    }
                }
                if (optional.isNotEmpty()) {
                    DsDisclosureHeader(
                        title = stringResource(R.string.extension_form_optional_auth),
                        expanded = optionalOpen,
                        summary = if (optional.any { !headerMap[it.name].isNullOrBlank() }) stringResource(R.string.extension_form_configured) else null,
                        onToggle = { if (!busy) optionalOpen = !optionalOpen },
                        compact = true
                    )
                    DsExpandableContent(expanded = optionalOpen) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            optional.forEachIndexed { index, spec ->
                                DsPasswordFormFieldRow(
                                    label = spec.name,
                                    value = headerMap[spec.name].orEmpty(),
                                    onValueChange = { headerMap[spec.name] = it },
                                    placeholder = spec.valueTemplate,
                                    showDescription = stringResource(R.string.memory_manage_api_key_show),
                                    hideDescription = stringResource(R.string.memory_manage_api_key_hide),
                                    enabled = !busy,
                                    showDivider = index != optional.lastIndex
                                )
                            }
                        }
                    }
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

@Composable
internal fun UnifiedSkillRepoRow(
    repo: SkillsPlazaRepoPreset,
    installed: Boolean,
    onInstall: () -> Unit,
    onOpenDetail: (() -> Unit)? = null
) {
    val subtitle = repo.description.ifBlank { repo.repo }
    PlazaUnifiedRow(
        title = repo.title,
        subtitle = subtitle,
        leading = { PlazaBrandIcon(brandHint = "${repo.id} ${repo.repo} ${repo.title}", fallbackKind = "skills") },
        trailing = { PlazaItemAction(installed, onInstall, onInstall) },
        onClick = onOpenDetail
    )
}

@Composable
internal fun TrendingSkillRow(
    item: SkillsDirectoryItem,
    installed: Boolean,
    onInstall: () -> Unit,
    onConfigure: () -> Unit,
    onOpenDetail: (() -> Unit)? = null
) {
    val subtitle = listOfNotNull(
        item.sourceRepo.takeIf { it.isNotBlank() },
        item.installs.takeIf { it > 0L }?.let {
            stringResource(R.string.ext_plaza_skills_installs_count, formatCompactCount(it))
        }
    ).joinToString(" · ")

    PlazaUnifiedRow(
        title = item.name.ifBlank { item.skillId },
        subtitle = subtitle,
        leading = { PlazaBrandIcon(brandHint = "trending skills.sh ${item.sourceRepo}", fallbackKind = "skills") },
        trailing = { PlazaItemAction(installed, onConfigure, onInstall) },
        onClick = onOpenDetail
    )
}

@Composable
internal fun UnifiedPluginSourceRow(
    preset: PluginMarketplaceSourcePreset,
    availableTargets: List<AgentKind>,
    isBusy: (AgentKind) -> Boolean,
    onAddSource: (AgentKind) -> Unit,
    onOpenRepo: () -> Unit,
    onOpenDetail: (() -> Unit)? = null
) {
    var pickerOpen by remember(preset.id) { mutableStateOf(false) }
    val anyBusy = availableTargets.any(isBusy)
    val subtitle = preset.description.ifBlank { preset.repo }

    PlazaUnifiedRow(
        title = preset.name,
        subtitle = subtitle,
        leading = { PlazaBrandIcon(brandHint = "${preset.id} ${preset.repo} ${preset.name}", fallbackKind = "plugin") },
        trailing = {
            Box {
                when (availableTargets.size) {
                    0 -> DsButton(
                        text = stringResource(R.string.ext_plaza_action_open_docs),
                        onClick = onOpenRepo,
                        kind = DsButtonKind.TEXT,
                        size = DsButtonSize.COMPACT
                    )
                    1 -> {
                        val target = availableTargets.single()
                        DsButton(
                            text = stringResource(
                                if (target == AgentKind.CODEX) R.string.ext_plaza_open_in_codex else R.string.ext_plaza_plugins_add_source
                            ),
                            onClick = { onAddSource(target) },
                            kind = DsButtonKind.SECONDARY,
                            size = DsButtonSize.COMPACT,
                            loading = isBusy(target)
                        )
                    }
                    else -> {
                        val popupTrigger = rememberDsPopupTriggerState()
                        DsButton(
                            text = stringResource(R.string.ext_plaza_plugins_add_source),
                            modifier = Modifier.dsPopupMenuTrigger(expanded = pickerOpen, trigger = popupTrigger, onOpen = { pickerOpen = true }, enabled = !anyBusy),
                            onClick = { pickerOpen = true },
                            kind = DsButtonKind.SECONDARY,
                            size = DsButtonSize.COMPACT,
                            loading = anyBusy
                        )
                        DsAnchoredPopup(
                            expanded = pickerOpen,
                            trigger = popupTrigger,
                            onDismissRequest = { pickerOpen = false },
                            fitContent = true
                        ) {
                            availableTargets.forEach { target ->
                                DsActionItem(
                                    text = {
                                        Text(if (target == AgentKind.CODEX) stringResource(R.string.ext_plaza_open_in_codex) else plazaAgentLabel(target))
                                    },
                                    enabled = !isBusy(target),
                                    onClick = {
                                        pickerOpen = false
                                        onAddSource(target)
                                    }
                                )
                            }
                        }
                    }
                }
            }
        },
        onClick = onOpenDetail
    )
}

@Composable
internal fun UnifiedNativePluginRow(
    item: UnifiedPluginItem,
    busy: Boolean,
    browseOnly: Boolean = false,
    onInstall: () -> Unit,
    onConfigure: () -> Unit,
    onOpenDetail: (() -> Unit)? = null
) {
    val subtitle = item.description.ifBlank {
        listOfNotNull(
            plazaAgentLabel(item.targetAgent),
            item.sourceLabel.takeIf { it.isNotBlank() && it != plazaAgentLabel(item.targetAgent) }
        ).joinToString(" · ")
    }

    PlazaUnifiedRow(
        title = item.displayName.ifBlank { item.name },
        subtitle = subtitle,
        leading = {
            PlazaBrandIcon(
                brandHint = "${item.targetAgent.name} ${item.name} ${item.displayName}",
                fallbackKind = "plugin",
                logoUrl = item.logoUrl
            )
        },
        trailing = {
            if (browseOnly) {
                DsButton(
                    text = stringResource(R.string.ext_plaza_details),
                    onClick = onConfigure,
                    kind = DsButtonKind.TEXT,
                    size = DsButtonSize.COMPACT
                )
            } else {
                PlazaItemAction(item.plazaAction(busy), onConfigure, onInstall)
            }
        },
        onClick = onOpenDetail
    )
}

@Composable
internal fun OpenCodeNpmRow(
    item: OpenCodeNpmPluginItem,
    onInstall: (() -> Unit)?,
    onCopy: () -> Unit,
    onOpenDetail: (() -> Unit)? = null
) {
    val subtitle = item.description.ifBlank {
        listOfNotNull(
            "OpenCode npm",
            item.version.takeIf { it.isNotBlank() }?.let { "v$it" }
        ).joinToString(" · ")
    }

    PlazaUnifiedRow(
        title = item.packageName,
        subtitle = subtitle,
        leading = { PlazaBrandIcon(brandHint = "opencode npm ${item.packageName}", fallbackKind = "plugin") },
        trailing = {
            if (onInstall != null) {
                DsButton(
                    text = stringResource(R.string.agclio_opencode_native_plugin_install),
                    onClick = onInstall,
                    kind = DsButtonKind.SECONDARY,
                    size = DsButtonSize.COMPACT
                )
            } else {
                DsButton(
                    text = stringResource(R.string.ext_plaza_plugins_opencode_copy_name),
                    onClick = onCopy,
                    kind = DsButtonKind.SECONDARY,
                    size = DsButtonSize.COMPACT,
                    leadingIcon = DsRoundedIcons.Copy
                )
            }
        },
        onClick = onOpenDetail
    )
}
