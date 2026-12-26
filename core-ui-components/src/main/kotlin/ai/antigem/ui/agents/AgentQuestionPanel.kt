package ai.antigem.ui.agents

import ai.antigem.core.resources.R
import ai.antigem.data.remote.dto.AskQuestionOptionDto
import ai.antigem.data.remote.dto.AskQuestionResponseItemDto
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ChoiceQuestion
import ai.antigem.domain.model.ChoiceQuestionnaire
import ai.antigem.domain.model.ToolCall
import ai.antigem.domain.model.ToolType
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.AnimatedVisibility
import ai.antigem.theme.chatContentColors
import ai.antigem.ui.components.AgentRequestFrame
import ai.antigem.ui.components.formatSelectionsSummary
import ai.antigem.ui.components.label
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsCheckbox
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsInsetDivider
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsStateTextField
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.dsAnimatedSelectionFill
import ai.antigem.ui.designsystem.dsHighContrastFill
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import ai.antigem.ui.designsystem.DsSpacedColumn
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.shrinkHorizontally
import ai.antigem.ui.designsystem.dsOnHighContrastFill
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.ui.text.style.TextOverflow

/** A question an agent is waiting on (Claude's AskUserQuestion, Antigravity's ask-choice step). */
class PendingQuestion(val agent: AgentKind, val toolCall: ToolCall, val messageId: String)

/** The newest unanswered question in [messages], if any. */
fun findPendingQuestion(agent: AgentKind, messages: List<ChatMessage>): PendingQuestion? {
    for (msg in messages.asReversed()) {
        val call = msg.toolCalls.lastOrNull { it.toolType == ToolType.ASK_CHOICE && it.status == "AWAITING_CHOICE" && it.questionnaire?.questions?.isNotEmpty() == true }
        if (call != null) return PendingQuestion(agent, call, msg.id)
    }
    return null
}

/**
 * Question panel docked above the input: one question per page with flat option rows (single or multi select),
 * an "Other" answer, and clean two-button actions. Answers use the same format as the in-chat card.
 */
@Composable
fun AgentQuestionPanel(
    question: PendingQuestion,
    onSubmit: (responses: List<AskQuestionResponseItemDto>, summary: String) -> Unit,
    onSkip: (responses: List<AskQuestionResponseItemDto>) -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
    submissionPending: Boolean? = null,
) {
    QuestionnaireRequestPanel(
        requestId = question.toolCall.id,
        questionnaire = question.toolCall.questionnaire ?: return,
        title = stringResource(R.string.choice_questionnaire_card_request_title),
        onSubmit = onSubmit,
        onSkip = onSkip,
        onCancel = onCancel,
        modifier = modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
        submissionPending = submissionPending,
        enableAutoResolution = true,
        sourceBadge = question.agent.label(),
    )
}

/** Shared renderer for native requests that do not have a message tool-call projection. */
@Composable
fun AgentQuestionPanel(
    requestId: String,
    questionnaire: ChoiceQuestionnaire,
    onSubmit: (List<AskQuestionResponseItemDto>, String) -> Unit,
    onDismiss: () -> Unit,
    submitting: Boolean,
    dismissLabel: String? = null,
    modifier: Modifier = Modifier,
) {
    QuestionnaireRequestPanel(
        requestId = requestId,
        questionnaire = questionnaire,
        title = stringResource(R.string.choice_questionnaire_card_request_title),
        onSubmit = onSubmit,
        onSkip = { onDismiss() },
        onCancel = null,
        modifier = modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
        requireAllAnswers = true,
        dismissLabel = dismissLabel ?: stringResource(R.string.agent_question_panel_dismiss_question),
        submissionPending = submitting,
    )
}

/** Shared paged questionnaire for the composer dock and in-chat fallback. */
@Composable
internal fun QuestionnaireRequestPanel(
    requestId: String,
    questionnaire: ChoiceQuestionnaire,
    title: String,
    onSubmit: (responses: List<AskQuestionResponseItemDto>, summary: String) -> Unit,
    onSkip: (responses: List<AskQuestionResponseItemDto>) -> Unit,
    onCancel: (() -> Unit)?,
    modifier: Modifier = Modifier,
    requireAllAnswers: Boolean = false,
    dismissLabel: String? = null,
    submissionPending: Boolean? = null,
    enableAutoResolution: Boolean = false,
    sourceBadge: String? = null,
) {
    val questions = questionnaire.questions
    if (questions.isEmpty()) return

    // state survives recomposition but resets for the next question set
    val selected = remember(requestId, questionnaire) { mutableStateMapOf<String, Set<String>>() }
    val otherOn = remember(requestId, questionnaire) { mutableStateMapOf<String, Boolean>() }
    val otherTexts = remember(requestId, questionnaire) { mutableMapOf<String, TextFieldState>() }
    fun customState(qid: String) = otherTexts.getOrPut(qid) { TextFieldState() }
    var page by remember(requestId, questionnaire) { mutableIntStateOf(0) }
    var localSubmitted by remember(requestId, questionnaire) { mutableStateOf(false) }
    val submitted = submissionPending ?: localSubmitted
    val current = questions[page.coerceIn(0, questions.lastIndex)]
    var snoozed by remember(requestId, questionnaire) { mutableStateOf(false) }
    var remaining by remember(requestId, questionnaire) { mutableIntStateOf(0) }
    fun noteEnabled(q: ChoiceQuestion) = otherOn[q.id] == true ||
        (q.allowOptionNotes && (q.allowCustomAnswer || q.options.isEmpty() || selected[q.id].orEmpty().isNotEmpty()))

    fun answered(q: ChoiceQuestion) = selected[q.id].orEmpty().isNotEmpty() ||
        (noteEnabled(q) && customState(q.id).text.toString().isNotBlank())
    fun canLeave(q: ChoiceQuestion) = q.allowEmpty || answered(q)

    fun responses(skipAll: Boolean) = questions.map { q ->
        val options = q.options.map { AskQuestionOptionDto(id = it.id, text = it.label) }
        val picked = selected[q.id].orEmpty()
        val write = customState(q.id).text.toString().trim().takeIf { noteEnabled(q) && it.isNotBlank() }
        if (skipAll || (picked.isEmpty() && write == null && !q.allowEmpty)) {
            AskQuestionResponseItemDto(question = q.prompt, options = options, isMultiSelect = if (q.isMultiSelect) true else null, skipped = true)
        } else {
            AskQuestionResponseItemDto(
                question = q.prompt,
                options = options,
                isMultiSelect = if (q.isMultiSelect) true else null,
                selectedOptionIds = picked.toList().ifEmpty { null },
                writeInResponse = write
            )
        }
    }

    val isLast = page >= questions.lastIndex
    val canSubmit = if (requireAllAnswers) questions.all(::canLeave)
        else questions.any(::answered) || questions.all { it.allowEmpty }

    val autoSkip by rememberUpdatedState(newValue = { onSkip(responses(skipAll = true)) })
    LaunchedEffect(requestId, questionnaire.isBlocking, enableAutoResolution, snoozed, submitted) {
        remaining = 0
        if (enableAutoResolution && !questionnaire.isBlocking && !snoozed && !submitted) {
            delay(60_000)
            for (seconds in 60 downTo 1) {
                remaining = seconds
                delay(1_000)
            }
            remaining = 0
            snoozed = true
            localSubmitted = true
            autoSkip()
        }
    }

    val resolvedTitle = questionnaire.title.ifBlank { title }
    val resolvedSubtitle = when {
        remaining > 0 -> "${remaining} 秒后自动跳过"
        else -> questionnaire.description
            ?.trim()
            ?.takeIf {
                it.isNotEmpty() &&
                    !it.equals(resolvedTitle.trim(), ignoreCase = true) &&
                    !it.equals(current.prompt.trim(), ignoreCase = true)
            }
    }
    val skipAllLabel = dismissLabel ?: if (questions.size > 1) {
        stringResource(R.string.agent_question_panel_skip_all)
    } else {
        stringResource(R.string.agent_question_panel_skip)
    }

    AgentRequestFrame(
        title = resolvedTitle,
        subtitle = resolvedSubtitle,
        counter = if (questions.size > 1) "${page + 1}/${questions.size}" else null,
        headerTrailing = when {
            onCancel != null -> {
                {
                    DsIconButton(
                        icon = DsRoundedIcons.Close,
                        label = stringResource(R.string.agent_question_panel_dismiss_question),
                        onClick = { onCancel() },
                        enabled = !submitted,
                        iconSize = AgclioDesign.iconSizes.sm
                    )
                }
            }
            questions.size > 1 && page > 0 -> {
                {
                    DsIconButton(
                        icon = DsRoundedIcons.Skip,
                        label = skipAllLabel,
                        onClick = {
                            if (!submitted) {
                                localSubmitted = true
                                onSkip(responses(skipAll = true))
                            }
                        },
                        enabled = !submitted,
                        iconSize = AgclioDesign.iconSizes.sm
                    )
                }
            }
            else -> null
        },
        icon = DsRoundedIcons.Help,
        tone = DsStatusTone.NEUTRAL,
        iconColor = chatContentColors().interaction,
        sourceBadge = sourceBadge,
        modifier = modifier.fillMaxWidth(),
        actions = {
            DsActionPair(
                secondaryLabel = if (page > 0) stringResource(R.string.agent_approval_panel_back) else skipAllLabel,
                primaryLabel = when {
                    !isLast -> if (answered(current)) stringResource(R.string.agent_question_panel_next) else stringResource(R.string.agent_question_panel_skip_question)
                    else -> stringResource(R.string.agent_question_panel_submit)
                },
                onSecondary = {
                    if (page > 0) {
                        snoozed = true
                        page--
                    } else if (!submitted) {
                        localSubmitted = true
                        onSkip(responses(skipAll = true))
                    }
                },
                onPrimary = {
                    snoozed = true
                    if (!isLast) {
                        page++
                    } else if (!submitted) {
                        localSubmitted = true
                        onSubmit(
                            responses(skipAll = false),
                            formatSelectionsSummary(
                                questionnaire,
                                selected,
                                otherOn,
                                otherTexts.mapValues { it.value.text.toString() }
                            )
                        )
                    }
                },
                secondaryEnabled = !submitted,
                primaryEnabled = !submitted && (if (isLast) canSubmit else !requireAllAnswers || canLeave(current)),
                primaryLoading = submitted && isLast
            )
        }
    ) {
        val reducedMotion = AgclioDesign.reducedMotion
        if (questions.size > 1) {
            Row(Modifier.fillMaxWidth().selectableGroup(), verticalAlignment = Alignment.CenterVertically) {
                questions.forEachIndexed { i, q ->
                    val tabLabel = stringResource(R.string.agent_question_panel_tab_label, i + 1)
                    val dotWidth by animateDpAsState(
                        targetValue = if (i == page) 22.dp else 7.dp,
                        animationSpec = AppMotion.Springs.snappy(reducedMotion),
                        label = "question_page_dot_width"
                    )
                    Box(
                        Modifier.heightIn(min = 32.dp)
                            .clip(CircleShape)
                            .selectable(
                                selected = i == page,
                                enabled = !submitted,
                                role = Role.Tab,
                                onClick = { snoozed = true; page = i },
                            )
                            .semantics { contentDescription = tabLabel }
                            .padding(horizontal = 4.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            Modifier.size(width = dotWidth, height = 5.dp)
                                .clip(CircleShape)
                                .background(
                                    when {
                                        i == page -> dsHighContrastFill()
                                        answered(q) -> dsHighContrastFill().copy(alpha = 0.45f)
                                        else -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.15f)
                                    }
                                )
                        )
                    }
                }
            }
        }

        DsMorphingContent(
            targetState = page,
            direction = { from, to -> to.compareTo(from) },
            modifier = Modifier.fillMaxWidth(),
            label = "question_page"
        ) { index ->
            val q = questions[index.coerceIn(0, questions.lastIndex)]
            val questionDescription = q.description
                ?.trim()
                ?.takeIf {
                    it.isNotEmpty() &&
                        !it.equals(q.prompt.trim(), ignoreCase = true) &&
                        !it.equals(resolvedSubtitle, ignoreCase = true)
                }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(vertical = AgclioDesign.spacing.xs)
            ) {
                Text(
                    text = q.prompt,
                    style = AgclioDesign.typography.rowTitle.copy(fontWeight = FontWeight.Medium),
                    color = MaterialTheme.colorScheme.onSurface
                )
                if (questionDescription != null) {
                    Text(
                        text = questionDescription,
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = AgclioDesign.spacing.xs)
                    )
                }
                if (q.isMultiSelect) {
                    Text(
                        text = stringResource(R.string.agent_question_panel_choose_any),
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = AgclioDesign.spacing.xxs)
                    )
                }
                Spacer(Modifier.height(AgclioDesign.spacing.sm))
                val showOtherRow = q.allowCustomAnswer && !q.allowOptionNotes
                val otherLabel = stringResource(R.string.choice_questionnaire_card_other)
                val optionEntries = buildList {
                    q.options.forEach { opt ->
                        val isOn = opt.id in selected[q.id].orEmpty()
                        add(
                            Triple(opt.label, opt.description, isOn) to {
                                snoozed = true
                                val cur = selected[q.id].orEmpty()
                                if (q.isMultiSelect) {
                                    selected[q.id] = if (isOn) cur - opt.id else cur + opt.id
                                } else {
                                    selected[q.id] = if (isOn) emptySet() else setOf(opt.id)
                                    otherOn[q.id] = false
                                }
                            }
                        )
                    }
                    if (showOtherRow) {
                        val isOn = otherOn[q.id] == true
                        add(
                            Triple(otherLabel, null as String?, isOn) to {
                                snoozed = true
                                otherOn[q.id] = !isOn
                                if (!q.isMultiSelect && !isOn) selected[q.id] = emptySet()
                            }
                        )
                    }
                }
                val useTwoColChips = optionEntries.size in 2..6 &&
                    optionEntries.all { (meta, _) -> meta.second.isNullOrBlank() && meta.first.trim().length <= 18 }
                DsSpacedColumn(
                    modifier = if (q.isMultiSelect) Modifier.fillMaxWidth() else Modifier.fillMaxWidth().selectableGroup(),
                    verticalSpacing = AgclioDesign.spacing.sm
                ) {
                    if (useTwoColChips) {
                        optionEntries.chunked(2).forEach { pair ->
                            Row(
                                modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                            ) {
                                pair.forEach { (meta, onOptionClick) ->
                                    QuestionOptionCard(
                                        label = meta.first,
                                        description = meta.second,
                                        selected = meta.third,
                                        multi = q.isMultiSelect,
                                        enabled = !submitted,
                                        modifier = Modifier.weight(1f).fillMaxHeight(),
                                        onClick = onOptionClick
                                    )
                                }
                                if (pair.size == 1) {
                                    Spacer(Modifier.weight(1f))
                                }
                            }
                        }
                    } else {
                        optionEntries.forEach { (meta, onOptionClick) ->
                            QuestionOptionCard(
                                label = meta.first,
                                description = meta.second,
                                selected = meta.third,
                                multi = q.isMultiSelect,
                                enabled = !submitted,
                                onClick = onOptionClick
                            )
                        }
                    }
                    if (q.allowCustomAnswer || q.allowOptionNotes) {
                        DsExpandableContent(expanded = noteEnabled(q)) {
                            Box(Modifier.fillMaxWidth().padding(top = AgclioDesign.spacing.sm)) {
                                if (q.isSecret || q.allowOptionNotes) {
                                    val state = customState(q.id)
                                    DsTextField(
                                        value = state.text.toString(),
                                        onValueChange = { value ->
                                            snoozed = true
                                            state.edit { replace(0, length, value) }
                                        },
                                        placeholder = stringResource(R.string.agent_question_panel_your_answer),
                                        enabled = !submitted,
                                        keyboardOptions = if (q.isSecret) {
                                            KeyboardOptions(keyboardType = KeyboardType.Password)
                                        } else {
                                            KeyboardOptions.Default
                                        },
                                        visualTransformation = if (q.isSecret) {
                                            PasswordVisualTransformation()
                                        } else {
                                            VisualTransformation.None
                                        },
                                        singleLine = q.isSecret,
                                        maxLines = if (q.isSecret) 1 else 4,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                } else {
                                    DsStateTextField(
                                        state = customState(q.id),
                                        placeholder = stringResource(R.string.agent_question_panel_your_answer),
                                        enabled = !submitted,
                                        maxLines = 4,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Modern adaptive choice chip (Plan D): soft inset surface when unselected, high-contrast
 * inverted fill with animated trailing check on selection — zero legacy radio/checkbox chrome.
 */
@Composable
fun QuestionOptionCard(
    label: String,
    description: String?,
    selected: Boolean,
    multi: Boolean,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val reduced = AgclioDesign.reducedMotion
    val chipFill by animateColorAsState(
        targetValue = if (selected) dsHighContrastFill() else colors.surfaceVariant,
        animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, reduced),
        label = "question_chip_fill"
    )
    val highContrastContent = dsOnHighContrastFill()
    val titleColor by animateColorAsState(
        targetValue = if (selected) {
            highContrastContent.copy(alpha = if (enabled) 1f else AgclioDesign.alpha.disabled)
        } else {
            colors.onSurface.copy(alpha = if (enabled) 1f else AgclioDesign.alpha.disabled)
        },
        animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, reduced),
        label = "question_chip_title"
    )
    val subtitleColor by animateColorAsState(
        targetValue = if (selected) {
            highContrastContent.copy(alpha = AgclioDesign.alpha.secondaryText)
        } else {
            colors.onSurfaceVariant
        },
        animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, reduced),
        label = "question_chip_subtitle"
    )
    val interaction = remember { MutableInteractionSource() }
    val chipShape = RoundedCornerShape(AgclioDesign.radii.md)
    val selectionModifier = if (multi) {
        Modifier.toggleable(
            value = selected,
            interactionSource = interaction,
            indication = LocalIndication.current,
            enabled = enabled,
            role = Role.Checkbox,
            onValueChange = { onClick() }
        )
    } else {
        Modifier.selectable(
            selected = selected,
            interactionSource = interaction,
            indication = LocalIndication.current,
            enabled = enabled,
            role = Role.RadioButton,
            onClick = onClick
        )
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(chipShape)
            .background(chipFill)
            .then(selectionModifier)
            .heightIn(min = 44.dp)
            .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.sm),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xxs)
        ) {
            Text(
                text = label,
                style = AgclioDesign.typography.rowTitle.copy(
                    fontSize = 14.sp,
                    lineHeight = 20.sp,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium
                ),
                color = titleColor,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            description?.takeIf { it.isNotBlank() }?.let {
                Text(
                    text = it,
                    style = AgclioDesign.typography.rowSubtitle,
                    color = subtitleColor,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        AnimatedVisibility(
            visible = selected,
            enter = AppMotion.Transitions.selectionEnter(reduced) +
                expandHorizontally(AppMotion.Springs.disclosureSize(reduced), expandFrom = Alignment.End),
            exit = AppMotion.Transitions.selectionExit(reduced) +
                shrinkHorizontally(AppMotion.Springs.disclosureSize(reduced), shrinkTowards = Alignment.End)
        ) {
            Icon(
                imageVector = DsRoundedIcons.Check,
                contentDescription = null,
                tint = titleColor,
                modifier = Modifier
                    .padding(start = AgclioDesign.spacing.sm)
                    .size(AgclioDesign.iconSizes.sm)
            )
        }
    }
}
