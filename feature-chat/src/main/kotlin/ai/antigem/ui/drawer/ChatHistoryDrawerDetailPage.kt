package ai.antigem.ui.drawer

import ai.antigem.data.agent.acp.AcpProvider
import ai.antigem.domain.model.Conversation
import ai.antigem.navigation.AppPredictiveBackState
import androidx.compose.material3.ColorScheme
import androidx.compose.ui.unit.Dp
import ai.antigem.core.resources.R
import ai.antigem.navigation.appPredictiveBackForeground
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.pressScaleFeedback
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsIconKind
import ai.antigem.ui.designsystem.DsInsetDivider
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.dsDockCollapseLowerLayer
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.designsystem.dsFloatingControlElevation
import ai.antigem.ui.designsystem.dsMaterialCardColor
import ai.antigem.ui.designsystem.dsSubtleSpecularHighlight
import ai.antigem.ui.designsystem.dsMaterialBackdrop
import ai.antigem.ui.designsystem.dsMaterialHasBackdrop
import ai.antigem.ui.designsystem.dsObjectItemMotion
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

@Composable
internal fun ChatHistoryV5WorkspaceDetailPage(
    activeDetail: Pair<String, String>,
    detailChats: List<Conversation>,
    subagentsByParent: Map<String, List<Conversation>>,
    visibleExpandedParents: Set<String>,
    detailEnterGeneration: Int,
    detailProgress: HistoryDetailMotion,
    detailBack: AppPredictiveBackState,
    reducedMotion: Boolean,
    canvas: Color,
    card: Color,
    colors: ColorScheme,
    statusBarTop: Dp,
    bottomEdgeHeight: Dp,
    showArchived: Boolean,
    showAgentLogo: Boolean,
    acpProviders: List<AcpProvider>,
    historyRow: @Composable (VisibleChatTreeItem, Boolean) -> Unit,
    onBack: () -> Unit,
    onFinishDetail: () -> Unit,
    onToggleShowArchived: () -> Unit,
    onTerminal: () -> Unit,
    onFiles: (() -> Unit)?,
    onNewChat: () -> Unit,
) {
    val detailListState = remember(activeDetail.first) { LazyListState() }
    val detailTree = remember(detailChats, subagentsByParent, visibleExpandedParents) {
        buildVisibleChatTree(detailChats, subagentsByParent, visibleExpandedParents)
    }
    val detailEnterKey = "${activeDetail.first}:$detailEnterGeneration"
    val detailRowMotion = rememberDetailRowMotion(detailEnterKey, detailTree, reducedMotion)
    val detailSubtitle = historyV5WorkspaceAgentLabel(detailChats, acpProviders).orEmpty()
    Box(
        modifier = Modifier
            .fillMaxSize()
            .appPredictiveBackForeground(detailBack)
            .historyDetailSlide(detailProgress, detailBack, reducedMotion, onFinishDetail)
            .background(canvas)
    ) {
        LazyColumn(
            state = detailListState,
            contentPadding = PaddingValues(top = statusBarTop, bottom = bottomEdgeHeight + 16.dp),
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp)
        ) {
            item("v5-detail-header") {
                ChatHistoryV5WorkspaceDetailHeader(
                    title = activeDetail.second,
                    subtitle = detailSubtitle,
                    showArchived = showArchived,
                    card = card,
                    colors = colors,
                    onBack = onBack,
                    onToggleShowArchived = onToggleShowArchived,
                    onTerminal = onTerminal,
                    onFiles = onFiles,
                    onNewChat = onNewChat,
                )
            }
            if (detailChats.isEmpty()) {
                item("workspace-history-empty") {
                    Box(dsObjectItemMotion().fillMaxWidth()) {
                        DsEmptyState(
                            icon = DsIconKind.Chat.vector,
                            title = stringResource(R.string.chat_history_drawer_no_recent_chats)
                        )
                    }
                }
            } else {
                item("v5-detail-chats-card") {
                    DsGroupedCard(modifier = Modifier.fillMaxWidth()) {
                        detailTree.forEachIndexed { index, item ->
                            if (index > 0 && item.depth == 0) {
                                DsInsetDivider(startIndent = 51.dp)
                            }
                            val entry = detailRowMotion[item.conv.id] ?: Modifier
                            Box(Modifier.fillMaxWidth().then(entry)) {
                                historyRow(item, showAgentLogo)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun ChatHistoryV5NewChatButton(
    card: Color,
    colors: ColorScheme,
    dockProgress: () -> Float,
    onNewChat: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val newChatInteraction = remember { MutableInteractionSource() }
    val newChatGlass = dsMaterialHasBackdrop()
    val isDark = isAppInDarkTheme()
    val newChatMaterial = if (newChatGlass) {
        Modifier.dsMaterialBackdrop(CircleShape, card, pressedScale = 1.03f)
    } else {
        Modifier
            .pressScaleFeedback(newChatInteraction)
            .dsSubtleSpecularHighlight(CircleShape, enabled = true)
    }
    Box(
        modifier = modifier
            .heightIn(min = 48.dp)
            .dsDockCollapseLowerLayer(progress = dockProgress, slideDistanceDp = 64.dp)
            .dsFloatingControlElevation(shape = CircleShape, isDark = isDark)
            .then(newChatMaterial)
            .clip(CircleShape)
            .background(if (newChatGlass) Color.Transparent else dsMaterialCardColor(card))
            .clickable(
                interactionSource = newChatInteraction,
                indication = LocalIndication.current,
                role = Role.Button,
                onClick = onNewChat,
            ),
        contentAlignment = Alignment.Center,
    ) {
        CompositionLocalProvider(
            LocalContentColor provides colors.primary,
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 18.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = DsRoundedIcons.Edit,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = stringResource(R.string.chat_history_drawer_new_chat_short),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1
                )
            }
        }
    }
}
