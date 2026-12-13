package ai.antigem.ui.agents

import androidx.compose.ui.draw.clip
import ai.antigem.theme.chatContentColors

import ai.antigem.theme.AppMotion

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.theme.AppColors
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.MoreVert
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
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.AgentRequestFrame
import ai.antigem.ui.components.MarkdownContent
import ai.antigem.ui.components.label
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsNestedPopupContent
import ai.antigem.ui.designsystem.DsPopupBackHeader
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField

private val AllowGreen: androidx.compose.ui.graphics.Color get() = ai.antigem.theme.AppColors.success
private val DenyRed: androidx.compose.ui.graphics.Color get() = ai.antigem.theme.AppColors.danger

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
    submissionPending: ((String) -> Boolean)? = null,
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
            ApprovalBody(current, count = items.size, onAllowAll = onAllowAll, onDenyAll = onDenyAll,
                submissionPending = submissionPending?.invoke(current.key))
        }
    }
}

@Composable
private fun ApprovalBody(item: ApprovalItem, count: Int, onAllowAll: (() -> Unit)?, onDenyAll: (() -> Unit)?,
    submissionPending: Boolean?) {
    var denying by remember(item.key) { mutableStateOf(false) }
    var localSubmitted by remember(item.key) { mutableStateOf(false) }
    val submitted = submissionPending ?: localSubmitted
    val denyLabel = item.denyLabel ?: stringResource(R.string.agent_approval_panel_deny)
    val denyPlaceholder = item.denyPlaceholder ?: stringResource(R.string.main_ui_tell_the_agent_what_to_do_instead)
    var feedback by remember(item.key) { mutableStateOf("") }
    var menuOpen by remember(item.key) { mutableStateOf(false) }
    var menuPage by remember(item.key) { mutableStateOf(ApprovalMenuPage.ROOT) }
    val hasBatchActions = count > 1 && (onAllowAll != null || onDenyAll != null)
    val inStandardActionRow = item.nativeActions == null && !denying && item.secondary.isEmpty()
    var previewExpanded by remember(item.key) { mutableStateOf(false) }

    fun submitOnce(action: () -> Unit) {
        if (submitted) return
        if (submissionPending == null) localSubmitted = true
        action()
    }

    AgentRequestFrame(
        title = item.title,
        subtitle = listOfNotNull(item.agent.label(), item.subtitle).joinToString(" · "),
        counter = if (count > 1) stringResource(R.string.agent_approval_panel_1_of, count.toString()) else null,
        icon = item.icon,
        tone = DsStatusTone.NEUTRAL,
        iconColor = chatContentColors().warning,
        actions = {
            val nativeActions = item.nativeActions
            if (nativeActions != null) {
                val allow = nativeActions.singleOrNull { it.second == DsButtonKind.PRIMARY }
                val reject = nativeActions.singleOrNull { it.second == DsButtonKind.DANGER }
                if (nativeActions.size == 2 && allow != null && reject != null &&
                    nativeActions.all { it.first.description.isNullOrBlank() }) {
                    DsActionPair(
                        secondaryLabel = reject.first.label,
                        primaryLabel = allow.first.label,
                        onSecondary = { submitOnce(reject.first.onClick) },
                        onPrimary = { submitOnce(allow.first.onClick) },
                        secondaryEnabled = !submitted,
                        primaryEnabled = !submitted,
                        primaryLoading = submitted
                    )
                } else {
                    nativeActions.forEach { (choice, kind) ->
                        DsButton(
                            text = choice.label,
                            onClick = { submitOnce(choice.onClick) },
                            kind = kind,
                            enabled = !submitted,
                            modifier = Modifier.fillMaxWidth()
                        )
                        choice.description?.takeIf { it.isNotBlank() }?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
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
                        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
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
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                if (item.always.isNotEmpty() || hasBatchActions) {
                                    ApprovalUnifiedOverflowMenu(
                                        expanded = menuOpen,
                                        page = menuPage,
                                        hasBatchActions = hasBatchActions,
                                        alwaysChoices = item.always,
                                        count = count,
                                        submitted = submitted,
                                        onAllowAll = onAllowAll,
                                        onDenyAll = onDenyAll,
                                        onOpen = {
                                            menuPage = if (hasBatchActions) ApprovalMenuPage.ROOT else ApprovalMenuPage.ALWAYS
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
                                DsActionPair(
                                    secondaryLabel = denyLabel,
                                    primaryLabel = item.primary.label,
                                    onSecondary = { denying = true },
                                    onPrimary = { submitOnce(item.primary.onClick) },
                                    secondaryEnabled = !submitted,
                                    primaryEnabled = !submitted,
                                    primaryLoading = submitted,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                    }
                }
            }
        }
    ) {
        if (hasBatchActions && !inStandardActionRow) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                ApprovalUnifiedOverflowMenu(
                    expanded = menuOpen,
                    page = menuPage,
                    hasBatchActions = true,
                    alwaysChoices = emptyList(),
                    count = count,
                    submitted = submitted,
                    onAllowAll = onAllowAll,
                    onDenyAll = onDenyAll,
                    onOpen = {
                        menuPage = ApprovalMenuPage.ROOT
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
        }
        item.target?.let {
            Text(
                it,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.5.sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (!item.preview.isNullOrBlank()) {
            val isLongPreview = item.preview.length > 90 || item.preview.count { it == '\n' } >= 2
            Surface(
                shape = RoundedCornerShape(AgclioDesign.radii.sm),
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.05f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.07f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .animateContentSize(AppMotion.Springs.disclosureSize(AgclioDesign.reducedMotion))
                    .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                    .clickable(enabled = isLongPreview || !item.reason.isNullOrBlank()) {
                        previewExpanded = !previewExpanded
                    }
            ) {
                Text(
                    previewText(item.preview),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.5.sp,
                    lineHeight = 16.sp,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = if (previewExpanded) Int.MAX_VALUE else 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = if (previewExpanded) {
                        Modifier.heightIn(max = 170.dp).verticalScroll(rememberScrollState()).padding(horizontal = 10.dp, vertical = 7.dp)
                    } else {
                        Modifier.padding(horizontal = 10.dp, vertical = 7.dp)
                    }
                )
            }
        }
        if (!item.markdown.isNullOrBlank()) {
            Surface(
                shape = RoundedCornerShape(AgclioDesign.radii.sm),
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.04f),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.heightIn(max = 220.dp).verticalScroll(rememberScrollState()).padding(10.dp)) {
                    MarkdownContent(content = item.markdown)
                }
            }
        }
        item.reason?.takeIf { it.isNotBlank() && (item.preview.isNullOrBlank() || previewExpanded) }?.let {
            Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f))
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
) {
    Box {
        DsIconButton(
            icon = DsRoundedIcons.More,
            label = if (hasBatchActions) {
                stringResource(R.string.text_selection_more)
            } else {
                stringResource(R.string.agent_approval_panel_always)
            },
            onClick = onOpen,
            enabled = !submitted,
        )
        DsAnchoredPopup(expanded = expanded, onDismissRequest = onDismiss) {
            DsNestedPopupContent(
                targetState = page,
                isForward = { from, to -> from == ApprovalMenuPage.ROOT && to == ApprovalMenuPage.ALWAYS },
            ) { currentPage ->
                when (currentPage) {
                    ApprovalMenuPage.ROOT -> {
                        if (alwaysChoices.isNotEmpty()) {
                            DsActionItem(
                                text = { Text(stringResource(R.string.agent_approval_panel_always)) },
                                trailingIcon = { Icon(DsRoundedIcons.Right, null, modifier = Modifier.size(16.dp)) },
                                enabled = !submitted,
                                onClick = { onNavigate(ApprovalMenuPage.ALWAYS) },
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
                        if (hasBatchActions) {
                            DsPopupBackHeader(
                                title = stringResource(R.string.agent_approval_panel_always),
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
            line.startsWith("# ") -> withStyle(SpanStyle(color = ai.antigem.theme.AppColors.textSecondary)) { append(line) }
            else -> append(line)
        }
    }
}
