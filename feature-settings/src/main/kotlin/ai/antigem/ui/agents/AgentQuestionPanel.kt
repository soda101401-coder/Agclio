package ai.antigem.ui.agents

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
import androidx.compose.foundation.border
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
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
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.components.accent
import ai.antigem.ui.components.formatSelectionsSummary
import ai.antigem.ui.components.label
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.designsystem.DsPrimaryPillButton
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsHighContrastFill
import ai.antigem.ui.designsystem.dsOnHighContrastFill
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
    val accent = question.agent.accent()

    // state survives recomposition but resets for the next question set
    val selected = remember(question.toolCall.id) { mutableStateMapOf<String, Set<String>>() }
    val otherOn = remember(question.toolCall.id) { mutableStateMapOf<String, Boolean>() }
    // TextFieldState per question ID preserves IME composing text, cursor, and selection across streaming recompositions
    val otherStates = remember(question.toolCall.id) { mutableMapOf<String, androidx.compose.foundation.text.input.TextFieldState>() }
    fun otherStateFor(qid: String): androidx.compose.foundation.text.input.TextFieldState =
        otherStates.getOrPut(qid) { androidx.compose.foundation.text.input.TextFieldState() }
    var page by remember(question.toolCall.id) { mutableIntStateOf(0) }
    val current = questions[page.coerceIn(0, questions.lastIndex)]

    fun answered(q: ChoiceQuestion) = selected[q.id].orEmpty().isNotEmpty() || (otherOn[q.id] == true && otherStateFor(q.id).text.isNotBlank())

    fun responses(skipAll: Boolean) = questions.map { q ->
        val options = q.options.map { AskQuestionOptionDto(id = it.id, text = it.label) }
        val picked = selected[q.id].orEmpty()
        val write = otherStateFor(q.id).text.toString().trim().takeIf { otherOn[q.id] == true && it.isNotBlank() }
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

    val isDark = isAppInDarkTheme()
    Surface(
        modifier = modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
        shape = RoundedCornerShape(AntiGemDesign.radii.cardGroup),
        color = dsGroupedCardColor(),
        border = BorderStroke(
            AntiGemDesign.borders.hairline,
            MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (isDark) 0.65f else 0.45f)
        ),
        shadowElevation = if (isDark) 0.dp else 4.dp
    ) {
        Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 12.dp)) {
            // header
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(34.dp).clip(RoundedCornerShape(10.dp)).background(accent.copy(alpha = 0.14f)),
                    contentAlignment = Alignment.Center
                ) { Icon(Icons.AutoMirrored.Outlined.HelpOutline, null, tint = accent, modifier = Modifier.size(19.dp)) }
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.agent_question_panel_has, (question.agent.label()).toString(), if (questions.size > 1) stringResource(R.string.main_ui_question_count, questions.size) else stringResource(R.string.main_ui_single_question)), fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold)
                    if (questions.size > 1) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 3.dp)) {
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
                            Spacer(Modifier.width(4.dp))
                            Text(stringResource(R.string.agent_question_panel_of, (page + 1).toString(), questions.size.toString()), fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                DsCircleIconButton(
                    icon = Icons.Outlined.Close,
                    contentDescription = stringResource(R.string.agent_question_panel_dismiss_question),
                    onClick = onCancel,
                    size = 32.dp,
                    iconSize = 16.dp
                )
            }

            Spacer(Modifier.height(10.dp))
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
                            OptionCard(opt.label, opt.description, isOn, q.isMultiSelect, accent) {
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
                            OptionCard("其他…", null, isOn, q.isMultiSelect, accent) {
                                otherOn[q.id] = !isOn
                                if (!q.isMultiSelect && !isOn) selected[q.id] = emptySet()
                            }
                            AnimatedVisibility(isOn, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
                                OutlinedTextField(
                                    state = otherStateFor(q.id),
                                    placeholder = { Text(stringResource(R.string.agent_question_panel_your_answer), fontSize = 13.sp) },
                                    shape = RoundedCornerShape(12.dp),
                                    textStyle = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.fillMaxWidth(),
                                    lineLimits = androidx.compose.foundation.text.input.TextFieldLineLimits.MultiLine(maxHeightInLines = 4)
                                )
                            }
                        }
                    }
                }
            }

            // footer
            Spacer(Modifier.height(8.dp))
            val isLast = page >= questions.lastIndex
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { onSkip(responses(skipAll = true)) }, contentPadding = PaddingValues(horizontal = 8.dp)) {
                    Text(if (questions.size > 1) stringResource(R.string.agent_question_panel_skip_all) else stringResource(R.string.agent_question_panel_skip), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
                }
                Spacer(Modifier.weight(1f))
                if (page > 0) {
                    TextButton(onClick = { page-- }) { Text(stringResource(R.string.agent_approval_panel_back), fontSize = 13.sp) }
                    Spacer(Modifier.width(4.dp))
                }
                val canSubmit = questions.any { answered(it) }
                DsPrimaryPillButton(
                    text = when {
                        !isLast -> if (answered(current)) stringResource(R.string.agent_question_panel_next) else stringResource(R.string.agent_question_panel_skip_question)
                        else -> stringResource(R.string.agent_question_panel_submit)
                    },
                    enabled = !isLast || canSubmit,
                    onClick = {
                        if (!isLast) {
                            page++
                        } else {
                            onSubmit(
                                responses(skipAll = false),
                                formatSelectionsSummary(
                                    questionnaire,
                                    selected,
                                    otherOn,
                                    otherStates.mapValues { it.value.text.toString() }
                                )
                            )
                        }
                    }
                )
            }
        }
    }
}

@Composable
private fun OptionCard(label: String, description: String?, selected: Boolean, multi: Boolean, accent: Color, onClick: () -> Unit) {
    val shape = RoundedCornerShape(14.dp)
    Surface(
        onClick = onClick,
        shape = shape,
        color = if (selected) dsSoftSelectedFill() else Color.Transparent,
        border = BorderStroke(
            if (selected) 1.dp else AntiGemDesign.borders.hairline,
            if (selected) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.22f)
            else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(Modifier.padding(horizontal = 13.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
            // radio / checkbox
            val indicatorShape = if (multi) RoundedCornerShape(5.dp) else CircleShape
            Box(
                Modifier
                    .size(18.dp)
                    .clip(indicatorShape)
                    .background(if (selected) dsHighContrastFill() else Color.Transparent)
                    .border(1.5.dp, if (selected) dsHighContrastFill() else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.28f), indicatorShape),
                contentAlignment = Alignment.Center
            ) {
                if (selected) {
                    if (multi) Icon(Icons.Filled.Check, null, tint = dsOnHighContrastFill(), modifier = Modifier.size(13.dp))
                    else Box(Modifier.size(7.dp).clip(CircleShape).background(dsOnHighContrastFill()))
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(label, fontSize = 14.sp, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium)
                description?.takeIf { it.isNotBlank() }?.let {
                    Text(it, fontSize = 12.sp, lineHeight = 16.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}
