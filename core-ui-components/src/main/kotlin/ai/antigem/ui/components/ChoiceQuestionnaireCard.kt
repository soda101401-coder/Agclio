package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.data.remote.dto.AskQuestionResponseItemDto
import ai.antigem.domain.model.ChatDisplayMode
import ai.antigem.domain.model.ChoiceQuestionnaire
import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.ToolCall
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.chatContentColors
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsRoundedIcons
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/** Only the question actually hosted by the composer is represented by an inline status row. */
val LocalDockedQuestionId = staticCompositionLocalOf<String?> { null }
val LocalQuestionInteractionEnabled = staticCompositionLocalOf { true }

@Composable
fun ChoiceQuestionnaireCard(
    toolCall: ToolCall,
    onSubmit: (responses: List<AskQuestionResponseItemDto>, summary: String) -> Unit,
    onSkip: (responses: List<AskQuestionResponseItemDto>) -> Unit,
    onCancel: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val questionnaire = toolCall.questionnaire
    val state = ExecutionState.fromLegacyStatus(toolCall.status)
    if (state == ExecutionState.SUCCESS) {
        val pairs = remember(toolCall.output, questionnaire) { parseAnswerSummary(toolCall.output, questionnaire) }
        val detailed = LocalChatDisplayMode.current == ChatDisplayMode.DETAILED
        var expanded by remember(toolCall.id, detailed) { mutableStateOf(detailed) }
        val count = questionnaire?.questions?.size?.takeIf { it > 0 } ?: pairs.size
        AgentExecutionGroup(
            title = stringResource(R.string.choice_questionnaire_card_preferences_submitted),
            expanded = expanded,
            onToggle = { expanded = !expanded },
            modifier = modifier.fillMaxWidth(),
            compact = true,
            summary = stringResource(R.string.choice_questionnaire_card_count, count),
            headerContentColor = chatContentColors().interaction,
            leading = {
                Icon(
                    imageVector = DsRoundedIcons.Success,
                    contentDescription = null,
                    tint = chatContentColors().success,
                    modifier = Modifier.size(AgclioDesign.sizes.agentExecutionIcon)
                )
            }
        ) {
            pairs.forEachIndexed { index, item ->
                if (index > 0) {
                    DsHairlineDivider()
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = AgclioDesign.spacing.xs),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xxs)
                ) {
                    SelectionContainer {
                        Text(
                            text = item.question,
                            style = AgclioDesign.typography.rowTitle.copy(
                                fontSize = 14.sp,
                                lineHeight = 20.sp,
                                fontWeight = FontWeight.Medium
                            ),
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                        verticalAlignment = Alignment.Top
                    ) {
                        Text(
                            text = stringResource(R.string.choice_questionnaire_card_a),
                            style = AgclioDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        SelectionContainer(modifier = Modifier.weight(1f)) {
                            Text(
                                text = item.answer,
                                style = AgclioDesign.typography.rowSubtitle,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
        return
    }
    if (questionnaire == null || questionnaire.questions.isEmpty()) {
        AgentExecutionSurface(active = state.isActive, modifier = modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(AgclioDesign.spacing.md),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
            ) {
                Text(
                    text = stringResource(R.string.choice_questionnaire_card_questionnaire),
                    style = AgclioDesign.typography.rowTitle.copy(
                        fontSize = 14.sp,
                        lineHeight = 20.sp,
                        fontWeight = FontWeight.Medium
                    ),
                    color = MaterialTheme.colorScheme.onSurface
                )
                toolCall.command.takeIf { it.isNotBlank() }?.let { command ->
                    Text(
                        text = command,
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
        return
    }
    if (LocalDockedQuestionId.current == toolCall.id || !LocalQuestionInteractionEnabled.current || state.isTerminal || state == ExecutionState.RUNNING) {
        QuestionPanelStatusRow(toolCall, questionnaire, modifier)
        return
    }
    ai.antigem.ui.agents.QuestionnaireRequestPanel(
        requestId = toolCall.id,
        questionnaire = questionnaire,
        title = questionnaire.title.ifBlank { stringResource(R.string.choice_questionnaire_card_questionnaire) },
        onSubmit = onSubmit,
        onSkip = onSkip,
        onCancel = onCancel,
        modifier = modifier.fillMaxWidth()
    )
}

fun formatSelectionsSummary(
    questionnaire: ChoiceQuestionnaire,
    selectedOptions: Map<String, Set<String>>,
    otherSelected: Map<String, Boolean>,
    customAnswers: Map<String, String>
): String {
    val builder = StringBuilder()
    builder.append("[User Clarification & Preferences]:\n")

    questionnaire.questions.forEach { q ->
        val selectedIds = selectedOptions[q.id] ?: emptySet()
        val selectedOpts = q.options.filter { selectedIds.contains(it.id) || selectedIds.contains(it.label) }
        val optLabels = selectedOpts.map { it.label }.toMutableList()

        if (otherSelected[q.id] == true || (q.allowOptionNotes &&
                (q.allowCustomAnswer || q.options.isEmpty() || selectedIds.isNotEmpty()))) {
            val customText = customAnswers[q.id]?.trim()
            if (!customText.isNullOrBlank()) {
                optLabels.add(if (q.isSecret) "Other: ••••••" else "Other: \"$customText\"")
            } else if (!q.allowOptionNotes) {
                optLabels.add("Other")
            }
        }

        if (optLabels.isNotEmpty()) {
            builder.append("• ${q.prompt}: ${optLabels.joinToString(", ")}\n")
        }
    }

    return builder.toString().trim()
}

private data class QuestionAnswerSummary(
    val question: String,
    val answer: String
)

/** Claude Code's and OpenCode's answer text: `User has answered your questions: "Q1"="A1", "Q2"="A2". You can now…` */
private val QA_PAIR = Regex(""""((?:[^"\\]|\\.)*)"="((?:[^"\\]|\\.)*)"""")

private fun parseAnswerSummary(output: String, questionnaire: ChoiceQuestionnaire?): List<QuestionAnswerSummary> {
    if (output.isBlank() && questionnaire == null) return emptyList()

    // 0. the one-line "Q"="A" form: each question gets its own answer (not the whole line, questions and all)
    val qaPairs = QA_PAIR.findAll(output).map { m ->
        fun unq(s: String) = s.replace(Regex("""\\(.)"""), "$1").trim()
        QuestionAnswerSummary(unq(m.groupValues[1]), unq(m.groupValues[2]))
    }.toList()
    if (qaPairs.isNotEmpty()) {
        fun norm(s: String) = s.lowercase().replace(Regex("\\s+"), " ").trim()
        val out = mutableListOf<QuestionAnswerSummary>()
        val known = questionnaire?.questions.orEmpty()
        for (q in known) {
            val hit = qaPairs.firstOrNull { norm(it.question) == norm(q.prompt) }
            out += QuestionAnswerSummary(q.prompt.trim(), hit?.answer?.ifBlank { "已选择" } ?: "已跳过")
        }
        // answers to questions the card does not know (an edited question) are still shown
        for (p in qaPairs) if (known.none { norm(it.prompt) == norm(p.question) }) out += p
        return out
    }

    val results = mutableListOf<QuestionAnswerSummary>()
    val cleanOutput = output
        .replace("[User Clarification & Preferences]:", "")
        .trim()

    // 1. If questionnaire is known, match answers for each question
    if (questionnaire != null && questionnaire.questions.isNotEmpty()) {
        val lines = cleanOutput.lines().map { it.trim().removePrefix("•").trim() }.filter { it.isNotBlank() }

        for (q in questionnaire.questions) {
            val promptClean = q.prompt.trim()
            val matchingLine = lines.find { line ->
                line.startsWith(promptClean, ignoreCase = true) || line.contains(promptClean, ignoreCase = true)
            }
            if (matchingLine != null) {
                val ansPart = matchingLine.substringAfter(":").trim()
                results.add(QuestionAnswerSummary(promptClean, ansPart.ifEmpty { "已选择" }))
            } else {
                val idx = cleanOutput.indexOf(promptClean, ignoreCase = true)
                if (idx >= 0) {
                    val after = cleanOutput.substring(idx + promptClean.length).trimStart()
                    val afterColon = if (after.startsWith(":")) after.substring(1).trimStart() else after
                    val ans = afterColon.lines().firstOrNull()?.trim() ?: ""
                    results.add(QuestionAnswerSummary(promptClean, ans.ifEmpty { "已选择" }))
                }
            }
        }
    }

    // 2. If nothing matched or no questionnaire, parse by lines containing ':' or '•'
    if (results.isEmpty()) {
        val lines = cleanOutput.lines().map { it.trim().removePrefix("•").trim() }.filter { it.isNotBlank() }
        for (line in lines) {
            if (line.contains(":")) {
                val q = line.substringBefore(":").trim()
                val a = line.substringAfter(":").trim()
                if (q.isNotBlank() && a.isNotBlank()) {
                    results.add(QuestionAnswerSummary(q, a))
                }
            }
        }
    }

    // 3. Fallback: single entry
    if (results.isEmpty()) {
        results.add(
            QuestionAnswerSummary(
                question = questionnaire?.questions?.firstOrNull()?.prompt ?: questionnaire?.title ?: "偏好设置",
                answer = output.ifBlank { "已提交回答" }
            )
        )
    }

    return results
}

/** Compact in-chat state of a question answered through the docked panel. */
@Composable
private fun QuestionPanelStatusRow(toolCall: ToolCall, questionnaire: ChoiceQuestionnaire, modifier: Modifier) {
    val state = ExecutionState.fromLegacyStatus(toolCall.status)
    val waiting = state == ExecutionState.WAITING_INPUT || state == ExecutionState.QUEUED
    val colors = chatContentColors()
    val statusColor = colors.executionActionColor(state, colors.interaction, agentThinkingForeground())
    val title = when {
        waiting -> stringResource(R.string.choice_questionnaire_card_waiting)
        state == ExecutionState.RUNNING -> stringResource(R.string.choice_questionnaire_card_sent)
        state.isTerminal -> executionStateLabel(state)
        else -> stringResource(R.string.choice_questionnaire_card_closed)
    }
    AgentExecutionSurface(active = waiting, modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = AgclioDesign.sizes.agentExecutionCompactRow)
                .padding(horizontal = AgclioDesign.spacing.sm, vertical = AgclioDesign.spacing.xs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
        ) {
            Icon(
                imageVector = when {
                    state == ExecutionState.RUNNING -> DsRoundedIcons.Success
                    state.isTerminal -> executionStateIcon(state) ?: DsRoundedIcons.Help
                    else -> DsRoundedIcons.Help
                },
                contentDescription = null,
                tint = statusColor,
                modifier = Modifier.size(AgclioDesign.sizes.agentExecutionIcon)
            )
            Text(
                text = title,
                style = AgclioDesign.typography.rowSubtitle,
                color = statusColor,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = stringResource(R.string.choice_questionnaire_card_count, questionnaire.questions.size),
                style = AgclioDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
