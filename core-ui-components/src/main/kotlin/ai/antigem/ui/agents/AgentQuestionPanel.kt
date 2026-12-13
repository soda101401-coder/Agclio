package ai.antigem.ui.agents

import ai.antigem.theme.chatContentColors

import ai.antigem.ui.designsystem.DsExpandableContent


import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.remote.dto.AskQuestionOptionDto
import ai.antigem.data.remote.dto.AskQuestionResponseItemDto
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChoiceQuestion
import ai.antigem.domain.model.ChoiceQuestionnaire
import ai.antigem.domain.model.ToolCall
import ai.antigem.domain.model.ToolType
import ai.antigem.domain.model.ChatMessage
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.AgentRequestFrame
import ai.antigem.ui.components.formatSelectionsSummary
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsCheckbox
import ai.antigem.ui.designsystem.DsChoiceSurface
import ai.antigem.ui.designsystem.DsChoiceSurfaceKind
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsRadioButton
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.dsHighContrastFill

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
 * Question panel docked above the input: one question per page with option cards (single or multi select),
 * an "Other" answer, and skip / back / next / submit. Answers use the same format as the in-chat card.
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
        onSubmit = onSubmit, onSkip = onSkip, onCancel = onCancel,
        modifier = modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
        submissionPending = submissionPending,
        enableAutoResolution = true,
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
) {
    val questions = questionnaire.questions
    if (questions.isEmpty()) return

    // state survives recomposition but resets for the next question set
    val selected = remember(requestId, questionnaire) { mutableStateMapOf<String, Set<String>>() }
    val otherOn = remember(requestId, questionnaire) { mutableStateMapOf<String, Boolean>() }
    val otherTexts = remember(requestId, questionnaire) { mutableMapOf<String, androidx.compose.foundation.text.input.TextFieldState>() }
    fun customState(qid: String) = otherTexts.getOrPut(qid) { androidx.compose.foundation.text.input.TextFieldState() }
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

    val autoSkip by androidx.compose.runtime.rememberUpdatedState(newValue = { onSkip(responses(skipAll = true)) })
    androidx.compose.runtime.LaunchedEffect(requestId, questionnaire.isBlocking, enableAutoResolution, snoozed, submitted) {
        remaining = 0
        if (enableAutoResolution && !questionnaire.isBlocking && !snoozed && !submitted) {
            kotlinx.coroutines.delay(60_000)
            for (seconds in 60 downTo 1) {
                remaining = seconds
                kotlinx.coroutines.delay(1_000)
            }
            remaining = 0
            snoozed = true
            localSubmitted = true
            autoSkip()
        }
    }
    AgentRequestFrame(
        title = questionnaire.title.ifBlank { title },
        subtitle = if (remaining > 0) "${remaining} 秒后自动跳过" else questionnaire.description?.takeIf { it.isNotBlank() },
        counter = if (questions.size > 1) "${page + 1}/${questions.size}" else null,
        headerTrailing = if (onCancel != null) {
            {
                DsIconButton(icon = DsRoundedIcons.Close,
                    label = stringResource(R.string.agent_question_panel_dismiss_question),
                    onClick = { onCancel() }, enabled = !submitted)
            }
        } else null,
        icon = DsRoundedIcons.Help,
        tone = DsStatusTone.NEUTRAL,
        iconColor = chatContentColors().interaction,
        modifier = modifier.fillMaxWidth(),
        actions = {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                DsButton(
                    text = dismissLabel ?: if (questions.size > 1) stringResource(R.string.agent_question_panel_skip_all) else stringResource(R.string.agent_question_panel_skip),
                    onClick = {
                        if (!submitted) {
                            localSubmitted = true
                            onSkip(responses(skipAll = true))
                        }
                    },
                    kind = DsButtonKind.TEXT,
                    enabled = !submitted,
                    size = ai.antigem.ui.designsystem.DsButtonSize.STANDARD
                )
                Spacer(Modifier.weight(1f))
                if (page > 0) {
                    DsButton(
                        text = stringResource(R.string.agent_approval_panel_back),
                        onClick = { snoozed = true; page-- },
                        kind = DsButtonKind.SECONDARY,
                        enabled = !submitted
                    )
                    Spacer(Modifier.width(AgclioDesign.spacing.xs))
                }
                DsButton(
                    text = when {
                        !isLast -> if (answered(current)) stringResource(R.string.agent_question_panel_next) else stringResource(R.string.agent_question_panel_skip_question)
                        else -> stringResource(R.string.agent_question_panel_submit)
                    },
                    kind = DsButtonKind.PRIMARY,
                    enabled = !submitted && (if (isLast) canSubmit else !requireAllAnswers || canLeave(current)),
                    loading = submitted && isLast,
                    onClick = {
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
                    }
                )
            }
        }
    ) {
        val reducedMotion = AgclioDesign.reducedMotion
        if (questions.size > 1) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                questions.forEachIndexed { i, q ->
                    val dotWidth by animateDpAsState(
                        targetValue = if (i == page) 22.dp else 7.dp,
                        animationSpec = if (reducedMotion) snap() else spring(
                            dampingRatio = Spring.DampingRatioNoBouncy,
                            stiffness = 500f
                        ),
                        label = "question_page_dot_width"
                    )
                    Box(
                        Modifier.heightIn(min = 32.dp)
                            .clip(CircleShape)
                            .clickable(enabled = !submitted, onClick = { snoozed = true; page = i })
                            .padding(horizontal = 4.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Box(Modifier.size(width = dotWidth, height = 5.dp)
                            .clip(CircleShape)
                            .background(when {
                                i == page -> dsHighContrastFill()
                                answered(q) -> dsHighContrastFill().copy(alpha = 0.45f)
                                else -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.15f)
                            }))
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
            Column(Modifier.heightIn(max = 340.dp).verticalScroll(rememberScrollState())) {
                Text(q.prompt, style = AgclioDesign.typography.sectionTitle,
                    color = MaterialTheme.colorScheme.onSurface)
                q.description?.takeIf { it.isNotBlank() }?.let {
                    Text(it, style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = AgclioDesign.spacing.xxs))
                }
                if (q.isMultiSelect) Text(
                    stringResource(R.string.agent_question_panel_choose_any),
                    style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(AgclioDesign.spacing.sm))
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    q.options.forEach { opt ->
                        val isOn = opt.id in selected[q.id].orEmpty()
                        QuestionOptionCard(opt.label, opt.description, isOn, q.isMultiSelect, enabled = !submitted) {
                            snoozed = true
                            val cur = selected[q.id].orEmpty()
                            if (q.isMultiSelect) {
                                selected[q.id] = if (isOn) cur - opt.id else cur + opt.id
                            } else {
                                selected[q.id] = if (isOn) emptySet() else setOf(opt.id)
                                otherOn[q.id] = false
                            }
                        }
                    }
                    if (q.allowCustomAnswer && !q.allowOptionNotes) {
                        val isOn = otherOn[q.id] == true
                        QuestionOptionCard(stringResource(R.string.choice_questionnaire_card_other), null, isOn, q.isMultiSelect, enabled = !submitted) {
                            snoozed = true
                            otherOn[q.id] = !isOn
                            if (!q.isMultiSelect && !isOn) selected[q.id] = emptySet()
                        }
                    }
                    if (q.allowCustomAnswer || q.allowOptionNotes) {
                        DsExpandableContent(expanded = noteEnabled(q)) {
                            if (q.isSecret || q.allowOptionNotes) {
                                val state = customState(q.id)
                                ai.antigem.ui.designsystem.DsTextField(
                                    value = state.text.toString(),
                                    onValueChange = { value ->
                                        snoozed = true
                                        state.edit { replace(0, length, value) }
                                    },
                                    placeholder = stringResource(R.string.agent_question_panel_your_answer),
                                    enabled = !submitted,
                                    keyboardOptions = if (q.isSecret) androidx.compose.foundation.text.KeyboardOptions(
                                        keyboardType = androidx.compose.ui.text.input.KeyboardType.Password
                                    ) else androidx.compose.foundation.text.KeyboardOptions.Default,
                                    visualTransformation = if (q.isSecret) androidx.compose.ui.text.input.PasswordVisualTransformation()
                                        else androidx.compose.ui.text.input.VisualTransformation.None,
                                    singleLine = q.isSecret,
                                    maxLines = if (q.isSecret) 1 else 4,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            } else ai.antigem.ui.designsystem.DsStateTextField(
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

@Composable
fun QuestionOptionCard(label: String, description: String?, selected: Boolean, multi: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    DsChoiceSurface(
        selected = selected,
        onClick = onClick,
        enabled = enabled,
        kind = DsChoiceSurfaceKind.QUESTION
    ) {
        Row(Modifier.heightIn(min = AgclioDesign.sizes.touchTarget).padding(horizontal = AgclioDesign.spacing.sm, vertical = AgclioDesign.spacing.xs), verticalAlignment = Alignment.CenterVertically) {
            if (multi) {
                DsCheckbox(checked = selected, onCheckedChange = null, enabled = enabled)
            } else {
                DsRadioButton(selected = selected, onClick = null, enabled = enabled)
            }
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(label, fontSize = 14.sp, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium)
                description?.takeIf { it.isNotBlank() }?.let {
                    Text(it, fontSize = 12.sp, lineHeight = 16.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}
