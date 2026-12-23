package ai.antigem.ui.drawer

import ai.antigem.core.resources.R
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.isJellyPopupMotionEnabled
import ai.antigem.theme.pressScaleFeedback
import ai.antigem.ui.components.AgentBrandLogo
import ai.antigem.ui.components.BrandLogoTone
import ai.antigem.ui.components.DrawerEngineWarmingUpView
import ai.antigem.ui.components.SidebarChatListSkeleton
import ai.antigem.ui.components.label
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsInsetDivider
import ai.antigem.ui.designsystem.DsIconKind
import ai.antigem.ui.designsystem.DsJellySearchBarHost
import ai.antigem.ui.designsystem.DsSearchField
import ai.antigem.ui.designsystem.DsRollingText
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsTopBarActionCapsule
import ai.antigem.ui.designsystem.dsMaterialCardColor
import ai.antigem.ui.designsystem.DsTopBarCapsuleAction
import ai.antigem.ui.designsystem.DsSlidingSelectorSize
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsObjectItemMotion
import ai.antigem.ui.designsystem.dsSoftSelectedFill
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.computedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt
import ai.antigem.ui.designsystem.DsSpacedColumn

internal fun LazyListScope.chatHistoryTeamsSection(
    paseoConnected: Boolean,
    paseoDirectoryReady: Boolean,
    paseoError: String?,
    teams: List<PaseoTeam>,
    selectedTeam: PaseoTeam?,
    searchQuery: String,
    colors: ColorScheme,
    onOpenPaseoSettings: () -> Unit,
    onNewTeamChat: () -> Unit,
    onSelectConversation: (String) -> Unit,
    onSelectTeam: (String) -> Unit
) {
    if (!paseoConnected || !paseoDirectoryReady) {
        item("team-connection") {
            Box(dsObjectItemMotion().fillMaxWidth()) {
                val failed = !paseoError.isNullOrBlank()
                if (!failed && !paseoDirectoryReady && paseoConnected) {
                    SidebarChatListSkeleton()
                } else {
                    DsEmptyState(
                        icon = DsRoundedIcons.Branch,
                        title = stringResource(if (failed) R.string.agclio_team_sync_failed else R.string.agclio_team_connect),
                        subtitle = paseoError ?: stringResource(R.string.agclio_team_connect_hint),
                        actionLabel = stringResource(R.string.agclio_team_open_settings),
                        onAction = onOpenPaseoSettings
                    )
                }
            }
        }
    } else if (selectedTeam != null) {
        item("team-summary") {
            Text(
                stringResource(R.string.agclio_team_member_count, selectedTeam.members.size),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
                modifier = dsObjectItemMotion().padding(horizontal = 12.dp, vertical = 8.dp)
            )
        }
        items(selectedTeam.members, key = { "team-member:${it.conversation.id}" }) { member ->
            val agent = member.conversation
            Box(dsObjectItemMotion().fillMaxWidth()) {
                DsActionItem(
                    text = {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(agent.title, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            val status = stringResource(if (agent.isRunning) R.string.agclio_team_running else R.string.agclio_team_idle)
                            Text(listOfNotNull(
                                stringResource(if (member.depth == 0) R.string.agclio_team_root else R.string.agclio_team_member),
                                agent.paseoProvider?.takeIf { it.isNotBlank() },
                                agent.modelId.takeIf { it.isNotBlank() },
                                status
                            ).joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                        }
                    },
                    leadingIcon = { Icon(DsRoundedIcons.Branch, null, Modifier.size(20.dp)) },
                    trailingIcon = { Icon(DsRoundedIcons.Right, null) },
                    onClick = { onSelectConversation(agent.id) }
                )
            }
        }
    } else {
        val visibleTeams = teams.filter { team ->
            searchQuery.isBlank() || team.members.any { it.conversation.title.contains(searchQuery, ignoreCase = true) }
        }
        if (visibleTeams.isEmpty()) {
            item("team-empty") {
                Box(dsObjectItemMotion().fillMaxWidth()) {
                    DsEmptyState(
                        icon = DsRoundedIcons.Branch,
                        title = stringResource(if (teams.isEmpty()) R.string.agclio_team_empty else R.string.agclio_team_no_match),
                        subtitle = if (teams.isEmpty()) stringResource(R.string.agclio_team_empty_hint) else null,
                        actionLabel = if (teams.isEmpty()) stringResource(R.string.agclio_team_new_chat) else null,
                        onAction = if (teams.isEmpty()) onNewTeamChat else null
                    )
                }
            }
        }
        items(visibleTeams, key = { "team-root:${it.root.id}" }) { team ->
            Box(dsObjectItemMotion().fillMaxWidth()) {
                DsActionItem(
                    text = {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(team.root.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            val count = stringResource(R.string.agclio_team_member_count, team.members.size)
                            val status = stringResource(if (team.members.any { it.conversation.isRunning }) R.string.agclio_team_running else R.string.agclio_team_idle)
                            Text("$count · $status", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                        }
                    },
                    leadingIcon = { Icon(DsRoundedIcons.Branch, null, Modifier.size(22.dp)) },
                    trailingIcon = { Icon(DsRoundedIcons.Right, null) },
                    onClick = { onSelectTeam(team.root.id) }
                )
            }
        }
    }
}

@Composable
internal fun ChatHistoryDrawerStatusView(
    state: String,
    searchQuery: String,
    showArchived: Boolean,
    errorMessage: String? = null,
    onRetry: (() -> Unit)? = null
) {
    DsMorphingContent(
        targetState = Triple(state, showArchived, searchQuery.isNotBlank()),
        modifier = Modifier.fillMaxWidth(),
        label = "drawer_status_view"
    ) { (targetState, targetArchived, hasQuery) ->
        when (targetState) {
            "engine_warming" -> {
                DrawerEngineWarmingUpView()
            }

            "loading" -> {
                SidebarChatListSkeleton()
            }

            "error" -> {
                DsEmptyState(
                    icon = DsRoundedIcons.Warning,
                    title = errorMessage.orEmpty().ifBlank { stringResource(R.string.chat_history_drawer_no_recent_chats) },
                    actionLabel = if (onRetry != null) stringResource(R.string.agclio_connection_retry) else null,
                    onAction = onRetry
                )
            }

            "empty" -> {
                DsEmptyState(
                    icon = if (targetArchived && !hasQuery) DsRoundedIcons.Archive else DsIconKind.Chat.vector,
                    title = if (hasQuery && targetArchived) stringResource(R.string.chat_search_no_archived_result, searchQuery.toString())
                        else if (hasQuery) stringResource(R.string.chat_history_drawer_no_chats_found_matching, "", searchQuery.toString())
                        else if (targetArchived) stringResource(R.string.chat_history_drawer_no_archived_chats_archive_a_chat_from)
                        else stringResource(R.string.chat_history_drawer_no_recent_chats)
                )
            }
            else -> Unit
        }
    }
}
