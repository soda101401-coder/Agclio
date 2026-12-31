package com.agclio.ui.team

import com.agclio.core.resources.R
import com.agclio.domain.model.AgentKind
import com.agclio.theme.AgclioDesign
import com.agclio.ui.components.ModelBrandLogo
import com.agclio.ui.components.ProviderBrandLogo
import com.agclio.ui.designsystem.DsCircleIconButton
import com.agclio.ui.designsystem.DsEmptyState
import com.agclio.ui.designsystem.DsHairlineDivider
import com.agclio.ui.designsystem.DsIconButton
import com.agclio.ui.designsystem.DsPresetChip
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSearchField
import com.agclio.ui.designsystem.DsSectionFooter
import com.agclio.ui.designsystem.DsSheetHeader
import com.agclio.ui.designsystem.DsSheetScrollColumn
import com.agclio.ui.designsystem.dsGroupedCardColor
import com.agclio.ui.designsystem.dsSheetHeightCap
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

internal data class DotSelectableModel(
    val option: TeamDotModelOption,
    val isSelected: Boolean,
)

/** Display every actual native model ID: a tier can itself be a model identity. */
internal fun selectableDotModels(
    options: List<TeamDotModelOption>,
    isOptionSelected: (TeamDotModelOption) -> Boolean,
): List<DotSelectableModel> =
    options.distinctBy { it.groupMemberId }.map { DotSelectableModel(it, isOptionSelected(it)) }

internal fun dotManufacturerGroups(options: List<TeamDotModelOption>): Map<String, List<TeamDotModelOption>> =
    options.distinctBy { it.groupMemberId }.groupBy { it.manufacturer.lowercase() }
        .values.sortedBy { it.first().manufacturer.lowercase() }
        .associateBy { it.first().manufacturer }

/**
 * Level 1: Flat, cardless provider directory + cross-provider search + pinned favorites / group member pills.
 */
@Composable
internal fun DotModelProvidersPage(
    state: TeamDotUiState,
    query: String,
    onQueryChange: (String) -> Unit,
    onBack: () -> Unit,
    onOpenProvider: (String) -> Unit,
    onSelectModel: (TeamDotModelOption) -> Unit,
    onToggleGroupMember: (TeamDotModelOption) -> Unit,
    onTogglePinnedModel: (TeamDotModelOption) -> Unit,
) {
    val isGroup = state.mode == TeamDotMode.GROUP_CHAT
    val selectedMemberIds = remember(state.groupMembers) {
        state.groupMembers.mapTo(hashSetOf()) { it.memberId }
    }
    val rawOptions = remember(isGroup, state.modelOptions, state.groupModelOptions, state.groupMembers) {
        if (isGroup) {
            (state.groupModelOptions + state.groupMembers.map {
                TeamDotModelOption(it.agentKind, it.modelId, it.displayName)
            }).distinctBy { it.groupMemberId }
        } else {
            state.modelOptions
        }
    }
    val pinnedKeySet = remember(state.pinnedModelKeys) { state.pinnedModelKeys.toHashSet() }
    val trimmedQuery = query.trim()

    Column(modifier = Modifier.fillMaxSize()) {
    DsSheetHeader(
        title = if (isGroup) {
            stringResource(R.string.team_dot_group_members_section)
        } else {
            stringResource(R.string.team_dot_models_title)
        },
        modifier = Modifier.padding(horizontal = AgclioDesign.spacing.screenHorizontal),
        leading = { DotSheetBackButton(onBack) },
    )
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AgclioDesign.spacing.screenHorizontal, vertical = AgclioDesign.spacing.xs),
    ) {
        DsSearchField(
            value = query,
            onValueChange = onQueryChange,
            placeholder = stringResource(R.string.team_dot_models_search_placeholder),
            clearDescription = stringResource(R.string.team_dot_models_search_clear_cd),
            modifier = Modifier.fillMaxWidth(),
        )
    }

    DsSheetScrollColumn(
        modifier = Modifier
            .fillMaxWidth()
            .weight(1f),
        contentPadding = PaddingValues(bottom = AgclioDesign.spacing.lg),
        verticalArrangement = Arrangement.spacedBy(0.dp),
    ) {

        if (trimmedQuery.isNotEmpty()) {
            val matched = remember(rawOptions, trimmedQuery, isGroup, selectedMemberIds) {
                val filtered = rawOptions.filter { opt ->
                    opt.displayName.contains(trimmedQuery, ignoreCase = true) ||
                        opt.modelId.contains(trimmedQuery, ignoreCase = true) ||
                        opt.manufacturer.contains(trimmedQuery, ignoreCase = true) ||
                        agentDisplayName(opt.agentKind).contains(trimmedQuery, ignoreCase = true)
                }
                selectableDotModels(filtered) { opt ->
                    if (isGroup) opt.groupMemberId in selectedMemberIds else opt.selected
                }
            }
            DotFlatSectionLabel(
                title = stringResource(R.string.team_dot_models_search_results),
                count = matched.size,
            )
            if (matched.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = AgclioDesign.spacing.screenHorizontal, vertical = AgclioDesign.spacing.lg),
                ) {
                    DsEmptyState(
                        icon = DsRoundedIcons.Search,
                        title = stringResource(R.string.team_dot_models_search_empty),
                    )
                }
            } else {
                matched.forEachIndexed { idx, group ->
                    val option = group.option
                    val isPinned = option.groupMemberId in pinnedKeySet
                    val enabled = !isGroup || group.isSelected || selectedMemberIds.size < TeamDotPreferences.MAX_GROUP_MEMBERS
                    DotModelSelectableRow(
                        group = group,
                        subtitle = "${option.manufacturer} · ${agentDisplayName(option.agentKind)}",
                        pinned = isPinned,
                        enabled = enabled,
                        showDivider = idx < matched.lastIndex,
                        onTogglePinnedModel = onTogglePinnedModel,
                        onClick = {
                            if (isGroup) onToggleGroupMember(option) else onSelectModel(option)
                        },
                    )
                }
            }
            return@DsSheetScrollColumn
        }

        // Group mode: current members strip
        if (isGroup && state.groupMembers.isNotEmpty()) {
            DotFlatSectionLabel(
                title = stringResource(R.string.team_dot_models_group_current_section),
                count = state.groupMembers.size,
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = AgclioDesign.spacing.screenHorizontal, vertical = AgclioDesign.spacing.xs),
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
            ) {
                state.groupMembers.forEach { member ->
                    DsPresetChip(
                        label = "${member.displayName} ×",
                        selected = false,
                        onClick = {
                            onToggleGroupMember(
                                TeamDotModelOption(
                                    agentKind = member.agentKind,
                                    modelId = member.modelId,
                                    displayName = member.displayName,
                                ),
                            )
                        },
                    )
                }
            }
        }

        // Solo mode: pinned models flat section (1-tap switch)
        if (!isGroup && state.pinnedModelKeys.isNotEmpty()) {
            val pinnedGroups = remember(rawOptions, state.pinnedModelKeys) {
                val pinnedOpts = state.pinnedModelKeys.mapNotNull { key ->
                    rawOptions.firstOrNull { it.groupMemberId == key }
                }
                selectableDotModels(pinnedOpts) { it.selected }
            }
            if (pinnedGroups.isNotEmpty()) {
                DotFlatSectionLabel(
                    title = stringResource(R.string.team_dot_models_pinned_section),
                    count = pinnedGroups.size,
                )
                pinnedGroups.forEachIndexed { idx, group ->
                    val option = group.option
                    DotModelSelectableRow(
                        group = group,
                        subtitle = agentDisplayName(option.agentKind),
                        pinned = true,
                        showDivider = idx < pinnedGroups.lastIndex,
                        onTogglePinnedModel = onTogglePinnedModel,
                        onClick = { onSelectModel(option) },
                    )
                }
            }
        }

        // Manufacturer directory; rows retain their native CLI routing identity.
        val providersByManufacturer = remember(rawOptions) { dotManufacturerGroups(rawOptions) }
        val orderedProviders = providersByManufacturer.keys.toList()

        if (orderedProviders.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AgclioDesign.spacing.screenHorizontal, vertical = AgclioDesign.spacing.lg),
            ) {
                DsEmptyState(
                    icon = DsRoundedIcons.Model,
                    title = stringResource(R.string.team_dot_roster_empty),
                )
            }
        } else {
            DotFlatSectionLabel(
                title = stringResource(R.string.team_dot_models_providers_section),
                count = orderedProviders.size,
            )
            orderedProviders.forEachIndexed { idx, manufacturer ->
                val agentOptions = providersByManufacturer.getValue(manufacturer)
                val sources = agentOptions.map { agentDisplayName(it.agentKind) }.distinct().joinToString(" · ")
                val deduped = selectableDotModels(agentOptions) { opt ->
                    if (isGroup) opt.groupMemberId in selectedMemberIds else opt.selected
                }
                val activeSolo = if (!isGroup) deduped.firstOrNull { it.isSelected } else null
                val groupCount = if (isGroup) deduped.count { it.isSelected } else 0

                val trailingText = when {
                    isGroup && groupCount > 0 -> stringResource(
                        R.string.team_dot_models_provider_group_selected,
                        groupCount,
                        deduped.size,
                    )
                    !isGroup && activeSolo != null -> stringResource(R.string.team_dot_models_provider_selected)
                    else -> stringResource(R.string.team_dot_models_provider_count, deduped.size)
                }
                val trailingHighlight = (isGroup && groupCount > 0) || (!isGroup && activeSolo != null)

                DotFlatProviderRow(
                    manufacturer = manufacturer,
                    subtitle = activeSolo?.let {
                        stringResource(R.string.team_dot_models_provider_current_prefix, it.option.displayName)
                    } ?: sources,
                    trailingText = trailingText,
                    trailingHighlight = trailingHighlight,
                    showDivider = idx < orderedProviders.lastIndex,
                    onClick = { onOpenProvider(manufacturer) },
                )
            }
        }
    }
    }
}

@Composable
private fun DotSheetBackButton(onBack: () -> Unit) {
    DsIconButton(
        icon = DsRoundedIcons.Back,
        label = stringResource(R.string.team_dot_hub_back_cd),
        onClick = onBack,
    )
}

@Composable
private fun DotModelSelectableRow(
    group: DotSelectableModel,
    subtitle: String?,
    pinned: Boolean,
    enabled: Boolean = true,
    showDivider: Boolean,
    onTogglePinnedModel: (TeamDotModelOption) -> Unit,
    onClick: () -> Unit,
) {
    val option = group.option
    DotFlatSelectableRow(
        title = group.option.displayName,
        subtitle = subtitle,
        selected = group.isSelected,
        enabled = enabled,
        showDivider = showDivider,
        leading = {
            ModelBrandLogo(
                modelId = option.modelId,
                displayName = option.displayName,
                size = 22.dp,
            )
        },
        trailingExtra = {
            DotPinActionButton(
                pinned = pinned,
                onClick = { onTogglePinnedModel(option) },
            )
        },
        onClick = onClick,
    )
}

/**
 * Level 2: Flat, cardless single-provider model list.
 * Zero background tint & zero selected-only font weight on selected rows (strictly matching 06912ec4).
 */
@Composable
internal fun DotProviderModelsPage(
    state: TeamDotUiState,
    provider: String,
    onBack: () -> Unit,
    onSelectModel: (TeamDotModelOption) -> Unit,
    onToggleGroupMember: (TeamDotModelOption) -> Unit,
    onTogglePinnedModel: (TeamDotModelOption) -> Unit,
    onSelectReasoningTier: (TeamDotReasoningOption, String) -> Unit,
    onSelectAutoReasoning: (TeamDotReasoningOption) -> Unit,
) {
    val isGroup = state.mode == TeamDotMode.GROUP_CHAT
    val selectedMemberIds = remember(state.groupMembers) {
        state.groupMembers.mapTo(hashSetOf()) { it.memberId }
    }
    val pinnedKeySet = remember(state.pinnedModelKeys) { state.pinnedModelKeys.toHashSet() }

    val providerModels = remember(isGroup, provider, state.modelOptions, state.groupModelOptions, state.groupMembers) {
        val source = if (isGroup) {
            (state.groupModelOptions + state.groupMembers.map {
                TeamDotModelOption(it.agentKind, it.modelId, it.displayName)
            }).distinctBy { it.groupMemberId }
        } else {
            state.modelOptions
        }
        val filtered = source.filter { it.manufacturer.equals(provider, ignoreCase = true) }
        selectableDotModels(filtered) { opt ->
            if (isGroup) opt.groupMemberId in selectedMemberIds else opt.selected
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
    DsSheetHeader(
        title = provider,
        subtitle = providerModels.map { agentDisplayName(it.option.agentKind) }.distinct().joinToString(" · "),
        modifier = Modifier.padding(horizontal = AgclioDesign.spacing.screenHorizontal),
        leading = { DotSheetBackButton(onBack) },
    )

    DsSheetScrollColumn(
        modifier = Modifier
            .fillMaxWidth()
            .weight(1f),
        contentPadding = PaddingValues(bottom = AgclioDesign.spacing.lg),
        verticalArrangement = Arrangement.spacedBy(0.dp),
    ) {
        if (providerModels.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AgclioDesign.spacing.screenHorizontal, vertical = AgclioDesign.spacing.lg),
            ) {
                DsEmptyState(
                    icon = DsRoundedIcons.Model,
                    title = stringResource(R.string.team_dot_roster_empty),
                )
            }
        } else {
            providerModels.forEachIndexed { idx, group ->
                val option = group.option
                val isPinned = option.groupMemberId in pinnedKeySet
                val enabled = !isGroup || group.isSelected || selectedMemberIds.size < TeamDotPreferences.MAX_GROUP_MEMBERS
                val memberHandle = if (isGroup) {
                    state.groupMembers.firstOrNull { it.memberId == option.groupMemberId }?.mentionHandle
                } else null
                DotModelSelectableRow(
                    group = group,
                    subtitle = memberHandle?.let { "@$it" }
                        ?: agentDisplayName(option.agentKind),
                    pinned = isPinned,
                    enabled = enabled,
                    showDivider = idx < providerModels.lastIndex,
                    onTogglePinnedModel = onTogglePinnedModel,
                    onClick = {
                        if (isGroup) onToggleGroupMember(option) else onSelectModel(option)
                    },
                )
            }
        }

        // Conditional flat reasoning tier section (Solo mode, only when selected model belongs to this provider)
        val reasoningOption = state.reasoningOption
        if (!isGroup && providerModels.any { it.isSelected } && reasoningOption != null) {
            Spacer(modifier = Modifier.height(AgclioDesign.spacing.sm))
            DsHairlineDivider(modifier = Modifier.padding(horizontal = AgclioDesign.spacing.screenHorizontal))
            DotFlatSectionLabel(
                title = stringResource(R.string.team_dot_reasoning_section),
                count = null,
            )
            DotFlatSelectableRow(
                title = stringResource(R.string.team_dot_reasoning_auto),
                subtitle = null,
                selected = state.isAutoReasoning,
                showDivider = reasoningOption.choices.isNotEmpty(),
                dividerStartIndent = AgclioDesign.spacing.screenHorizontal,
                onClick = { onSelectAutoReasoning(reasoningOption) },
            )
            reasoningOption.choices.forEachIndexed { idx, choice ->
                DotFlatSelectableRow(
                    title = choice.label.ifBlank { choice.id },
                    subtitle = null,
                    selected = !state.isAutoReasoning && choice.id == reasoningOption.selectedChoiceId,
                    showDivider = idx < reasoningOption.choices.lastIndex,
                    dividerStartIndent = AgclioDesign.spacing.screenHorizontal,
                    onClick = { onSelectReasoningTier(reasoningOption, choice.id) },
                )
            }
            if (state.isAutoReasoning) {
                DsSectionFooter(
                    text = stringResource(R.string.team_dot_reasoning_auto_subtitle),
                    modifier = Modifier.padding(
                        horizontal = AgclioDesign.spacing.screenHorizontal,
                        vertical = AgclioDesign.spacing.xs,
                    ),
                )
            }
        }


    }
    }
}

@Composable
private fun DotFlatSectionLabel(
    title: String,
    count: Int?,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = AgclioDesign.spacing.screenHorizontal,
                end = AgclioDesign.spacing.screenHorizontal,
                top = AgclioDesign.spacing.md,
                bottom = AgclioDesign.spacing.xs,
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (count != null) {
            Text(
                text = count.toString(),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun DotFlatProviderRow(
    manufacturer: String,
    subtitle: String,
    trailingText: String,
    trailingHighlight: Boolean,
    showDivider: Boolean,
    onClick: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .defaultMinSize(minHeight = 56.dp)
                .padding(horizontal = AgclioDesign.spacing.screenHorizontal, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                    .background(dsGroupedCardColor()),
                contentAlignment = Alignment.Center,
            ) {
                ProviderBrandLogo(
                    providerId = manufacturer,
                    providerName = manufacturer,
                    size = 20.dp,
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = manufacturer,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Normal,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = trailingText,
                style = MaterialTheme.typography.labelMedium,
                color = if (trailingHighlight) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Icon(
                imageVector = DsRoundedIcons.Right,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                modifier = Modifier.size(18.dp),
            )
        }
        if (showDivider) {
            DsHairlineDivider(
                modifier = Modifier.padding(
                    start = AgclioDesign.spacing.screenHorizontal + 46.dp,
                    end = AgclioDesign.spacing.screenHorizontal,
                ),
            )
        }
    }
}

@Composable
private fun DotPinActionButton(
    pinned: Boolean,
    onClick: () -> Unit,
) {
    DsIconButton(
        icon = DsRoundedIcons.Pin,
        label = stringResource(
            if (pinned) R.string.team_dot_models_unpin_cd else R.string.team_dot_models_pin_cd
        ),
        tint = if (pinned) MaterialTheme.colorScheme.primary
        else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
        iconSize = 16.dp,
        onClick = onClick,
    )
}
