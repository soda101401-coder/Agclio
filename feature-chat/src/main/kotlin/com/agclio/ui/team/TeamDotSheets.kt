package com.agclio.ui.team

import androidx.activity.compose.BackHandler
import com.agclio.core.resources.R
import com.agclio.data.local.TeamControlNode
import com.agclio.data.local.TeamControlNodeStatus
import com.agclio.ui.designsystem.DsPagePushContent
import com.agclio.ui.designsystem.DsTopBar
import com.agclio.ui.settings.AgentMemoryScreen
import com.agclio.ui.designsystem.DsConfirmDialog
import com.agclio.ui.designsystem.DsEmptyState
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsStatusTone
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource

internal enum class DotHubPage {
    PROFILE,
    PERSONA,
    MEMORY,
    SETTINGS,
    MODEL_PROVIDERS,
    PROVIDER_MODELS,
}

private data class DotHubRoute(val page: DotHubPage, val provider: String? = null) {
    val depth: Int
        get() = when (page) {
            DotHubPage.PROFILE -> 0
            DotHubPage.PERSONA, DotHubPage.SETTINGS -> 1
            DotHubPage.MEMORY, DotHubPage.MODEL_PROVIDERS -> 2
            DotHubPage.PROVIDER_MODELS -> 3
        }
}

/**
 * Redesigned Dot Hub following the soda profile-feed + flat two-level provider model manager:
 * - PROFILE: Centered Dot avatar (+ edit badge -> PERSONA), top-right `⋮` (-> SETTINGS), and work-activity feed.
 * - PERSONA: Reply style (zero-fill trailing-check rows), Dot memory, built-in prompt, custom context.
 * - SETTINGS: Compact 1-screen controls (Solo/Group, Model entry -> MODEL_PROVIDERS, Work profile, New topic).
 * - MODEL_PROVIDERS: Flat cardless Level-1 provider directory + cross-provider search + pinned/group-member bar.
 * - PROVIDER_MODELS: Flat cardless Level-2 per-provider model list with native model identities,
 *   zero selection fill / zero selected-only font weight (aligned with 06912ec4), and conditional reasoning footer.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TeamDotHubSheet(
    state: TeamDotUiState,
    pageState: SaveableStateHolder,
    initialPage: DotHubPage = DotHubPage.PROFILE,
    onTogglePinnedModel: (TeamDotModelOption) -> Unit,
    onSetMode: (TeamDotMode) -> Unit,
    onToggleGroupMember: (TeamDotModelOption) -> Unit,
    onSetRoutingPolicy: (GroupRoutingPolicy) -> Unit,
    onSetWorkAdministrator: (String, GroupAdministratorRef?) -> Unit = { _, _ -> },
    onSetMaxRelayRounds: (Int) -> Unit,
    onSelectModel: (TeamDotModelOption) -> Unit,
    onSelectReasoningTier: (TeamDotReasoningOption, String) -> Unit,
    onSelectAutoReasoning: (TeamDotReasoningOption) -> Unit,
    onSetWorkProfile: (DotWorkProfile) -> Unit,
    onSetBuiltInEnabled: (Boolean) -> Unit,
    onOpenBuiltInPrompt: () -> Unit,
    onSelectChatStyle: (DotChatStyle) -> Unit,
    onSelectBubbleStyle: (DotBubbleStyle) -> Unit,
    onSelectEmojiAnimationMode: (DotEmojiAnimationMode) -> Unit = {},
    onUpdateCustomInstructions: (String) -> Unit,
    onUpdateDotProfile: (String, String) -> Unit = { _, _ -> },
    onOpenDotMemory: () -> Unit = {},
    onStartNewTopic: () -> Unit,
    onCancelNode: (TeamControlNode) -> Unit,
    onDismissNode: (TeamControlNode) -> Unit,
    onResolveApproval: (String, Boolean) -> Unit,
    onHoldMailbox: () -> Unit,
    onResumeMailbox: () -> Unit,
    onFlushWakeups: () -> Unit,
    onResetRoot: () -> Unit,
    onOpenBrowser: (() -> Unit)? = null,
    hasActiveBrowser: Boolean = false,
    onDismiss: () -> Unit,
    isActive: Boolean = true,
) {
    var route by remember(initialPage) {
        mutableStateOf(
            DotHubRoute(initialPage, (state.modelOptions.firstOrNull { it.selected }?.manufacturer
                ?: providerDisplayName(state.coordinatorAgent)).takeIf { initialPage == DotHubPage.PROVIDER_MODELS }),
        )
    }
    var modelQuery by remember { mutableStateOf("") }
    var showClearHistoryConfirm by remember { mutableStateOf(false) }
    var personaReturnToSettings by remember { mutableStateOf(false) }
    var memoryReturnToSettings by remember { mutableStateOf(false) }
    val navigateBack: () -> Unit = {
        when (route.page) {
            DotHubPage.PROFILE -> onDismiss()
            DotHubPage.PERSONA -> when {
                initialPage == DotHubPage.PERSONA -> onDismiss()
                personaReturnToSettings -> {
                    personaReturnToSettings = false
                    route = DotHubRoute(DotHubPage.SETTINGS)
                }
                else -> route = DotHubRoute(DotHubPage.PROFILE)
            }
            DotHubPage.SETTINGS ->
                if (initialPage == DotHubPage.SETTINGS) onDismiss() else route = DotHubRoute(DotHubPage.PROFILE)
            DotHubPage.MEMORY -> when {
                initialPage == DotHubPage.MEMORY -> onDismiss()
                memoryReturnToSettings -> {
                    memoryReturnToSettings = false
                    route = DotHubRoute(DotHubPage.SETTINGS)
                }
                else -> route = DotHubRoute(DotHubPage.PERSONA)
            }
            DotHubPage.MODEL_PROVIDERS ->
                if (initialPage == DotHubPage.MODEL_PROVIDERS) onDismiss() else route = DotHubRoute(DotHubPage.SETTINGS)
            DotHubPage.PROVIDER_MODELS -> route = DotHubRoute(DotHubPage.MODEL_PROVIDERS)
        }
    }

    BackHandler(enabled = isActive, onBack = navigateBack)
    DsPagePushContent(
        targetState = route,
        forward = { initial, target -> target.depth >= initial.depth },
        label = "team_dot_hub_route",
    ) { shown ->
        pageState.SaveableStateProvider(shown.provider?.let { "${shown.page.name}:$it" } ?: shown.page.name) {
            Column(Modifier.fillMaxSize()) {
                when (shown.page) {
                    DotHubPage.PROFILE -> DotProfileFeedPage(
                        state = state,
                        active = isActive && shown == route,
                        onClose = onDismiss,
                        onOpenPersona = {
                            personaReturnToSettings = false
                            route = DotHubRoute(DotHubPage.PERSONA)
                        },
                        onOpenModels = {
                            modelQuery = ""
                            route = DotHubRoute(DotHubPage.MODEL_PROVIDERS)
                        },
                        onOpenSettings = { route = DotHubRoute(DotHubPage.SETTINGS) },
                        onOpenBrowser = onOpenBrowser,
                        hasActiveBrowser = hasActiveBrowser,
                        onCancelNode = onCancelNode,
                        onDismissNode = onDismissNode,
                        onResolveApproval = onResolveApproval,
                        onHoldMailbox = onHoldMailbox,
                        onResumeMailbox = onResumeMailbox,
                        onFlushWakeups = onFlushWakeups,
                        onResetRoot = { showClearHistoryConfirm = true },
                    )
                    DotHubPage.PERSONA -> DotPersonaPage(
                        state = state,
                        onBack = navigateBack,
                        onUpdateDotProfile = onUpdateDotProfile,
                        onSelectChatStyle = onSelectChatStyle,
                        onOpenDotMemory = { route = DotHubRoute(DotHubPage.MEMORY) },
                        onSetBuiltInEnabled = onSetBuiltInEnabled,
                        onOpenBuiltInPrompt = onOpenBuiltInPrompt,
                        onUpdateCustomInstructions = onUpdateCustomInstructions,
                    )
                    DotHubPage.MEMORY -> Column(modifier = Modifier.fillMaxSize()) {
                        DsTopBar(
                            title = stringResource(R.string.settings_section_agent_memory_title),
                            navigationIcon = DsRoundedIcons.Back,
                            navigationDescription = stringResource(R.string.team_dot_back_cd),
                            onNavigateBack = navigateBack,
                        )
                        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                            val domain = state.currentMemoryDomain()
                            if (domain != null) {
                                AgentMemoryScreen(namespace = domain.namespace)
                            } else {
                                // Novel's existing specialist tools own their structured canon.
                                // There is no generic editable memory list for that store.
                                DsEmptyState(
                                    icon = DsRoundedIcons.Memory,
                                    title = stringResource(R.string.settings_section_agent_memory_title),
                                    subtitle = stringResource(R.string.team_dot_room_novel_subtitle),
                                    actionLabel = stringResource(R.string.team_dot_back_cd),
                                    onAction = onDismiss,
                                    modifier = Modifier.align(Alignment.Center),
                                )
                            }
                        }
                    }
                    DotHubPage.SETTINGS -> DotSettingsPage(
                        state = state,
                        onBack = navigateBack,
                        onSetMode = onSetMode,
                        onOpenProviders = {
                            modelQuery = ""
                            route = DotHubRoute(DotHubPage.MODEL_PROVIDERS)
                        },
                        onOpenPersona = {
                            personaReturnToSettings = true
                            route = DotHubRoute(DotHubPage.PERSONA)
                        },
                        onOpenMemory = {
                            memoryReturnToSettings = true
                            onOpenDotMemory()
                            route = DotHubRoute(DotHubPage.MEMORY)
                        },
                        onSetRoutingPolicy = onSetRoutingPolicy,
                        onSetWorkAdministrator = onSetWorkAdministrator,
                        onSetMaxRelayRounds = onSetMaxRelayRounds,
                        onSetWorkProfile = onSetWorkProfile,
                        onSelectBubbleStyle = onSelectBubbleStyle,
                        onSelectEmojiAnimationMode = onSelectEmojiAnimationMode,
                        onStartNewTopic = {
                            onStartNewTopic()
                            onDismiss()
                        },
                        onClearHistory = { showClearHistoryConfirm = true },
                    )
                    DotHubPage.MODEL_PROVIDERS -> DotModelProvidersPage(
                        state = state,
                        query = modelQuery,
                        onQueryChange = { modelQuery = it },
                        onBack = navigateBack,
                        onOpenProvider = { route = DotHubRoute(DotHubPage.PROVIDER_MODELS, it) },
                        onSelectModel = onSelectModel,
                        onToggleGroupMember = onToggleGroupMember,
                        onTogglePinnedModel = onTogglePinnedModel,
                    )
                    DotHubPage.PROVIDER_MODELS -> shown.provider?.let { provider ->
                        DotProviderModelsPage(
                            state = state,
                            provider = provider,
                            onBack = navigateBack,
                            onSelectModel = onSelectModel,
                            onToggleGroupMember = onToggleGroupMember,
                            onTogglePinnedModel = onTogglePinnedModel,
                            onSelectReasoningTier = onSelectReasoningTier,
                            onSelectAutoReasoning = onSelectAutoReasoning,
                        )
                    }
                }
            }
        }
    }

    if (showClearHistoryConfirm) {
        DsConfirmDialog(
            title = stringResource(R.string.team_dot_clear_history_confirm_title),
            message = stringResource(R.string.team_dot_clear_history_confirm_message),
            confirmLabel = stringResource(R.string.team_dot_clear_history_confirm_action),
            dismissLabel = stringResource(R.string.team_dot_clear_history_cancel),
            destructive = true,
            onConfirm = {
                showClearHistoryConfirm = false
                onResetRoot()
                onDismiss()
            },
            onDismiss = { showClearHistoryConfirm = false },
        )
    }
}

@Composable
internal fun nodeStatusLabel(status: TeamControlNodeStatus): String = when (status) {
    TeamControlNodeStatus.PENDING -> stringResource(R.string.team_dot_node_status_pending)
    TeamControlNodeStatus.RUNNING -> stringResource(R.string.team_dot_node_status_running)
    TeamControlNodeStatus.IDLE -> stringResource(R.string.team_dot_node_status_idle)
    TeamControlNodeStatus.WAITING_APPROVAL -> stringResource(R.string.team_dot_node_status_waiting_approval)
    TeamControlNodeStatus.WAITING_INPUT -> stringResource(R.string.team_dot_node_status_waiting_input)
    TeamControlNodeStatus.COMPLETED -> stringResource(R.string.team_dot_node_status_completed)
    TeamControlNodeStatus.FAILED -> stringResource(R.string.team_dot_node_status_failed)
    TeamControlNodeStatus.CANCEL_REQUESTED -> stringResource(R.string.team_dot_node_status_canceling)
    TeamControlNodeStatus.CANCELLED -> stringResource(R.string.team_dot_node_status_cancelled)
    TeamControlNodeStatus.INTERRUPTED -> stringResource(R.string.team_dot_node_status_interrupted)
}

internal fun nodeStatusTone(status: TeamControlNodeStatus): DsStatusTone = when (status) {
    TeamControlNodeStatus.WAITING_APPROVAL,
    TeamControlNodeStatus.WAITING_INPUT,
    TeamControlNodeStatus.INTERRUPTED -> DsStatusTone.WARNING
    TeamControlNodeStatus.FAILED -> DsStatusTone.DANGER
    TeamControlNodeStatus.COMPLETED -> DsStatusTone.SUCCESS
    else -> DsStatusTone.NEUTRAL
}
