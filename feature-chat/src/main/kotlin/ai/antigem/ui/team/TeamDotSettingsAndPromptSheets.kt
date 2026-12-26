package ai.antigem.ui.team

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.AgentBrandLogo
import ai.antigem.ui.components.MarkdownContent
import ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.designsystem.DsDangerRow
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsFullScreenDialog
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsOptionRow
import ai.antigem.ui.designsystem.DsPageFrame
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionFooter
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSegmentedContent
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSheetHeader
import ai.antigem.ui.designsystem.DsSheetScrollColumn
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.DsTopBar
import ai.antigem.ui.designsystem.DsTopBarIconButton
import ai.antigem.ui.designsystem.LocalPageHeaderHeight
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsSheetHeightCap
import ai.antigem.ui.designsystem.dsTextFieldColors
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

@Composable
internal fun DotPersonaPage(
    state: TeamDotUiState,
    onBack: () -> Unit,
    onSelectChatStyle: (DotChatStyle) -> Unit,
    onOpenDotMemory: () -> Unit,
    onSetBuiltInEnabled: (Boolean) -> Unit,
    onOpenBuiltInPrompt: () -> Unit,
    onUpdateCustomInstructions: (String) -> Unit,
) {
    DsSheetHeader(
        title = stringResource(R.string.team_dot_profile_persona_title),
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

    val styleOptions = listOf(
        Triple(
            DotChatStyle.NATURAL_CHAT,
            stringResource(R.string.team_dot_style_natural),
            stringResource(R.string.team_dot_style_natural_subtitle),
        ),
        Triple(
            DotChatStyle.CONCISE_DIRECT,
            stringResource(R.string.team_dot_style_concise),
            stringResource(R.string.team_dot_style_concise_subtitle),
        ),
        Triple(
            DotChatStyle.PLAYFUL_BUDDY,
            stringResource(R.string.team_dot_style_playful),
            stringResource(R.string.team_dot_style_playful_subtitle),
        ),
    )

    DsSheetScrollColumn(
        modifier = Modifier
            .fillMaxWidth()
            .dsSheetHeightCap(0.84f),
        contentPadding = PaddingValues(
            horizontal = AgclioDesign.spacing.screenHorizontal,
            vertical = AgclioDesign.spacing.sm,
        ),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
    ) {
        DsSectionHeader(title = stringResource(R.string.team_dot_style_section))
        Column(modifier = Modifier.fillMaxWidth()) {
            styleOptions.forEachIndexed { index, (style, title, subtitle) ->
                DotFlatSelectableRow(
                    title = title,
                    subtitle = subtitle,
                    selected = state.dotChatStyle == style,
                    showDivider = index < styleOptions.lastIndex,
                    horizontalPadding = 4.dp,
                    dividerStartIndent = 4.dp,
                    onClick = { onSelectChatStyle(style) },
                )
            }
        }

        DsSectionHeader(title = stringResource(R.string.team_dot_context_memory_section))
        val memoryRowCount = if (state.dotBuiltInEnabled) 3 else 2
        DsSettingsGroup(count = memoryRowCount, dividerStartIndent = 54.dp) { index ->
            when (index) {
                0 -> DsSettingsRow(
                    title = stringResource(R.string.team_dot_memory_title),
                    subtitle = stringResource(R.string.team_dot_memory_subtitle),
                    icon = DsRoundedIcons.Memory,
                    showChevron = true,
                    onClick = onOpenDotMemory,
                )
                1 -> DsSettingsRow(
                    title = stringResource(R.string.team_dot_builtin_prompt_title),
                    subtitle = stringResource(
                        if (state.dotBuiltInTemplate == null) R.string.team_dot_builtin_prompt_default_badge
                        else R.string.team_dot_builtin_prompt_custom_badge
                    ),
                    icon = DsRoundedIcons.Context,
                    trailing = { DsSwitch(state.dotBuiltInEnabled, onSetBuiltInEnabled) },
                )
                else -> DsSettingsRow(
                    title = stringResource(R.string.team_dot_builtin_prompt_view_edit),
                    subtitle = stringResource(R.string.team_dot_builtin_prompt_view_edit_subtitle),
                    icon = DsRoundedIcons.File,
                    showChevron = true,
                    onClick = onOpenBuiltInPrompt,
                )
            }
        }

        var customContextDraft by remember(state.dotCustomInstructions) {
            mutableStateOf(state.dotCustomInstructions)
        }
        DsTextField(
            value = customContextDraft,
            onValueChange = { next ->
                customContextDraft = next
                onUpdateCustomInstructions(next)
            },
            label = stringResource(R.string.team_dot_custom_context_label),
            placeholder = stringResource(R.string.team_dot_custom_context_placeholder),
            singleLine = false,
            minLines = 3,
            maxLines = 6,
            modifier = Modifier.fillMaxWidth(),
            colors = dsTextFieldColors(dsGroupedCardColor()),
        )
        Spacer(modifier = Modifier.height(AgclioDesign.spacing.sm))
    }
}

@Composable
internal fun DotSettingsPage(
    state: TeamDotUiState,
    onBack: () -> Unit,
    onSetMode: (TeamDotMode) -> Unit,
    onOpenProviders: () -> Unit,
    onSetRoutingPolicy: (GroupRoutingPolicy) -> Unit,
    onSetMaxRelayRounds: (Int) -> Unit,
    onSetWorkProfile: (DotWorkProfile) -> Unit,
    onSelectBubbleStyle: (DotBubbleStyle) -> Unit,
    onStartNewTopic: () -> Unit,
    onClearHistory: () -> Unit,
) {
    DsSheetHeader(
        title = stringResource(R.string.team_dot_hub_title),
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
        contentPadding = PaddingValues(
            horizontal = AgclioDesign.spacing.screenHorizontal,
            vertical = AgclioDesign.spacing.sm,
        ),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
    ) {
        TeamDotModeSelector(state.mode, onSetMode)

        if (state.mode == TeamDotMode.GROUP_CHAT) {
            val isAutoRelay = state.groupRoutingPolicy == GroupRoutingPolicy.AUTO_RELAY
            DsSettingsGroup(count = if (isAutoRelay) 3 else 2) { index ->
                when (index) {
                    0 -> DsSettingsRow(
                        title = stringResource(R.string.team_dot_group_members_section),
                        subtitle = if (state.groupMembers.isNotEmpty()) {
                            stringResource(R.string.team_dot_hub_members_count, state.groupMembers.size)
                        } else {
                            stringResource(R.string.team_dot_group_members_hint)
                        },
                        icon = DsRoundedIcons.Model,
                        showChevron = true,
                        onClick = onOpenProviders,
                    )
                    1 -> DsOptionRow(
                        title = stringResource(R.string.team_dot_group_routing_section),
                        options = listOf(
                            DsSegmentOption(GroupRoutingPolicy.AUTONOMOUS, stringResource(R.string.team_dot_routing_autonomous)),
                            DsSegmentOption(GroupRoutingPolicy.ROUND_ROBIN, stringResource(R.string.team_dot_routing_round_robin)),
                            DsSegmentOption(GroupRoutingPolicy.MENTION_ONLY, stringResource(R.string.team_dot_routing_mention)),
                            DsSegmentOption(GroupRoutingPolicy.AUTO_RELAY, stringResource(R.string.team_dot_routing_auto_relay)),
                        ),
                        selected = state.groupRoutingPolicy,
                        onSelect = onSetRoutingPolicy,
                    )
                    else -> DsOptionRow(
                        title = stringResource(R.string.team_dot_group_max_rounds_section),
                        options = (3..5).map { DsSegmentOption(it, stringResource(R.string.team_dot_group_round_value, it)) },
                        selected = state.maxRelayRounds,
                        onSelect = onSetMaxRelayRounds,
                    )
                }
            }
        } else {
            val reasoningSuffix = state.reasoningOption?.let { opt ->
                val tier = if (state.isAutoReasoning) {
                    stringResource(R.string.team_dot_reasoning_auto)
                } else {
                    opt.choices.firstOrNull { it.id == opt.selectedChoiceId }?.let { it.label.ifBlank { it.id } }
                        ?: stringResource(R.string.team_dot_reasoning_auto)
                }
                " · $tier"
            }.orEmpty()
            DsSettingsGroup(count = 1) {
                DsSettingsRow(
                    title = stringResource(R.string.team_dot_models_title),
                    subtitle = "${providerDisplayName(state.coordinatorAgent)} · ${state.coordinatorDisplayName}$reasoningSuffix",
                    leading = {
                        AgentBrandLogo(
                            agent = state.coordinatorAgent,
                            size = 20.dp,
                        )
                    },
                    showChevron = true,
                    onClick = onOpenProviders,
                )
            }
        }

        DsSettingsGroup(count = 1) {
            DsOptionRow(
                title = stringResource(R.string.team_dot_work_profile_section),
                options = listOf(
                    DsSegmentOption(DotWorkProfile.PURE_CHAT, stringResource(R.string.team_dot_work_profile_pure_chat)),
                    DsSegmentOption(DotWorkProfile.WORK, stringResource(R.string.team_dot_work_profile_work)),
                ),
                selected = state.dotWorkProfile,
                onSelect = onSetWorkProfile,
            )
        }
        DsSectionFooter(
            text = stringResource(
                if (state.dotWorkProfile == DotWorkProfile.PURE_CHAT) R.string.team_dot_work_profile_pure_chat_hint
                else R.string.team_dot_work_profile_work_hint
            ),
        )

        DsSettingsGroup(count = 1) {
            DotBubbleStylePickerRow(
                selected = state.dotBubbleStyle,
                onSelect = onSelectBubbleStyle,
            )
        }
        DsSectionFooter(text = stringResource(R.string.team_dot_bubble_style_hint))

        val fastTarget = state.fastVoiceTarget?.takeIf { it.modelId.isNotBlank() }
        DsSettingsGroup(count = if (fastTarget == null) 1 else 2) { index ->
            when {
                fastTarget != null && index == 0 -> DsSettingsRow(
                    title = stringResource(R.string.team_dot_voice_fast_section),
                    subtitle = fastTarget.displayName,
                    trailing = { DsStatusPill(label = stringResource(R.string.team_dot_voice_fast_badge)) },
                )
                else -> DsSettingsRow(
                    title = stringResource(R.string.team_dot_new_topic),
                    subtitle = stringResource(R.string.team_dot_new_topic_subtitle),
                    icon = DsRoundedIcons.Refresh,
                    onClick = onStartNewTopic,
                )
            }
        }
        DsDangerRow(
            label = stringResource(R.string.team_dot_clear_history),
            detail = stringResource(R.string.team_dot_clear_history_subtitle),
            icon = DsRoundedIcons.Delete,
            enabled = state.timeline.isNotEmpty(),
            onClick = onClearHistory,
        )
        Spacer(modifier = Modifier.height(AgclioDesign.spacing.sm))
    }
}

@Composable
private fun DotBubbleStylePickerRow(
    selected: DotBubbleStyle,
    onSelect: (DotBubbleStyle) -> Unit,
) {
    val isDark = ai.antigem.theme.isAppInDarkTheme()
    val options = listOf(
        DotBubbleStyle.APPLE_BLUE to stringResource(R.string.team_dot_bubble_style_apple_blue),
        DotBubbleStyle.QQ_BLUE to stringResource(R.string.team_dot_bubble_style_qq_blue),
        DotBubbleStyle.WECHAT_GREEN to stringResource(R.string.team_dot_bubble_style_wechat_green),
        DotBubbleStyle.MINIMAL_WHITE to stringResource(R.string.team_dot_bubble_style_minimal_white),
        DotBubbleStyle.COOL_GRAY to stringResource(R.string.team_dot_bubble_style_cool_gray),
    )
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
    ) {
        Text(
            text = stringResource(R.string.team_dot_bubble_style_section),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            options.forEach { (style, label) ->
                val palette = resolveDotBubblePalette(style, isDark)
                val isSelected = selected == style
                val chipShape = RoundedCornerShape(AgclioDesign.radii.pill)
                val borderColor = if (isSelected) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (isDark) 0.45f else 0.55f)
                }
                val bgColor = if (isSelected) {
                    MaterialTheme.colorScheme.primary.copy(alpha = if (isDark) 0.16f else 0.08f)
                } else {
                    MaterialTheme.colorScheme.surface.copy(alpha = if (isDark) 0.35f else 0.65f)
                }
                Row(
                    modifier = Modifier
                        .clip(chipShape)
                        .background(bgColor)
                        .border(if (isSelected) 1.5.dp else 0.75.dp, borderColor, chipShape)
                        .clickable { onSelect(style) }
                        .padding(horizontal = 11.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(12.dp)
                            .clip(CircleShape)
                            .background(palette.userBackground)
                            .border(
                                0.5.dp,
                                MaterialTheme.colorScheme.onSurface.copy(alpha = 0.22f),
                                CircleShape,
                            ),
                    )
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

/**
 * Pure flat full-bleed selectable row:
 * - Zero card wrapper
 * - Zero persistent selected background fill
 * - Zero selected-only font weight or color jump (strictly aligned with commit 06912ec4)
 * - Trailing checkmark indicates selection cleanly
 */
@Composable
internal fun DotFlatSelectableRow(
    title: String,
    subtitle: String?,
    selected: Boolean,
    showDivider: Boolean,
    onClick: () -> Unit,
    enabled: Boolean = true,
    horizontalPadding: Dp = AgclioDesign.spacing.screenHorizontal,
    dividerStartIndent: Dp = AgclioDesign.spacing.screenHorizontal + 34.dp,
    leading: (@Composable () -> Unit)? = null,
    trailingExtra: (@Composable () -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val titleColor = if (enabled) colors.onSurface else colors.onSurface.copy(alpha = AgclioDesign.alpha.disabled)
    val subColor = if (enabled) colors.onSurfaceVariant else colors.onSurfaceVariant.copy(alpha = AgclioDesign.alpha.disabled)

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .selectable(
                    selected = selected,
                    enabled = enabled,
                    role = Role.RadioButton,
                    onClick = onClick,
                )
                .defaultMinSize(minHeight = 52.dp)
                .padding(horizontal = horizontalPadding, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
            if (leading != null) {
                Box(
                    modifier = Modifier.size(24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    leading()
                }
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Normal,
                    color = titleColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = subColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (trailingExtra != null) {
                trailingExtra()
            }
            Box(
                modifier = Modifier.size(20.dp),
                contentAlignment = Alignment.Center,
            ) {
                if (selected) {
                    Icon(
                        imageVector = DsRoundedIcons.Check,
                        contentDescription = null,
                        tint = colors.primary,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
        if (showDivider) {
            DsHairlineDivider(
                modifier = Modifier.padding(start = dividerStartIndent, end = horizontalPadding),
            )
        }
    }
}

@Composable
internal fun TeamDotBuiltInPromptSheet(
    state: TeamDotUiState,
    onSave: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val original = state.dotBuiltInTemplate ?: DEFAULT_DOT_BUILTIN_TEMPLATE
    var draft by remember(original) { mutableStateOf(original) }
    var previewMode by remember { mutableStateOf(true) }
    val isDefault = draft == DEFAULT_DOT_BUILTIN_TEMPLATE
    val dirty = draft != original

    DsFullScreenDialog(onDismissRequest = onDismiss) {
        DsPageFrame(
            modifier = Modifier.imePadding(),
            overlayHeader = true,
            header = {
                Column {
                    DsTopBar(
                        title = stringResource(R.string.team_dot_builtin_prompt_title),
                        navigationIcon = DsRoundedIcons.Close,
                        navigationDescription = stringResource(R.string.accounts_ui_close),
                        onNavigateBack = onDismiss,
                    ) {
                        DsTopBarIconButton(
                            icon = DsRoundedIcons.Refresh,
                            contentDescription = stringResource(R.string.team_dot_builtin_prompt_reset),
                            enabled = !isDefault,
                            onClick = { draft = DEFAULT_DOT_BUILTIN_TEMPLATE },
                        )
                        DsTopBarIconButton(
                            icon = DsRoundedIcons.Check,
                            contentDescription = stringResource(R.string.team_dot_builtin_prompt_save),
                            enabled = dirty,
                            onClick = {
                                onSave(draft)
                                onDismiss()
                            },
                        )
                    }
                    DsAdaptiveSlidingSelector(
                        options = listOf(
                            DsSegmentOption(true, stringResource(R.string.team_dot_builtin_prompt_preview)),
                            DsSegmentOption(false, stringResource(R.string.team_dot_builtin_prompt_edit)),
                        ),
                        selected = previewMode,
                        onSelect = { previewMode = it },
                        modifier = Modifier.fillMaxWidth().padding(
                            horizontal = AgclioDesign.spacing.screenHorizontal,
                            vertical = AgclioDesign.spacing.xs,
                        ),
                    )
                }
            },
        ) {
            val headerHeight = LocalPageHeaderHeight.current
            DsSegmentedContent(
                selected = previewMode,
                indexOf = { if (it) 0 else 1 },
                modifier = Modifier.fillMaxSize(),
                label = "team_dot_builtin_prompt_mode",
            ) { isPreview ->
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(
                            horizontal = AgclioDesign.spacing.screenHorizontal,
                        )
                        .padding(
                            top = headerHeight + AgclioDesign.spacing.sm,
                            bottom = AgclioDesign.spacing.lg,
                        ),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                ) {
                    if (isPreview) {
                        val rendered = remember(draft, state.dotChatStyle) {
                            renderDotBuiltInTemplate(draft, state.dotChatStyle, isComplex = false)
                        }
                        if (rendered.isBlank()) {
                            DsEmptyState(
                                icon = DsRoundedIcons.File,
                                title = stringResource(R.string.team_dot_builtin_prompt_empty),
                            )
                        } else {
                            SelectionContainer { MarkdownContent(content = rendered) }
                        }
                    } else {
                        DsTextField(
                            value = draft,
                            onValueChange = { draft = it.take(4_000) },
                            placeholder = stringResource(R.string.team_dot_builtin_prompt_placeholder),
                            singleLine = false,
                            minLines = 10,
                            maxLines = 18,
                            modifier = Modifier.fillMaxWidth(),
                            colors = dsTextFieldColors(dsGroupedCardColor()),
                        )
                        DsSectionFooter(text = stringResource(R.string.team_dot_builtin_prompt_token_hint))
                    }
                    DsSectionFooter(text = stringResource(R.string.team_dot_builtin_prompt_sheet_subtitle))
                }
            }
        }
    }
}
