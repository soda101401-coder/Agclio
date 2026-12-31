package com.agclio.ui.agents

import com.agclio.core.resources.R
import com.agclio.domain.model.AgentKind
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppColors
import com.agclio.theme.AppMotion
import com.agclio.theme.chatContentColors
import com.agclio.ui.components.AgentRequestFrame
import com.agclio.ui.components.MarkdownContent
import com.agclio.ui.components.label
import com.agclio.ui.designsystem.DsActionItem
import com.agclio.ui.designsystem.DsActionPair
import com.agclio.ui.designsystem.DsAnchoredPopup
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsIconButton
import com.agclio.ui.designsystem.DsMorphingContent
import com.agclio.ui.designsystem.DsNestedPopupContent
import com.agclio.ui.designsystem.DsPopupBackHeader
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.designsystem.DsTextField
import com.agclio.ui.designsystem.dsGroupedCanvasColor
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val AllowGreen: Color get() = AppColors.success
private val DenyRed: Color get() = AppColors.danger

private enum class ApprovalMenuPage {
    ROOT,
    ALWAYS,
}

class ApprovalChoice(val label: String, val description: String? = null, val onClick: () -> Unit)

/** One permission request in the approval panel, whichever agent asked. */
class ApprovalItem(
    val key: String,
    val agent: AgentKind,
    val icon: ImageVector,
    val title: String,
    /** Tool name or short context under the title. */
    val subtitle: String? = null,
    /** File path, URL or host the request is about. */
    val target: String? = null,
    /** Monospace body; lines starting with "+ " / "- " are colored as a diff. */
    val preview: String? = null,
    /** Markdown body (a plan to review). */
    val markdown: String? = null,
    /** Why the agent is asking (shown under the preview). */
    val reason: String? = null,
    val primary: ApprovalChoice,
    /** Extra full-width choices (plan approval). */
    val secondary: List<ApprovalChoice> = emptyList(),
    /** "Always allow…" menu. */
    val always: List<ApprovalChoice> = emptyList(),
    val denyLabel: String? = null,
    val denyPlaceholder: String? = null,
    /** Native options already describe their exact operation; no synthetic feedback step. */
    val nativeActions: List<Pair<ApprovalChoice, DsButtonKind>>? = null,
    /** The provider actually offers a distinct conversation-scoped choice. */
    val sessionChoice: ApprovalChoice? = null,
    /** Standard permission decision, not a plan review or a generic questionnaire. */
    val directDecision: Boolean = false,
    val cancelFeedback: Boolean = false,
    val onDeny: (feedback: String?) -> Unit
)

/**
 * Approval panel docked above the input. Shows one request at a time (the oldest), with allow / always allow /
 * deny-with-feedback; with several waiting, a counter and allow-all / deny-all.
 */
@Composable
fun AgentApprovalPanel(
    items: List<ApprovalItem>,
    modifier: Modifier = Modifier,
    onAllowAll: (() -> Unit)? = null,
    onDenyAll: (() -> Unit)? = null,
    submissionPending: ((String) -> Boolean?)? = null,
) {
    val item = items.firstOrNull() ?: return
    val reducedMotion = AgclioDesign.reducedMotion
    val pulseScale = remember { Animatable(1f) }
    LaunchedEffect(item.key, reducedMotion) {
        if (reducedMotion) {
            pulseScale.snapTo(1f)
            return@LaunchedEffect
        }
        pulseScale.snapTo(0.985f)
        pulseScale.animateTo(1.015f, AppMotion.standardTween(AppMotion.Durations.MICRO))
        pulseScale.animateTo(1f, AppMotion.Springs.gentle())
    }
    DsMorphingContent(
        targetState = item,
        contentKey = { it.key },
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 6.dp)
            .graphicsLayer {
                scaleX = pulseScale.value
                scaleY = pulseScale.value
                transformOrigin = TransformOrigin(0.5f, 1f)
            },
        label = "approval"
    ) { current ->
        key(current.key) {
            ApprovalBody(
                item = current,
                count = items.size,
                onAllowAll = onAllowAll,
                onDenyAll = onDenyAll,
                submissionPending = submissionPending?.invoke(current.key)
            )
        }
    }
}

@Composable
private fun ApprovalBody(
    item: ApprovalItem,
    count: Int,
    onAllowAll: (() -> Unit)?,
    onDenyAll: (() -> Unit)?,
    submissionPending: Boolean?
) {
    var denying by remember(item.key) { mutableStateOf(false) }
    var localSubmitted by remember(item.key) { mutableStateOf(false) }
    val submitted = submissionPending ?: localSubmitted
    val denyLabel = item.denyLabel ?: stringResource(R.string.agent_approval_panel_deny)
    val denyPlaceholder = item.denyPlaceholder ?: stringResource(R.string.main_ui_tell_the_agent_what_to_do_instead)
    var feedback by remember(item.key) { mutableStateOf("") }
    var menuOpen by remember(item.key) { mutableStateOf(false) }
    var menuPage by remember(item.key) { mutableStateOf(ApprovalMenuPage.ROOT) }
    val hasBatchActions = count > 1 && (onAllowAll != null || onDenyAll != null)
    val showOverflowMenu = !denying && (hasBatchActions || item.cancelFeedback ||
        (item.nativeActions == null && item.secondary.isEmpty() && item.always.isNotEmpty()))
    var previewExpanded by remember(item.key) { mutableStateOf(false) }

    fun submitOnce(action: () -> Unit) {
        if (submitted) return
        if (submissionPending == null) localSubmitted = true
        action()
    }

    val cleanSubtitle = item.subtitle
        ?.trim()
        ?.takeIf { it.isNotEmpty() && !it.equals(item.title.trim(), ignoreCase = true) }

    AgentRequestFrame(
        title = item.title,
        subtitle = cleanSubtitle,
        counter = if (count > 1) stringResource(R.string.agent_approval_panel_1_of, count.toString()) else null,
        icon = item.icon,
        tone = DsStatusTone.NEUTRAL,
        iconColor = chatContentColors().warning,
        sourceBadge = item.agent.label(),
        headerTrailing = if (showOverflowMenu) {
            {
                val availableAlways = if (item.nativeActions == null && item.secondary.isEmpty()) item.always else emptyList()
                ApprovalUnifiedOverflowMenu(
                    expanded = menuOpen,
                    page = menuPage,
                    hasBatchActions = hasBatchActions,
                    alwaysChoices = availableAlways,
                    count = count,
                    submitted = submitted,
                    onAllowAll = onAllowAll,
                    onDenyAll = onDenyAll,
                    otherActions = item.directDecision,
                    onCancelFeedback = if (item.directDecision && item.cancelFeedback) { { denying = true } } else null,
                    onOpen = {
                        menuPage = if (hasBatchActions || item.cancelFeedback) ApprovalMenuPage.ROOT else ApprovalMenuPage.ALWAYS
                        menuOpen = true
                    },
                    onNavigate = { menuPage = it },
                    onDismiss = {
                        menuOpen = false
                        menuPage = ApprovalMenuPage.ROOT
                    },
                    onSubmitChoice = ::submitOnce,
                )
            }
        } else null,
        actions = {
            val nativeActions = item.nativeActions
            if (nativeActions != null) {
                val primary = nativeActions.singleOrNull { it.second == DsButtonKind.PRIMARY }
                val other = nativeActions.singleOrNull { it.second != DsButtonKind.PRIMARY }
                if (nativeActions.size == 2 && primary != null && other != null &&
                    nativeActions.all { it.first.description.isNullOrBlank() }
                ) {
                    DsActionPair(
                        secondaryLabel = other.first.label,
                        primaryLabel = primary.first.label,
                        onSecondary = { submitOnce(other.first.onClick) },
                        onPrimary = { submitOnce(primary.first.onClick) },
                        secondaryEnabled = !submitted,
                        primaryEnabled = !submitted,
                        primaryLoading = submitted
                    )
                } else {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                    ) {
                        nativeActions.forEach { (choice, kind) ->
                            DsButton(
                                text = choice.label,
                                onClick = { submitOnce(choice.onClick) },
                                kind = kind,
                                enabled = !submitted,
                                modifier = Modifier.fillMaxWidth()
                            )
                            choice.description?.takeIf { it.isNotBlank() }?.let {
                                Text(
                                    text = it,
                                    style = AgclioDesign.typography.rowSubtitle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            } else {
                DsMorphingContent(
                    targetState = denying,
                    direction = { from, to -> if (to && !from) 1 else if (!to && from) -1 else 0 },
                    modifier = Modifier.fillMaxWidth(),
                    label = "approval_actions_mode"
                ) { isDenying ->
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                    ) {
                        if (isDenying) {
                            DsTextField(
                                value = feedback,
                                onValueChange = { feedback = it },
                                placeholder = denyPlaceholder,
                                enabled = !submitted,
                                singleLine = false,
                                maxLines = 4,
                                modifier = Modifier.fillMaxWidth()
                            )
                            DsActionPair(
                                secondaryLabel = stringResource(R.string.agent_approval_panel_back),
                                primaryLabel = denyLabel,
                                onSecondary = { denying = false },
                                onPrimary = { submitOnce { item.onDeny(feedback.trim().ifBlank { null }) } },
                                secondaryEnabled = !submitted,
                                primaryEnabled = !submitted,
                                destructive = item.secondary.isEmpty(),
                                primaryLoading = submitted
                            )
                        } else if (item.secondary.isNotEmpty()) {
                            // plan review: stacked choices
                            DsButton(
                                text = item.primary.label,
                                onClick = { submitOnce(item.primary.onClick) },
                                kind = DsButtonKind.PRIMARY,
                                enabled = !submitted,
                                loading = submitted,
                                modifier = Modifier.fillMaxWidth()
                            )
                            item.secondary.forEach { choice ->
                                DsButton(
                                    text = choice.label,
                                    onClick = { submitOnce(choice.onClick) },
                                    kind = DsButtonKind.SECONDARY,
                                    enabled = !submitted,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                            DsButton(
                                text = "$denyLabel…",
                                onClick = { denying = true },
                                kind = DsButtonKind.TEXT,
                                enabled = !submitted,
                                modifier = Modifier.fillMaxWidth()
                            )
                        } else {
                            item.sessionChoice?.let { session ->
                                DsButton(
                                    text = session.label,
                                    onClick = { submitOnce(session.onClick) },
                                    kind = DsButtonKind.SECONDARY,
                                    enabled = !submitted,
                                    modifier = Modifier.fillMaxWidth()
                                )
                                session.description?.let {
                                    Text(it, style = AgclioDesign.typography.rowSubtitle,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                            DsActionPair(
                                secondaryLabel = if (item.directDecision) stringResource(R.string.accounts_ui_cancel) else denyLabel,
                                primaryLabel = if (item.directDecision) stringResource(R.string.agclio_chat_permission_confirm) else item.primary.label,
                                onSecondary = {
                                    if (item.directDecision) submitOnce { item.onDeny(null) }
                                    else denying = true
                                },
                                onPrimary = { submitOnce(item.primary.onClick) },
                                secondaryEnabled = !submitted,
                                primaryEnabled = !submitted,
                                primaryLoading = submitted
                            )
                        }
                    }
                }
            }
        }
    ) {
        item.target?.takeIf { it.isNotBlank() }?.let {
            Text(
                text = it,
                style = AgclioDesign.typography.codeInline,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (!item.preview.isNullOrBlank()) {
            var previewOverflows by remember(item.key, item.preview) { mutableStateOf(false) }
            val isLongPreview = item.preview.length > 90 || item.preview.count { it == '\n' } >= 2
            val canTogglePreview = isLongPreview || !item.reason.isNullOrBlank() || previewExpanded || previewOverflows
            val insetShape = RoundedCornerShape(AgclioDesign.radii.md)
            Surface(
                shape = insetShape,
                color = dsGroupedCanvasColor(),
                tonalElevation = AgclioDesign.elevation.flat,
                modifier = Modifier
                    .fillMaxWidth()
                    .animateContentSize(AppMotion.Springs.disclosureSize(AgclioDesign.reducedMotion))
                    .clip(insetShape)
                    .clickable(
                        enabled = canTogglePreview,
                        onClickLabel = if (!canTogglePreview) null else stringResource(
                            if (previewExpanded) R.string.notice_collapse_details else R.string.notice_expand_details
                        ),
                    ) {
                        previewExpanded = !previewExpanded
                    }
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = previewText(item.preview),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = if (previewExpanded) Int.MAX_VALUE else 3,
                        overflow = TextOverflow.Ellipsis,
                        onTextLayout = { if (!previewExpanded) previewOverflows = it.didOverflowHeight },
                        modifier = if (previewExpanded) {
                            Modifier
                                .fillMaxWidth()
                                .heightIn(max = 190.dp)
                                .verticalScroll(rememberScrollState())
                                .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.sm)
                        } else {
                            Modifier
                                .fillMaxWidth()
                                .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.sm)
                        }
                    )
                    if (canTogglePreview) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(
                                    start = AgclioDesign.spacing.md,
                                    end = AgclioDesign.spacing.md,
                                    bottom = AgclioDesign.spacing.xs
                                ),
                            horizontalArrangement = Arrangement.End,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = if (previewExpanded) DsRoundedIcons.Up else DsRoundedIcons.Down,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(14.dp)
                            )
                        }
                    }
                }
            }
        }
        if (!item.markdown.isNullOrBlank()) {
            Surface(
                shape = RoundedCornerShape(AgclioDesign.radii.md),
                color = dsGroupedCanvasColor(),
                tonalElevation = AgclioDesign.elevation.flat,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 240.dp)
                        .verticalScroll(rememberScrollState())
                        .padding(AgclioDesign.spacing.md)
                ) {
                    MarkdownContent(content = item.markdown)
                }
            }
        }
        item.reason?.takeIf { it.isNotBlank() && (item.preview.isNullOrBlank() || previewExpanded) }?.let {
            Text(
                text = it,
                style = AgclioDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun ApprovalUnifiedOverflowMenu(
    expanded: Boolean,
    page: ApprovalMenuPage,
    hasBatchActions: Boolean,
    alwaysChoices: List<ApprovalChoice>,
    count: Int,
    submitted: Boolean,
    onAllowAll: (() -> Unit)?,
    onDenyAll: (() -> Unit)?,
    onOpen: () -> Unit,
    onNavigate: (ApprovalMenuPage) -> Unit,
    onDismiss: () -> Unit,
    onSubmitChoice: (() -> Unit) -> Unit,
    otherActions: Boolean,
    onCancelFeedback: (() -> Unit)?,
) {
    Box {
        DsIconButton(
            icon = DsRoundedIcons.More,
            label = if (hasBatchActions || otherActions) {
                stringResource(R.string.text_selection_more)
            } else {
                stringResource(R.string.agent_approval_panel_always)
            },
            onClick = onOpen,
            enabled = !submitted,
            iconSize = AgclioDesign.iconSizes.sm,
        )
        DsAnchoredPopup(expanded = expanded, onDismissRequest = onDismiss) {
            DsNestedPopupContent(
                targetState = page,
                isForward = { from, to -> from == ApprovalMenuPage.ROOT && to == ApprovalMenuPage.ALWAYS },
            ) { currentPage ->
                val optionsLabel = stringResource(if (otherActions) R.string.agclio_chat_permission_other_actions else R.string.agent_approval_panel_always)
                when (currentPage) {
                    ApprovalMenuPage.ROOT -> {
                        if (alwaysChoices.isNotEmpty()) {
                            DsActionItem(
                                text = { Text(optionsLabel) },
                                trailingIcon = { Icon(DsRoundedIcons.Right, null, modifier = Modifier.size(16.dp)) },
                                enabled = !submitted,
                                onClick = { onNavigate(ApprovalMenuPage.ALWAYS) },
                            )
                        }
                        onCancelFeedback?.let { feedback ->
                            DsActionItem(
                                text = { Text(stringResource(R.string.agclio_chat_permission_cancel_feedback)) },
                                enabled = !submitted,
                                onClick = { onDismiss(); feedback() },
                            )
                        }
                        onAllowAll?.let { allowAll ->
                            DsActionItem(
                                text = { Text(stringResource(R.string.agent_approval_panel_allow_all, count.toString())) },
                                enabled = !submitted,
                                onClick = {
                                    onDismiss()
                                    onSubmitChoice(allowAll)
                                },
                            )
                        }
                        onDenyAll?.let { denyAll ->
                            DsActionItem(
                                text = { Text(stringResource(R.string.agent_approval_panel_deny_all, count.toString())) },
                                destructive = true,
                                enabled = !submitted,
                                onClick = {
                                    onDismiss()
                                    onSubmitChoice(denyAll)
                                },
                            )
                        }
                    }
                    ApprovalMenuPage.ALWAYS -> {
                        if (hasBatchActions || onCancelFeedback != null) {
                            DsPopupBackHeader(
                                title = optionsLabel,
                                onBack = { onNavigate(ApprovalMenuPage.ROOT) },
                            )
                        }
                        alwaysChoices.forEach { choice ->
                            DsActionItem(
                                text = {
                                    Column {
                                        Text(choice.label, fontSize = 13.5.sp)
                                        choice.description?.let {
                                            Text(it, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                    }
                                },
                                enabled = !submitted,
                                onClick = {
                                    onDismiss()
                                    onSubmitChoice(choice.onClick)
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun previewText(raw: String): AnnotatedString = buildAnnotatedString {
    raw.lines().forEachIndexed { i, line ->
        if (i > 0) append('\n')
        when {
            line.startsWith("+ ") -> withStyle(SpanStyle(color = AllowGreen)) { append(line) }
            line.startsWith("- ") -> withStyle(SpanStyle(color = DenyRed)) { append(line) }
            line.startsWith("$ ") -> withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(line) }
            line.startsWith("# ") -> withStyle(SpanStyle(color = AppColors.textSecondary)) { append(line) }
            else -> append(line)
        }
    }
}
