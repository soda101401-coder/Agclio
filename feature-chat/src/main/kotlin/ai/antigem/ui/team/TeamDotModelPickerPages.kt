package ai.antigem.ui.team

import ai.antigem.core.resources.R
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.AgentBrandLogo
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsPresetChip
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSearchField
import ai.antigem.ui.designsystem.DsSheetHeader
import ai.antigem.ui.designsystem.DsSheetScrollColumn
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsSheetHeightCap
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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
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

private val DOT_TIER_SUFFIX_REGEX = Regex(
    """\s*\((Extra Low|Extra High|XHigh|Extra|Max|High|Medium|Low|Med|Thinking)\)""",
    RegexOption.IGNORE_CASE,
)

private data class DotBaseModelGroup(
    val key: String,
    val agentKind: AgentKind,
    val baseName: String,
    val representative: TeamDotModelOption,
    val variantCount: Int,
    val isSelected: Boolean,
)

private fun deduplicateDotModels(
    options: List<TeamDotModelOption>,
    isOptionSelected: (TeamDotModelOption) -> Boolean,
): List<DotBaseModelGroup> {
    val buckets = LinkedHashMap<String, MutableList<TeamDotModelOption>>()
    options.forEach { opt ->
        val baseName = opt.displayName.replace(DOT_TIER_SUFFIX_REGEX, "").trim()
            .ifBlank { opt.displayName }
        val key = "${opt.agentKind.name}:${baseName.lowercase()}"
        buckets.getOrPut(key) { mutableListOf() }.add(opt)
    }
    return buckets.map { (key, list) ->
        val first = list.first()
        val baseName = first.displayName.replace(DOT_TIER_SUFFIX_REGEX, "").trim()
            .ifBlank { first.displayName }
        val selectedItem = list.firstOrNull { isOptionSelected(it) }
        val representative = selectedItem
            ?: list.firstOrNull { it.displayName.contains("Medium", ignoreCase = true) }
            ?: first
        DotBaseModelGroup(
            key = key,
            agentKind = first.agentKind,
            baseName = if (list.size > 1) baseName else first.displayName,
            representative = representative,
            variantCount = list.size,
            isSelected = selectedItem != null,
        )
    }
}

/**
 * Level 1: Flat, cardless provider directory + cross-provider search + pinned favorites / group member pills.
 */
@Composable
internal fun DotModelProvidersPage(
    state: TeamDotUiState,
    query: String,
    onQueryChange: (String) -> Unit,
    onBack: () -> Unit,
    onOpenProvider: (AgentKind) -> Unit,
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

    DsSheetHeader(
        title = if (isGroup) {
            stringResource(R.string.team_dot_group_members_section)
        } else {
            stringResource(R.string.team_dot_models_title)
        },
        modifier = Modifier.padding(horizontal = AgclioDesign.spacing.screenHorizontal),
        leading = {
            DsCircleIconButton(
                icon = DsRoundedIcons.Back,
                contentDescription = stringResource(R.string.team_dot_hub_back_cd),
                onClick = onBack,
                size = 34.dp,
                iconSize = 18.dp,
            )
        },
    )

    DsSheetScrollColumn(
        modifier = Modifier
            .fillMaxWidth()
            .dsSheetHeightCap(0.86f),
        contentPadding = PaddingValues(bottom = AgclioDesign.spacing.lg),
        verticalArrangement = Arrangement.spacedBy(0.dp),
    ) {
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

        if (trimmedQuery.isNotEmpty()) {
            val matched = remember(rawOptions, trimmedQuery, isGroup, selectedMemberIds) {
                val filtered = rawOptions.filter { opt ->
                    opt.displayName.contains(trimmedQuery, ignoreCase = true) ||
                        opt.modelId.contains(trimmedQuery, ignoreCase = true) ||
                        providerDisplayName(opt.agentKind).contains(trimmedQuery, ignoreCase = true) ||
                        agentDisplayName(opt.agentKind).contains(trimmedQuery, ignoreCase = true)
                }
                deduplicateDotModels(filtered) { opt ->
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
                    val option = group.representative
                    val isPinned = option.groupMemberId in pinnedKeySet
                    val enabled = !isGroup || group.isSelected || selectedMemberIds.size < TeamDotPreferences.MAX_GROUP_MEMBERS
                    DotFlatSelectableRow(
                        title = group.baseName,
                        subtitle = buildModelSubtitle(
                            providerPrefix = "${providerDisplayName(option.agentKind)} (${agentDisplayName(option.agentKind)})",
                            variantCount = group.variantCount,
                        ),
                        selected = group.isSelected,
                        enabled = enabled,
                        showDivider = idx < matched.lastIndex,
                        leading = {
                            AgentBrandLogo(
                                agent = option.agentKind,
                                size = 22.dp,
                            )
                        },
                        trailingExtra = {
                            DotPinActionButton(
                                pinned = isPinned,
                                onClick = { onTogglePinnedModel(option) },
                            )
                        },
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
                deduplicateDotModels(pinnedOpts) { it.selected }
            }
            if (pinnedGroups.isNotEmpty()) {
                DotFlatSectionLabel(
                    title = stringResource(R.string.team_dot_models_pinned_section),
                    count = pinnedGroups.size,
                )
                pinnedGroups.forEachIndexed { idx, group ->
                    val option = group.representative
                    DotFlatSelectableRow(
                        title = group.baseName,
                        subtitle = "${providerDisplayName(option.agentKind)} (${agentDisplayName(option.agentKind)})",
                        selected = group.isSelected,
                        showDivider = idx < pinnedGroups.lastIndex,
                        leading = {
                            AgentBrandLogo(
                                agent = option.agentKind,
                                size = 22.dp,
                            )
                        },
                        trailingExtra = {
                            DotPinActionButton(
                                pinned = true,
                                onClick = { onTogglePinnedModel(option) },
                            )
                        },
                        onClick = { onSelectModel(option) },
                    )
                }
            }
        }

        // Flat Provider Directory (strictly grouped by AgentKind / Vendor)
        val providersByAgent = remember(rawOptions) {
            rawOptions.groupBy { it.agentKind }
        }
        val orderedProviders = remember(providersByAgent) {
            listOf(
                AgentKind.AGY,
                AgentKind.DSH,
                AgentKind.CLAUDE,
                AgentKind.CODEX,
                AgentKind.OPENCODE,
            ).filter { it in providersByAgent }
        }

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
            orderedProviders.forEachIndexed { idx, agent ->
                val agentOptions = providersByAgent[agent].orEmpty()
                val deduped = deduplicateDotModels(agentOptions) { opt ->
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
                    agent = agent,
                    subtitle = activeSolo?.let {
                        stringResource(R.string.team_dot_models_provider_current_prefix, it.baseName)
                    } ?: providerSubtitle(agent),
                    trailingText = trailingText,
                    trailingHighlight = trailingHighlight,
                    showDivider = idx < orderedProviders.lastIndex,
                    onClick = { onOpenProvider(agent) },
                )
            }
        }
    }
}

/**
 * Level 2: Flat, cardless single-provider model list.
 * Zero background tint & zero selected-only font weight on selected rows (strictly matching 06912ec4).
 */
@Composable
internal fun DotProviderModelsPage(
    state: TeamDotUiState,
    provider: AgentKind,
    onBack: () -> Unit,
    onSelectModel: (TeamDotModelOption) -> Unit,
    onToggleGroupMember: (TeamDotModelOption) -> Unit,
    onTogglePinnedModel: (TeamDotModelOption) -> Unit,
    onSelectReasoningTier: (String, String) -> Unit,
    onSelectAutoReasoning: () -> Unit,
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
        val filtered = source.filter { it.agentKind == provider }
        deduplicateDotModels(filtered) { opt ->
            if (isGroup) opt.groupMemberId in selectedMemberIds else opt.selected
        }
    }

    DsSheetHeader(
        title = "${providerDisplayName(provider)} · ${agentDisplayName(provider)}",
        subtitle = providerSubtitle(provider),
        modifier = Modifier.padding(horizontal = AgclioDesign.spacing.screenHorizontal),
        leading = {
            DsCircleIconButton(
                icon = DsRoundedIcons.Back,
                contentDescription = stringResource(R.string.team_dot_hub_back_cd),
                onClick = onBack,
                size = 34.dp,
                iconSize = 18.dp,
            )
        },
    )

    DsSheetScrollColumn(
        modifier = Modifier
            .fillMaxWidth()
            .dsSheetHeightCap(0.84f),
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
                val option = group.representative
                val isPinned = option.groupMemberId in pinnedKeySet
                val enabled = !isGroup || group.isSelected || selectedMemberIds.size < TeamDotPreferences.MAX_GROUP_MEMBERS
                val memberHandle = if (isGroup) {
                    state.groupMembers.firstOrNull { it.memberId == option.groupMemberId }?.mentionHandle
                } else null
                DotFlatSelectableRow(
                    title = group.baseName,
                    subtitle = memberHandle?.let { "@$it" }
                        ?: buildModelSubtitle(providerPrefix = null, variantCount = group.variantCount),
                    selected = group.isSelected,
                    enabled = enabled,
                    showDivider = idx < providerModels.lastIndex,
                    leading = {
                        AgentBrandLogo(
                            agent = option.agentKind,
                            size = 22.dp,
                        )
                    },
                    trailingExtra = {
                        DotPinActionButton(
                            pinned = isPinned,
                            onClick = { onTogglePinnedModel(option) },
                        )
                    },
                    onClick = {
                        if (isGroup) onToggleGroupMember(option) else onSelectModel(option)
                    },
                )
            }
        }

        // Conditional flat reasoning tier section (Solo mode, only when selected model belongs to this provider)
        val reasoningOption = state.reasoningOption
        if (!isGroup && state.coordinatorAgent == provider && reasoningOption != null) {
            Spacer(modifier = Modifier.height(AgclioDesign.spacing.sm))
            DsHairlineDivider(modifier = Modifier.padding(horizontal = AgclioDesign.spacing.screenHorizontal))
            DotFlatSectionLabel(
                title = stringResource(R.string.team_dot_reasoning_section),
                count = null,
            )
            DotFlatSelectableRow(
                title = stringResource(R.string.team_dot_reasoning_auto),
                subtitle = stringResource(R.string.team_dot_reasoning_auto_subtitle),
                selected = state.isAutoReasoning,
                showDivider = reasoningOption.choices.isNotEmpty(),
                dividerStartIndent = AgclioDesign.spacing.screenHorizontal,
                onClick = onSelectAutoReasoning,
            )
            reasoningOption.choices.forEachIndexed { idx, choice ->
                DotFlatSelectableRow(
                    title = choice.label.ifBlank { choice.id },
                    subtitle = null,
                    selected = !state.isAutoReasoning && choice.id == reasoningOption.selectedChoiceId,
                    showDivider = idx < reasoningOption.choices.lastIndex,
                    dividerStartIndent = AgclioDesign.spacing.screenHorizontal,
                    onClick = { onSelectReasoningTier(reasoningOption.optionId, choice.id) },
                )
            }
        }

        Text(
            text = stringResource(R.string.team_dot_models_provider_merged_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(
                horizontal = AgclioDesign.spacing.screenHorizontal,
                vertical = AgclioDesign.spacing.md,
            ),
        )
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
    agent: AgentKind,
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
                AgentBrandLogo(
                    agent = agent,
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
                        text = providerDisplayName(agent),
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Normal,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = agentDisplayName(agent),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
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
    Box(
        modifier = Modifier
            .size(32.dp)
            .clip(CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = DsRoundedIcons.Pin,
            contentDescription = stringResource(
                if (pinned) R.string.team_dot_models_unpin_cd else R.string.team_dot_models_pin_cd
            ),
            tint = if (pinned) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
            modifier = Modifier.size(16.dp),
        )
    }
}

@Composable
private fun buildModelSubtitle(
    providerPrefix: String?,
    variantCount: Int,
): String? {
    val parts = buildList {
        if (!providerPrefix.isNullOrBlank()) add(providerPrefix)
        if (variantCount > 1) add(stringResource(R.string.team_dot_models_variants_merged, variantCount))
    }
    return parts.joinToString(" · ").ifBlank { null }
}

@Composable
private fun providerSubtitle(agent: AgentKind): String = when (agent) {
    AgentKind.AGY -> stringResource(R.string.team_dot_provider_subtitle_agy)
    AgentKind.DSH -> stringResource(R.string.team_dot_provider_subtitle_dsh)
    AgentKind.CLAUDE -> stringResource(R.string.team_dot_provider_subtitle_claude)
    AgentKind.CODEX -> stringResource(R.string.team_dot_provider_subtitle_codex)
    AgentKind.OPENCODE -> stringResource(R.string.team_dot_provider_subtitle_opencode)
}
