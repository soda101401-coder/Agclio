package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.data.agent.agy.AgyChatBackend
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.AppMotion
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.components.MarkdownContent
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsInsetDivider
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsOverlayVisibility
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.dsElevatedFloatingSurfaceColor
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Compact, iOS-aligned dismissible floating card for inline `/btw` side questions
 * branched off the active Antigravity conversation.
 */
@Composable
internal fun ChatBtwSideQuestionCard(
    sideQuestion: AgyChatBackend.SideQuestionState?,
    visible: Boolean,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val reduced = AgclioDesign.reducedMotion
    var lastRendered by remember { mutableStateOf(sideQuestion) }
    if (sideQuestion != null) {
        lastRendered = sideQuestion
    }
    val shown = visible && sideQuestion != null
    val actionsEnabled by rememberUpdatedState(shown)
    val state = sideQuestion ?: lastRendered

    DsOverlayVisibility(
        visible = shown && state != null,
        enter = fadeIn(AppMotion.standardTween(AppMotion.Durations.FAST, reduced)) +
            slideInVertically(AppMotion.Springs.snappy(reduced)) { -it / 5 },
        exit = fadeOut(AppMotion.standardTween(AppMotion.Durations.MICRO, reduced)) +
            slideOutVertically(AppMotion.Springs.snappy(reduced)) { -it / 5 },
        modifier = modifier,
    ) {
        val current = state ?: return@DsOverlayVisibility
        val isDark = isAppInDarkTheme()
        val haptic = LocalHapticFeedback.current
        var expanded by remember(current.parentConversationId, current.question) { mutableStateOf(true) }
        var autoFollow by remember(current.parentConversationId, current.question) { mutableStateOf(true) }
        val scrollState = rememberScrollState()

        LaunchedEffect(scrollState) {
            snapshotFlow {
                scrollState.isScrollInProgress to (scrollState.maxValue - scrollState.value <= 48)
            }.collect { (inProgress, nearBottom) ->
                if (inProgress) {
                    autoFollow = nearBottom
                }
            }
        }

        LaunchedEffect(current.answer.length, current.isRunning, expanded, autoFollow) {
            if (expanded && current.isRunning && autoFollow && scrollState.maxValue > 0) {
                scrollState.scrollTo(scrollState.maxValue)
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .then(if (shown) Modifier else Modifier.clearAndSetSemantics { hideFromAccessibility() })
                .padding(horizontal = AgclioDesign.spacing.md),
            contentAlignment = Alignment.TopCenter,
        ) {
            DsGroupedCard(
                modifier = Modifier.widthIn(max = 560.dp),
                containerColor = dsElevatedFloatingSurfaceColor(),
                contentPadding = PaddingValues(
                    horizontal = AgclioDesign.spacing.md,
                    vertical = AgclioDesign.spacing.sm,
                ),
            ) {
                val chevronRotation = AppMotion.disclosureRotation(expanded)
                val headerInteraction = remember { MutableInteractionSource() }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.small)
                        .clickable(
                            enabled = shown,
                            interactionSource = headerInteraction,
                            indication = null,
                            onClickLabel = stringResource(
                                if (expanded) R.string.agclio_status_collapse else R.string.agclio_status_expand,
                            ),
                            role = Role.Button,
                            onClick = {
                                if (actionsEnabled) {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    expanded = !expanded
                                }
                            },
                        ),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                ) {
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(
                                MaterialTheme.colorScheme.primary.copy(alpha = if (isDark) 0.20f else 0.12f),
                            ),
                    ) {
                        Text(
                            text = "/btw",
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontWeight = FontWeight.SemiBold,
                                letterSpacing = 0.sp,
                            ),
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                            maxLines = 1,
                        )
                    }
                    Text(
                        text = current.question,
                        style = AgclioDesign.typography.rowTitle.copy(
                            fontSize = 14.sp,
                            lineHeight = 19.sp,
                        ),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = if (expanded) 2 else 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (current.toolCallCount > 0) {
                        DsStatusPill(
                            label = "${current.toolCallCount}",
                            numeric = true,
                        )
                    }
                    Icon(
                        imageVector = DsRoundedIcons.Down,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .size(16.dp)
                            .graphicsLayer { rotationZ = chevronRotation.value },
                    )
                    DsCircleIconButton(
                        icon = DsRoundedIcons.Close,
                        contentDescription = stringResource(R.string.accounts_ui_close),
                        onClick = {
                            if (actionsEnabled) {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onDismiss()
                            }
                        },
                        size = 28.dp,
                        iconSize = 15.dp,
                        containerColor = MaterialTheme.colorScheme.onSurface.copy(
                            alpha = if (isDark) 0.10f else 0.06f,
                        ),
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        border = BorderStroke(
                            AgclioDesign.borders.hairline,
                            Color.Transparent,
                        ),
                    )
                }

                DsExpandableContent(expanded = expanded) {
                    Spacer(Modifier.height(AgclioDesign.spacing.sm))
                    DsInsetDivider(startIndent = 0.dp)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 220.dp)
                            .verticalScroll(scrollState)
                            .padding(top = AgclioDesign.spacing.sm),
                        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                    ) {
                        if (current.answer.isNotBlank()) {
                            SelectionContainer {
                                MarkdownContent(
                                    content = current.answer,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                        if (current.isRunning) {
                            DsLoadingRow(
                                label = stringResource(
                                    if (current.answer.isBlank()) R.string.agclio_chat_btw_thinking
                                    else R.string.agclio_chat_btw_generating,
                                ),
                            )
                        }
                        val errorText = current.error?.takeIf { it.isNotBlank() }
                        if (errorText != null) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(MaterialTheme.shapes.small)
                                    .background(AppColors.danger.copy(alpha = if (isDark) 0.16f else 0.10f))
                                    .padding(horizontal = AgclioDesign.spacing.sm, vertical = AgclioDesign.spacing.xs),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                            ) {
                                Icon(
                                    imageVector = DsRoundedIcons.Error,
                                    contentDescription = null,
                                    tint = AppColors.danger,
                                    modifier = Modifier.size(15.dp),
                                )
                                Text(
                                    text = errorText,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = AppColors.danger,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
