package ai.antigem.ui.agents

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.theme.AppColors
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.remote.dto.AskQuestionOptionDto
import ai.antigem.data.remote.dto.AskQuestionResponseItemDto
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChoiceQuestion
import ai.antigem.domain.model.ToolCall
import ai.antigem.domain.model.ToolType
import ai.antigem.domain.model.ChatMessage
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.components.AgentRequestFrame
import ai.antigem.ui.components.formatSelectionsSummary
import ai.antigem.ui.components.label
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsCheckbox
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsRadioButton
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.dsHighContrastFill
import ai.antigem.ui.designsystem.dsSoftSelectedFill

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
    modifier: Modifier = Modifier
) {
    val questionnaire = question.toolCall.questionnaire ?: return
    val questions = questionnaire.questions
    if (questions.isEmpty()) return
    val accent = AppColors.primary

    // state survives recomposition but resets for the next question set
    val selected = remember(question.toolCall.id) { mutableStateMapOf<String, Set<String>>() }
    val otherOn = remember(question.toolCall.id) { mutableStateMapOf<String, Boolean>() }
    val otherTexts = remember(question.toolCall.id) { mutableStateMapOf<String, String>() }
    var page by remember(question.toolCall.id) { mutableIntStateOf(0) }
    var submitted by remember(question.toolCall.id) { mutableStateOf(false) }
    val current = questions[page.coerceIn(0, questions.lastIndex)]

    fun answered(q: ChoiceQuestion) = selected[q.id].orEmpty().isNotEmpty() || (otherOn[q.id] == true && otherTexts[q.id].orEmpty().isNotBlank())

    fun responses(skipAll: Boolean) = questions.map { q ->
        val options = q.options.map { AskQuestionOptionDto(id = it.id, text = it.label) }
        val picked = selected[q.id].orEmpty()
        val write = otherTexts[q.id].orEmpty().trim().takeIf { otherOn[q.id] == true && it.isNotBlank() }
        if (skipAll || (picked.isEmpty() && write == null)) {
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
    val canSubmit = questions.any { answered(it) }

    AgentRequestFrame(
        title = stringResource(
            R.string.agent_question_panel_has,
            (question.agent.label()).toString(),
            if (questions.size > 1) stringResource(R.string.main_ui_question_count, questions.size) else stringResource(R.string.main_ui_single_question)
        ),
        counter = if (questions.size > 1) stringResource(R.string.agent_question_panel_of, (page + 1).toString(), questions.size.toString()) else null,
        icon = Icons.AutoMirrored.Outlined.HelpOutline,
        tone = DsStatusTone.NEUTRAL,
        modifier = modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
        actions = {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                DsButton(
                    text = if (questions.size > 1) stringResource(R.string.agent_question_panel_skip_all) else stringResource(R.string.agent_question_panel_skip),
                    onClick = {
                        if (!submitted) {
                            submitted = true
                            onSkip(responses(skipAll = true))
                        }
                    },
                    kind = DsButtonKind.TEXT,
                    enabled = !submitted
                )
                Spacer(Modifier.weight(1f))
                if (page > 0) {
                    DsButton(
                        text = stringResource(R.string.agent_approval_panel_back),
                        onClick = { page-- },
                        kind = DsButtonKind.SECONDARY,
                        enabled = !submitted
                    )
                    Spacer(Modifier.width(AntiGemDesign.spacing.xs))
                }
                DsButton(
                    text = when {
                        !isLast -> if (answered(current)) stringResource(R.string.agent_question_panel_next) else stringResource(R.string.agent_question_panel_skip_question)
                        else -> stringResource(R.string.agent_question_panel_submit)
                    },
                    kind = DsButtonKind.PRIMARY,
                    enabled = !submitted && (!isLast || canSubmit),
                    loading = submitted && isLast,
                    onClick = {
                        if (!isLast) {
                            page++
                        } else if (!submitted) {
                            submitted = true
                            onSubmit(
                                responses(skipAll = false),
                                formatSelectionsSummary(
                                    questionnaire,
                                    selected,
                                    otherOn,
                                    otherTexts.toMap()
                                )
                            )
                        }
                    }
                )
            }
        }
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (questions.size > 1) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    questions.forEachIndexed { i, q ->
                        Box(
                            Modifier
                                .padding(end = 4.dp)
                                .size(width = if (i == page) 16.dp else 6.dp, height = 6.dp)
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
            } else {
                Spacer(Modifier.weight(1f))
            }
            DsIconButton(
                icon = DsRoundedIcons.Close,
                label = stringResource(R.string.agent_question_panel_dismiss_question),
                onClick = onCancel,
                enabled = !submitted
            )
        }

        AnimatedContent(
            targetState = page,
            transitionSpec = {
                val forward = targetState > initialState
                (slideInHorizontally { if (forward) it / 3 else -it / 3 } + fadeIn()) togetherWith
                    (slideOutHorizontally { if (forward) -it / 3 else it / 3 } + fadeOut())
            },
            label = "question_page"
        ) { index ->
            val q = questions[index.coerceIn(0, questions.lastIndex)]
            Column(Modifier.heightIn(max = 340.dp).verticalScroll(rememberScrollState())) {
                q.description?.takeIf { it.isNotBlank() }?.let { d ->
                    if (d.length <= 28) {
                        Text(
                            d.uppercase(),
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.8.sp,
                            color = accent,
                            modifier = Modifier.padding(bottom = 4.dp)
                        )
                    }
                }
                Text(q.prompt, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, lineHeight = 20.sp)
                q.description?.takeIf { it.length > 28 }?.let {
                    Text(it, fontSize = 12.5.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f), modifier = Modifier.padding(top = 2.dp))
                }
                Text(
                    if (q.isMultiSelect) stringResource(R.string.agent_question_panel_choose_any) else stringResource(R.string.agent_question_panel_choose_one),
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f),
                    modifier = Modifier.padding(top = 4.dp, bottom = 8.dp)
                )
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    q.options.forEach { opt ->
                        val isOn = opt.id in selected[q.id].orEmpty()
                        OptionCard(opt.label, opt.description, isOn, q.isMultiSelect, enabled = !submitted) {
                            val cur = selected[q.id].orEmpty()
                            if (q.isMultiSelect) {
                                selected[q.id] = if (isOn) cur - opt.id else cur + opt.id
                            } else {
                                selected[q.id] = if (isOn) emptySet() else setOf(opt.id)
                                otherOn[q.id] = false
                            }
                        }
                    }
                    if (q.allowCustomAnswer) {
                        val isOn = otherOn[q.id] == true
                        OptionCard("其他…", null, isOn, q.isMultiSelect, enabled = !submitted) {
                            otherOn[q.id] = !isOn
                            if (!q.isMultiSelect && !isOn) selected[q.id] = emptySet()
                        }
                        AnimatedVisibility(isOn, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
                            DsTextField(
                                value = otherTexts[q.id].orEmpty(),
                                onValueChange = { otherTexts[q.id] = it },
                                placeholder = stringResource(R.string.agent_question_panel_your_answer),
                                enabled = !submitted,
                                singleLine = false,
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
private fun OptionCard(label: String, description: String?, selected: Boolean, multi: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    val shape = RoundedCornerShape(14.dp)
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = shape,
        color = if (selected) dsSoftSelectedFill() else Color.Transparent,
        border = BorderStroke(
            if (selected) 1.dp else AntiGemDesign.borders.hairline,
            if (selected) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.22f)
            else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(Modifier.padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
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
