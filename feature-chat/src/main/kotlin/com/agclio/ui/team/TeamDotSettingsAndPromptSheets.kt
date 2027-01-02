package com.agclio.ui.team

import com.agclio.core.resources.R
import com.agclio.theme.AgclioDesign
import com.agclio.ui.components.AgentBrandLogo
import com.agclio.ui.components.MarkdownContent
import com.agclio.ui.designsystem.DsAdaptiveSlidingSelector
import com.agclio.ui.designsystem.DsAnimatedSelectionCheck
import androidx.activity.compose.BackHandler
import com.agclio.ui.designsystem.DsChoiceRow
import com.agclio.ui.designsystem.DsCircleIconButton
import com.agclio.ui.designsystem.DsConfirmDialog
import com.agclio.ui.designsystem.DsMorphingContent
import com.agclio.ui.designsystem.DsDangerRow
import com.agclio.ui.designsystem.DsEmptyState
import com.agclio.ui.designsystem.DsFullScreenDialog
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScopeUpdatedState
import com.agclio.ui.designsystem.rememberDsFocusOverlayState
import com.agclio.ui.designsystem.DsHairlineDivider
import com.agclio.ui.designsystem.DsIconButton
import com.agclio.ui.designsystem.DsOptionRow
import com.agclio.ui.designsystem.DsPageFrame
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSectionFooter
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsSegmentOption
import com.agclio.ui.designsystem.DsSegmentedContent
import com.agclio.ui.designsystem.DsSettingsGroup
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsSheetHeader
import com.agclio.ui.designsystem.DsSheetScrollColumn
import com.agclio.ui.designsystem.DsStatusPill
import com.agclio.ui.designsystem.DsSwitch
import com.agclio.ui.designsystem.DsTextField
import com.agclio.ui.designsystem.DsTopBar
import com.agclio.ui.designsystem.DsTopBarIconButton
import com.agclio.ui.designsystem.LocalPageHeaderHeight
import com.agclio.ui.designsystem.dsGroupedCardColor
import com.agclio.ui.designsystem.dsSheetHeightCap
import com.agclio.ui.designsystem.dsTextFieldColors
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

private const val MAX_DOT_CUSTOM_INSTRUCTIONS_CHARS = 1_200

@Composable
internal fun DotPersonaPage(
    state: TeamDotUiState,
    onBack: () -> Unit,
    onUpdateDotProfile: (String, String) -> Unit = { _, _ -> },
    onSelectChatStyle: (DotChatStyle) -> Unit,
    onOpenDotMemory: () -> Unit,
    onSetBuiltInEnabled: (Boolean) -> Unit,
    onOpenBuiltInPrompt: () -> Unit,
    onUpdateCustomInstructions: (String) -> Unit,
) {
    val enableCasualPersonaPresets = state.dotWorkProfile == DotWorkProfile.PURE_CHAT
    var choosingPersonaPreset by remember { mutableStateOf(false) }
    var pendingPersonaReplacement by remember { mutableStateOf<String?>(null) }
    val pickingPersona = enableCasualPersonaPresets && choosingPersonaPreset
    val personaTemplates = if (enableCasualPersonaPresets) {
        DotPersonaPreset.entries.associateWith { stringResource(it.instructions) }
    } else emptyMap()
    var customContextDraft by remember(state.dotCustomInstructions) {
        mutableStateOf(state.dotCustomInstructions)
    }

    BackHandler(enabled = pickingPersona) { choosingPersonaPreset = false }

    Column(modifier = Modifier.fillMaxSize()) {
        DsSheetHeader(
            title = stringResource(
                if (pickingPersona) R.string.team_dot_persona_presets_title
                else R.string.team_dot_profile_persona_title
            ),
            modifier = Modifier.padding(horizontal = AgclioDesign.spacing.screenHorizontal),
            leading = {
                DsIconButton(
                    icon = DsRoundedIcons.Back,
                    label = stringResource(R.string.team_dot_hub_back_cd),
                    onClick = {
                        if (pickingPersona) choosingPersonaPreset = false else onBack()
                    },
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

        DsMorphingContent(
            targetState = pickingPersona,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            direction = { _, to -> if (to) 1 else -1 },
            label = "dot_persona_preset_route",
        ) { choosing ->
            if (choosing) {
                DsSheetScrollColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        horizontal = AgclioDesign.spacing.screenHorizontal,
                        vertical = AgclioDesign.spacing.sm,
                    ),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                ) {
                    DsSectionFooter(text = stringResource(R.string.team_dot_persona_presets_hint))
                    DsSettingsGroup(count = personaTemplates.size) { index ->
                        val preset = DotPersonaPreset.entries[index]
                        val template = personaTemplates.getValue(preset)
                        DsChoiceRow(
                            title = stringResource(preset.title),
                            subtitle = template,
                            subtitleMaxLines = 4,
                            selected = customContextDraft.trim() == template,
                            onClick = {
                                if (pickingPersona) {
                                    val next = personaDraftWithPreset(
                                        current = customContextDraft,
                                        preset = template,
                                        knownTemplates = personaTemplates.values,
                                        maxChars = MAX_DOT_CUSTOM_INSTRUCTIONS_CHARS,
                                    )
                                    if (next != null) {
                                        customContextDraft = next
                                        onUpdateCustomInstructions(next)
                                        choosingPersonaPreset = false
                                    } else {
                                        pendingPersonaReplacement = template
                                    }
                                }
                            },
                        )
                    }
                    Spacer(modifier = Modifier.height(AgclioDesign.spacing.sm))
                }
            } else {
                DsSheetScrollColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        horizontal = AgclioDesign.spacing.screenHorizontal,
                        vertical = AgclioDesign.spacing.sm,
                    ),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
                ) {
                    var nicknameDraft by remember(state.dotNickname) { mutableStateOf(state.dotNickname) }
                    var avatarDraft by remember(state.dotAvatarEmoji) { mutableStateOf(state.dotAvatarEmoji) }
                    var showAvatarPicker by remember { mutableStateOf(false) }
                    DsSectionHeader(title = stringResource(R.string.team_dot_identity_section))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
                    ) {
                        TeamDotAvatarTrigger(
                            avatarValue = avatarDraft,
                            agentKind = state.coordinatorAgent,
                            onClick = { showAvatarPicker = true },
                        )
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                        ) {
                            DsTextField(
                                value = nicknameDraft,
                                onValueChange = { next ->
                                    nicknameDraft = next.take(TeamDotPreferences.MAX_GROUP_NAME_CHARS)
                                    onUpdateDotProfile(nicknameDraft, avatarDraft)
                                },
                                placeholder = stringResource(R.string.team_dot_identity_nickname_hint),
                                label = stringResource(R.string.team_dot_identity_nickname_label),
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                    if (showAvatarPicker) {
                        TeamDotAvatarPickerSheet(
                            currentAvatar = avatarDraft,
                            agentKind = state.coordinatorAgent,
                            onDismiss = { showAvatarPicker = false },
                            onSelectAvatar = { selected ->
                                avatarDraft = selected.take(TeamDotPreferences.MAX_AVATAR_EMOJI_CHARS)
                                onUpdateDotProfile(nicknameDraft, avatarDraft)
                            },
                        )
                    }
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
                                title = stringResource(R.string.settings_section_agent_memory_title),
                                subtitle = stringResource(when (state.currentMemoryDomain()) {
                                    com.agclio.data.agent.team.DotMemoryDomain.CHAT -> R.string.team_dot_memory_subtitle
                                    com.agclio.data.agent.team.DotMemoryDomain.WORK -> R.string.settings_section_agent_memory_subtitle
                                    null -> R.string.team_dot_novel_memory_subtitle
                                }),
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

                    if (enableCasualPersonaPresets) {
                        DsSettingsGroup(count = 1) {
                            DsSettingsRow(
                                title = stringResource(R.string.team_dot_persona_presets_title),
                                showChevron = true,
                                onClick = { choosingPersonaPreset = true },
                            )
                        }
                    }

                    DsTextField(
                        value = customContextDraft,
                        onValueChange = { next ->
                            val bounded = next.take(MAX_DOT_CUSTOM_INSTRUCTIONS_CHARS)
                            customContextDraft = bounded
                            onUpdateCustomInstructions(bounded)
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
        }
    }

    pendingPersonaReplacement?.takeIf { pickingPersona }?.let { template ->
        DsConfirmDialog(
            title = stringResource(R.string.team_dot_persona_preset_overflow_title),
            message = stringResource(R.string.team_dot_persona_preset_overflow_body),
            confirmLabel = stringResource(R.string.team_dot_persona_preset_replace),
            dismissLabel = stringResource(R.string.team_dot_persona_preset_keep),
            onConfirm = {
                if (pickingPersona && template.length <= MAX_DOT_CUSTOM_INSTRUCTIONS_CHARS) {
                    customContextDraft = template
                    onUpdateCustomInstructions(template)
                    choosingPersonaPreset = false
                }
                pendingPersonaReplacement = null
            },
            onDismiss = { pendingPersonaReplacement = null },
        )
    }
}

@Composable
internal fun DotSettingsPage(
    state: TeamDotUiState,
    onBack: () -> Unit,
    onSetMode: (TeamDotMode) -> Unit,
    onOpenProviders: () -> Unit,
    onOpenPersona: () -> Unit,
    onOpenMemory: () -> Unit,
    onSetRoutingPolicy: (GroupRoutingPolicy) -> Unit,
    onSetWorkAdministrator: (String, GroupAdministratorRef?) -> Unit = { _, _ -> },
    onSetMaxRelayRounds: (Int) -> Unit,
    onSetWorkProfile: (DotWorkProfile) -> Unit,
    onSelectBubbleStyle: (DotBubbleStyle) -> Unit,
    onSelectEmojiAnimationMode: (DotEmojiAnimationMode) -> Unit,
    onStartNewTopic: () -> Unit,
    onClearHistory: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxSize()) {
        DsSheetHeader(
            title = stringResource(R.string.team_dot_settings_title),
            modifier = Modifier.padding(horizontal = AgclioDesign.spacing.screenHorizontal),
            leading = {
                DsIconButton(
                    icon = DsRoundedIcons.Back,
                    label = stringResource(R.string.team_dot_hub_back_cd),
                    onClick = onBack,
                )
            },
        )

        DsSheetScrollColumn(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            contentPadding = PaddingValues(
                horizontal = AgclioDesign.spacing.screenHorizontal,
                vertical = AgclioDesign.spacing.sm,
            ),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
            TeamDotModeSelector(state.mode, onSetMode)

            // 1. Model & Routing
            DsSectionHeader(title = stringResource(R.string.team_dot_settings_section_model))
            val fastTarget = state.fastVoiceTarget?.takeIf { it.modelId.isNotBlank() }
            if (state.mode == TeamDotMode.GROUP_CHAT) {
                val showRoutingPolicy = state.dotWorkProfile == DotWorkProfile.PURE_CHAT
                val showMaxRounds = !showRoutingPolicy ||
                    state.groupRoutingPolicy == GroupRoutingPolicy.AUTO_RELAY ||
                    state.groupRoutingPolicy == GroupRoutingPolicy.AUTONOMOUS
                val maxRoundsIndex = if (showRoutingPolicy) 2 else 1
                val baseCount = when {
                    showRoutingPolicy && showMaxRounds -> 3
                    showRoutingPolicy || showMaxRounds -> 2
                    else -> 1
                }
                DsSettingsGroup(count = if (fastTarget != null) baseCount + 1 else baseCount) { index ->
                    when {
                        index == 0 -> DsSettingsRow(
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
                        showRoutingPolicy && index == 1 -> DsOptionRow(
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
                        showMaxRounds && index == maxRoundsIndex -> DsOptionRow(
                            title = stringResource(
                                if (showRoutingPolicy) R.string.team_dot_group_max_rounds_section
                                else R.string.team_dot_work_max_handoff_rounds
                            ),
                            options = (3..5).map { DsSegmentOption(it, stringResource(R.string.team_dot_group_round_value, it)) },
                            selected = state.maxRelayRounds,
                            onSelect = onSetMaxRelayRounds,
                        )
                        else -> DsSettingsRow(
                            title = stringResource(R.string.team_dot_voice_fast_section),
                            subtitle = fastTarget?.displayName.orEmpty(),
                            trailing = { DsStatusPill(label = stringResource(R.string.team_dot_voice_fast_badge)) },
                        )
                    }
                }
                if (!showRoutingPolicy) {
                    WorkAdministratorSetting(state, onSetWorkAdministrator)
                }
            } else {
                val reasoningSuffix = state.reasoningOption?.let { opt ->
                    val tier = if (state.isAutoReasoning) {
                        stringResource(R.string.team_dot_reasoning_auto)
                    } else {
                        opt.choices.firstOrNull { it.id == opt.selectedChoiceId }?.let { it.label.ifBlank { it.id } }
                            ?: stringResource(R.string.composer_control_unconfirmed)
                    }
                    " · $tier"
                }.orEmpty()
                DsSettingsGroup(count = if (fastTarget != null) 2 else 1) { index ->
                    if (index == 0) {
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
                    } else {
                        DsSettingsRow(
                            title = stringResource(R.string.team_dot_voice_fast_section),
                            subtitle = fastTarget?.displayName.orEmpty(),
                            trailing = { DsStatusPill(label = stringResource(R.string.team_dot_voice_fast_badge)) },
                        )
                    }
                }
            }

            if (state.mode != TeamDotMode.GROUP_CHAT ||
                TeamDotGroupPreset.fromId(state.groupPresetId) == TeamDotGroupPreset.GENERAL
            ) {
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
            }

            // 2. Persona & Memory
            DsSectionHeader(title = stringResource(R.string.team_dot_settings_section_persona))
            val currentStyleLabel = when (state.dotChatStyle) {
                DotChatStyle.NATURAL_CHAT -> stringResource(R.string.team_dot_style_natural)
                DotChatStyle.CONCISE_DIRECT -> stringResource(R.string.team_dot_style_concise)
                DotChatStyle.PLAYFUL_BUDDY -> stringResource(R.string.team_dot_style_playful)
            }
            val dotNameLabel = state.dotNickname.trim().ifBlank { "Dot" }
            DsSettingsGroup(count = 2) { index ->
                when (index) {
                    0 -> DsSettingsRow(
                        title = stringResource(R.string.team_dot_profile_persona_title),
                        subtitle = "$dotNameLabel · $currentStyleLabel",
                        icon = DsRoundedIcons.Context,
                        showChevron = true,
                        onClick = onOpenPersona,
                    )
                    else -> DsSettingsRow(
                        title = stringResource(R.string.settings_section_agent_memory_title),
                        icon = DsRoundedIcons.Memory,
                        showChevron = true,
                        onClick = onOpenMemory,
                    )
                }
            }

            // 3. Appearance & Motion
            DsSectionHeader(title = stringResource(R.string.team_dot_settings_section_appearance))
            DsSettingsGroup(count = 2) { index ->
                when (index) {
                    0 -> DotBubbleStylePickerRow(
                        selected = state.dotBubbleStyle,
                        onSelect = onSelectBubbleStyle,
                    )
                    else -> DsOptionRow(
                        title = stringResource(R.string.team_dot_emoji_motion_section),
                        options = listOf(
                            DsSegmentOption(DotEmojiAnimationMode.PLAY_ONCE, stringResource(R.string.team_dot_emoji_motion_once)),
                            DsSegmentOption(DotEmojiAnimationMode.LOOP, stringResource(R.string.team_dot_emoji_motion_loop)),
                            DsSegmentOption(DotEmojiAnimationMode.OFF, stringResource(R.string.team_dot_emoji_motion_off)),
                        ),
                        selected = state.dotEmojiAnimationMode,
                        onSelect = onSelectEmojiAnimationMode,
                    )
                }
            }
            DsSectionFooter(text = stringResource(R.string.team_dot_bubble_style_hint))

            // 4. Conversation & Storage
            DsSectionHeader(title = stringResource(R.string.team_dot_settings_section_storage))
            val context = LocalContext.current
            val cacheScope = rememberCoroutineScope()
            var emojiCacheBytes by remember { mutableLongStateOf(0L) }
            var emojiCacheJustCleared by remember { mutableStateOf(false) }
            LaunchedEffect(Unit) {
                emojiCacheBytes = TeamDotNotoAvatarCatalog.cacheSizeBytes(context)
            }
            val emojiCacheSubtitle = when {
                emojiCacheJustCleared -> stringResource(R.string.team_dot_emoji_cache_cleared)
                emojiCacheBytes <= 0L -> stringResource(R.string.team_dot_emoji_cache_empty)
                else -> stringResource(R.string.team_dot_emoji_cache_size, formatDotCacheSize(emojiCacheBytes))
            }
            DsSettingsGroup(count = 2) { index ->
                when (index) {
                    0 -> DsSettingsRow(
                        title = stringResource(R.string.team_dot_new_topic),
                        subtitle = stringResource(R.string.team_dot_new_topic_subtitle),
                        icon = DsRoundedIcons.Refresh,
                        onClick = onStartNewTopic,
                    )
                    else -> DsSettingsRow(
                        title = stringResource(R.string.team_dot_emoji_cache_title),
                        subtitle = emojiCacheSubtitle,
                        icon = DsRoundedIcons.Delete,
                        enabled = emojiCacheBytes > 0L,
                        onClick = {
                            cacheScope.launch {
                                TeamDotNotoAvatarCatalog.clearAssetCache(context)
                                emojiCacheBytes = 0L
                                emojiCacheJustCleared = true
                            }
                        },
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
}

@Composable
private fun DotBubbleStylePickerRow(
    selected: DotBubbleStyle,
    onSelect: (DotBubbleStyle) -> Unit,
) {
    val isDark = com.agclio.theme.isAppInDarkTheme()
    val options = listOf(
        DsSegmentOption(DotBubbleStyle.APPLE_BLUE, stringResource(R.string.team_dot_bubble_style_apple_blue)),
        DsSegmentOption(DotBubbleStyle.QQ_BLUE, stringResource(R.string.team_dot_bubble_style_qq_blue)),
        DsSegmentOption(DotBubbleStyle.WECHAT_GREEN, stringResource(R.string.team_dot_bubble_style_wechat_green)),
        DsSegmentOption(DotBubbleStyle.MINIMAL_WHITE, stringResource(R.string.team_dot_bubble_style_minimal_white)),
        DsSegmentOption(DotBubbleStyle.COOL_GRAY, stringResource(R.string.team_dot_bubble_style_cool_gray)),
    )
    DsOptionRow(
        title = stringResource(R.string.team_dot_bubble_style_section),
        icon = DsRoundedIcons.Palette,
        options = options,
        selected = selected,
        onSelect = onSelect,
        optionLeading = { style ->
            val palette = resolveDotBubblePalette(style, isDark)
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
        },
    )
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
                .defaultMinSize(minHeight = AgclioDesign.sizes.settingsRowMinHeight)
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
            DsAnimatedSelectionCheck(selected = selected)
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

    val focusMotion = rememberDsFocusOverlayState()
    val latestDismiss by rememberUpdatedState(onDismiss)
    val dismissWithMotion = { focusMotion.dismiss { latestDismiss() } }

    DsFullScreenDialog(
        onDismissRequest = { latestDismiss() },
        focusOverlayMotion = focusMotion,
    ) {
        DsPageFrame(
            focusOverlayMotion = focusMotion,
            modifier = Modifier.imePadding(),
            overlayHeader = true,
            header = {
                Column {
                    DsTopBar(
                        title = stringResource(R.string.team_dot_builtin_prompt_title),
                        navigationIcon = DsRoundedIcons.Close,
                        navigationDescription = stringResource(R.string.accounts_ui_close),
                        onNavigateBack = dismissWithMotion,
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

private fun formatDotCacheSize(bytes: Long): String {
    if (bytes < 1024L) return "${bytes} B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(java.util.Locale.US, "%.0f KB", kb)
    val mb = kb / 1024.0
    return String.format(java.util.Locale.US, "%.1f MB", mb)
}
