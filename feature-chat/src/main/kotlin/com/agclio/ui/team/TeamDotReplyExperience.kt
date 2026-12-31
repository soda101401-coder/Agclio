package com.agclio.ui.team

import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.agclio.core.resources.R
import com.agclio.domain.model.AgentKind
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppMotion
import com.agclio.theme.DsPopupTriggerState
import com.agclio.theme.dsJellyPopupRebound
import com.agclio.theme.isAppInDarkTheme
import com.agclio.ui.designsystem.DsCircleIconButton
import com.agclio.ui.designsystem.DsExpandableContent
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsPopupSourceKind
import com.agclio.ui.designsystem.dsReportButtonAnchor
import com.agclio.ui.designsystem.DsSolidFloatingSurface
import com.agclio.ui.designsystem.DsSquircleShape
import com.agclio.ui.designsystem.DsSurfaceRimTier
import com.agclio.ui.designsystem.dsFloatingSurfaceChrome
import com.agclio.ui.designsystem.dsGroupedCardColor
import com.agclio.ui.designsystem.dsHighContrastFill
import com.agclio.ui.designsystem.dsOnHighContrastFill
import com.agclio.ui.designsystem.dsSurfaceInnerRim

/**
 * Apple iMessage-style stacked quote bubble rendered ABOVE the sent reply bubble,
 * with a subtle curved connector linking the quoted snippet to the reply below.
 */
@Composable
internal fun TeamDotStackedQuoteBlock(
    replyTo: TeamDotReplyRef,
    isUserSide: Boolean,
    modifier: Modifier = Modifier,
) {
    val isDark = isAppInDarkTheme()
    val quoteText = remember(replyTo.snippet, replyTo.senderName) {
        replyTo.snippet.ifBlank { replyTo.senderName }.replace('\n', ' ').replace('\r', ' ')
    }
    val quoteShape = remember { DsSquircleShape(14.dp) }
    val quoteBg = MaterialTheme.colorScheme.onSurface.copy(alpha = if (isDark) 0.08f else 0.055f)
    val quoteFg = MaterialTheme.colorScheme.onSurface.copy(alpha = if (isDark) 0.70f else 0.64f)
    val connectorColor = MaterialTheme.colorScheme.onSurface.copy(alpha = if (isDark) 0.24f else 0.20f)

    Row(
        modifier = modifier
            .padding(
                start = if (isUserSide) 0.dp else 10.dp,
                end = if (isUserSide) 10.dp else 0.dp,
            ),
        verticalAlignment = Alignment.Bottom,
    ) {
        if (!isUserSide) {
            QuoteThreadConnector(
                isUserSide = false,
                color = connectorColor,
                modifier = Modifier
                    .size(width = 14.dp, height = 20.dp)
                    .offset(y = 4.dp),
            )
        }
        Box(
            modifier = Modifier
                .widthIn(max = 224.dp)
                .clip(quoteShape)
                .background(quoteBg)
                .dsSurfaceInnerRim(shape = quoteShape, tier = DsSurfaceRimTier.TACTILE)
                .padding(horizontal = 11.dp, vertical = 7.dp),
        ) {
            Text(
                text = quoteText,
                style = MaterialTheme.typography.bodySmall.copy(
                    fontSize = 12.sp,
                    lineHeight = 16.5.sp,
                ),
                color = quoteFg,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (isUserSide) {
            QuoteThreadConnector(
                isUserSide = true,
                color = connectorColor,
                modifier = Modifier
                    .size(width = 14.dp, height = 20.dp)
                    .offset(y = 4.dp),
            )
        }
    }
}

@Composable
private fun QuoteThreadConnector(
    isUserSide: Boolean,
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val path = Path().apply {
            if (isUserSide) {
                moveTo(0f, h * 0.20f)
                cubicTo(w * 0.72f, h * 0.20f, w * 0.90f, h * 0.45f, w * 0.90f, h)
            } else {
                moveTo(w, h * 0.20f)
                cubicTo(w * 0.28f, h * 0.20f, w * 0.10f, h * 0.45f, w * 0.10f, h)
            }
        }
        drawPath(
            path = path,
            color = color,
            style = Stroke(width = 1.5.dp.toPx(), cap = StrokeCap.Round),
        )
    }
}

/**
 * Full-screen blurred focused-reply overlay modeled after Apple iMessage inline reply:
 * - Background chat stream blurs underneath; only the quoted bubble stays in sharp focus.
 * - Short/medium messages rest at the bottom right above the minimal `+ Reply` composer.
 * - Long messages overflow into vertical scrolling starting at scroll=0 so the top of the
 *   message stays pinned cleanly below the header and never gets clipped off-screen.
 */
@Composable
internal fun TeamDotFocusedReplyOverlay(
    target: TeamDotFocusedReplyTarget?,
    headerTitle: String,
    avatarText: String,
    agentKind: AgentKind?,
    bubbleStyle: DotBubbleStyle,
    draft: String,
    onDraftChange: (String) -> Unit,
    sendEnabled: Boolean,
    pendingAttachments: List<TeamDotAttachment> = emptyList(),
    onRemovePendingAttachment: (String) -> Unit = {},
    attachmentMenuTrigger: DsPopupTriggerState,
    isAttachmentMenuOpen: Boolean,
    onAttachmentAnchorChanged: (IntRect) -> Unit,
    onPickAttachment: () -> Unit,
    onSend: (TeamDotFocusedReplyTarget) -> Unit,
    onDismiss: () -> Unit,
) {
    val reducedMotion = AgclioDesign.reducedMotion
    val isDark = isAppInDarkTheme()
    val context = LocalContext.current
    val palette = resolveDotBubblePalette(bubbleStyle, isDark)
    val focusRequester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current

    BackHandler(enabled = target != null) {
        keyboard?.hide()
        onDismiss()
    }

    AnimatedVisibility(
        visible = target != null,
        modifier = Modifier.fillMaxSize(),
        enter = fadeIn(AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion)) + scaleIn(
            initialScale = if (reducedMotion) 1f else 0.97f,
            animationSpec = AppMotion.Springs.snappy(reducedMotion),
        ),
        exit = fadeOut(AppMotion.standardTween(AppMotion.Durations.MICRO, reducedMotion)) + scaleOut(
            targetScale = if (reducedMotion) 1f else 0.97f,
            animationSpec = AppMotion.Springs.snappy(reducedMotion),
        ),
    ) {
        // AnimatedVisibility retains its own composition through the exit. Keep the
        // exact departing quote/header there only, then dispose with the transition.
        var departingTarget by remember { mutableStateOf(target) }
        var departingHeader by remember { mutableStateOf(Triple(headerTitle, avatarText, agentKind)) }
        val active = target ?: departingTarget ?: return@AnimatedVisibility
        val header = if (target != null) Triple(headerTitle, avatarText, agentKind) else departingHeader
        val interactive = target != null
        SideEffect {
            if (target != null) {
                departingTarget = target
                departingHeader = header
            }
        }
        val scrollState = rememberScrollState(0)
        LaunchedEffect(active.roomId, active.replyRef.messageId, active.outputFile?.path) {
            scrollState.scrollTo(0)
        }
        LaunchedEffect(active.roomId, active.replyRef.messageId, active.outputFile?.path, interactive) {
            if (interactive) {
                if (runCatching { focusRequester.requestFocus() }.getOrDefault(false)) keyboard?.show()
            } else keyboard?.hide()
        }
        val scrimColor = if (isDark) Color(0xFF040508).copy(alpha = 0.74f) else Color(0xFFF5F6F8).copy(alpha = 0.80f)
        val bubbleShape = remember(palette.cornerRadiusDp) { DsSquircleShape(palette.cornerRadiusDp.dp) }
        val formattedTime = remember(active.timestampMs) {
            if (active.timestampMs > 0L) {
                DateUtils.getRelativeDateTimeString(
                    context,
                    active.timestampMs,
                    DateUtils.MINUTE_IN_MILLIS,
                    DateUtils.WEEK_IN_MILLIS,
                    DateUtils.FORMAT_ABBREV_RELATIVE,
                ).toString()
            } else {
                ""
            }
        }
        val hasReadyAttachments = pendingAttachments.any { !it.isUploading }
        val anyUploading = pendingAttachments.any { it.isUploading }
        val canSend = interactive && (draft.isNotBlank() || hasReadyAttachments) && !anyUploading && sendEnabled

        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(scrimColor)
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {
                        if (interactive) {
                            keyboard?.hide()
                            onDismiss()
                        }
                    },
                ),
        ) {
            // Top bar: centered avatar + title, top-right circular close button
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
            ) {
                Column(
                    modifier = Modifier.align(Alignment.Center),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    TeamDotAvatarBadge(
                        avatarText = header.second,
                        agentKind = header.third,
                        size = 30.dp,
                    )
                    Text(
                        text = header.first,
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                DsCircleIconButton(
                    icon = DsRoundedIcons.Close,
                    contentDescription = stringResource(R.string.team_dot_clear_history_cancel),
                    onClick = {
                        if (interactive) {
                            keyboard?.hide()
                            onDismiss()
                        }
                    },
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .dsFloatingSurfaceChrome(
                            shape = CircleShape,
                            isDark = isDark,
                        ),
                    size = 36.dp,
                    iconSize = 18.dp,
                    containerColor = Color.Transparent,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                )
            }

            // Focused bubble stage:
            // Arrangement.Bottom keeps short/medium bubbles resting right above the `+ Reply` composer.
            // verticalScroll(rememberScrollState(0)) keeps long bubbles pinned to their top under the header.
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(scrollState)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.Bottom,
                horizontalAlignment = if (active.isUser) Alignment.End else Alignment.Start,
            ) {
                if (formattedTime.isNotBlank()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 10.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = formattedTime,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (active.outputFile != null) {
                    TeamDotOutputFilePreviewBubble(
                        file = active.outputFile,
                        bubbleBackground = palette.leftBackgroundOverride ?: dsGroupedCardColor(),
                        modifier = Modifier.clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = {},
                        ),
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .widthIn(max = 312.dp)
                            .clip(bubbleShape)
                            .background(
                                if (active.isUser) palette.userBackground
                                else (palette.leftBackgroundOverride ?: dsGroupedCardColor()),
                            )
                            .dsSurfaceInnerRim(shape = bubbleShape, tier = DsSurfaceRimTier.TACTILE)
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = {},
                            )
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                    ) {
                        Text(
                            text = active.fullText.ifBlank { active.replyRef.snippet },
                            style = teamDotMessageTextStyle(),
                            color = if (active.isUser) palette.userContent else MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
                Spacer(modifier = Modifier.height(6.dp))
            }

            DsExpandableContent(
                expanded = pendingAttachments.isNotEmpty(),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AgclioDesign.spacing.screenHorizontal)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                    ),
            ) {
                TeamDotPendingAttachmentStrip(
                    attachments = pendingAttachments,
                    onRemove = onRemovePendingAttachment,
                )
            }

            // Minimal `+ Reply` bottom composer
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AgclioDesign.spacing.screenHorizontal, vertical = AgclioDesign.spacing.sm)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                    ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
            ) {
                DsSolidFloatingSurface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(AgclioDesign.radii.composer),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 52.dp)
                            .padding(horizontal = 4.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                    ) {
                        DsCircleIconButton(
                            icon = DsRoundedIcons.Add,
                            contentDescription = stringResource(R.string.team_dot_attach_cd),
                            onClick = { if (interactive) onPickAttachment() },
                            modifier = Modifier
                                .dsReportButtonAnchor(onAttachmentAnchorChanged)
                                .dsJellyPopupRebound(
                                    expanded = isAttachmentMenuOpen,
                                    trigger = attachmentMenuTrigger,
                                    kind = DsPopupSourceKind.BARE,
                                ),
                            size = AgclioDesign.sizes.touchTarget,
                            iconSize = 26.dp,
                            containerColor = Color.Transparent,
                            contentColor = MaterialTheme.colorScheme.onSurface,
                        )
                        BasicTextField(
                            value = draft,
                            onValueChange = { if (interactive) onDraftChange(it) },
                            enabled = interactive,
                            modifier = Modifier
                                .weight(1f)
                                .focusRequester(focusRequester)
                                .padding(vertical = AgclioDesign.spacing.xs),
                            textStyle = MaterialTheme.typography.bodyLarge.copy(
                                color = MaterialTheme.colorScheme.onSurface,
                            ),
                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                            maxLines = 4,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                            keyboardActions = KeyboardActions(onSend = { if (canSend) onSend(active) }),
                            decorationBox = { innerTextField ->
                                Box(
                                    modifier = Modifier.fillMaxWidth(),
                                    contentAlignment = Alignment.CenterStart,
                                ) {
                                    if (draft.isEmpty()) {
                                        Text(
                                            text = stringResource(R.string.team_dot_action_reply),
                                            style = MaterialTheme.typography.bodyLarge,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                        )
                                    }
                                    innerTextField()
                                }
                            },
                        )
                        if (canSend) {
                            DsCircleIconButton(
                                icon = DsRoundedIcons.ArrowUp,
                                contentDescription = stringResource(R.string.team_dot_send_cd),
                                onClick = { onSend(active) },
                                size = AgclioDesign.sizes.touchTarget,
                                visualSize = AgclioDesign.sizes.compactComposerSendButton,
                                iconSize = AgclioDesign.iconSizes.md,
                                containerColor = dsHighContrastFill(),
                                contentColor = dsOnHighContrastFill(),
                            )
                        } else {
                            Spacer(modifier = Modifier.width(8.dp))
                        }
                    }
                }
            }
        }
    }
}
