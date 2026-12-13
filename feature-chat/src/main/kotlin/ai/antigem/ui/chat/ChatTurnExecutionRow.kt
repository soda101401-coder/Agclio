package ai.antigem.ui.chat

import ai.antigem.data.agent.AgentControlCategory
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ChatMessage
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.chatContentColors
import ai.antigem.ui.components.AgentControlText
import ai.antigem.ui.components.ModelBrandLogo
import ai.antigem.ui.components.formatDuration
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsRollingText
import ai.antigem.ui.designsystem.DsRoundedIcons
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** Read controls once for the active turn only. Never project today's chooser onto a transcript. */
private data class RunningModel(val id: String, val effort: String?)

@Composable
private fun rememberRunningModel(
    header: ChatFeedItem.TurnHeader?,
    run: AgentRunSnapshot?,
    state: ChatTimelineUiState,
    viewModel: ChatViewModel,
): RunningModel? {
    if (header == null || run?.isActive != true) return null
    val context = LocalContext.current
    return remember(header.conversationId, header.promptId, context) {
        val controls = viewModel.activeControls.value?.takeIf { it.conversationId == header.conversationId }
        val reasoning = controls?.options?.firstOrNull { it.semantic == AgentControlCategory.REASONING }
        if (controls != null && controls.modelId.isNotBlank()) {
            val effort = reasoning?.let { option ->
                AgentControlText.localize(context, option).choices.firstOrNull {
                    it.id == option.selectedId && !it.id.equals("persistent", true)
                }?.label
            }
            RunningModel(controls.modelId, effort)
        } else if (state.isCodexChat && viewModel.currentConversation.value?.id == header.conversationId) {
            val backend = viewModel.codexBackend
            val level = backend.effort.value.takeIf {
                it.isNotBlank() && it in backend.efforts.value && !it.equals("persistent", true)
            }
            RunningModel(backend.selectedModelId.value, level?.let { ai.antigem.ui.claude.effortLabel(context, it) })
        } else null
    }
}

/** One tappable text line; the answer, approvals and file actions stay in their original renderers. */
@Composable
internal fun ChatTurnExecutionRow(
    header: ChatFeedItem.TurnHeader?,
    group: ChatFeedItem.CompletedTools?,
    prompt: ChatMessage?,
    viewModel: ChatViewModel,
    state: ChatTimelineUiState,
    callbacks: ChatTimelineCallbacks,
    renderRecord: @Composable (ChatFeedItem, ExecutionDetailTab?) -> Unit,
) {
    val current = header != null && header.promptId == prompt?.id &&
        header.conversationId == state.currentConv?.id && !state.isReadOnlyChat
    val run = if (current) header?.matchingRun(prompt, state.visibleRunSnapshot) else null
    val liveModel = rememberRunningModel(header, run, state, viewModel)
    val modelId = header?.modelId ?: liveModel?.id?.takeIf { it.isNotBlank() }
    val modelName = header?.modelName ?: run?.displayName?.takeIf(String::isNotBlank) ?: modelId
    val variant = remember(modelId, modelName) {
        modelName?.let { AiModel.fromApi(modelId.orEmpty(), it) }?.takeIf { it.tier != null }
    }
    val name = variant?.baseName ?: modelName
    val effort = variant?.tier?.let { ai.antigem.ui.claude.effortLabel(it.lowercase()) }
        ?: liveModel?.takeIf { it.id == modelId }?.effort
    val phase = run?.phase
    val status = when {
        run?.phase == AgentRunPhase.WAITING_APPROVAL -> run.effectiveLabel
        phase != null -> phase.compactLabel()
        current && state.showWorkingRow -> "执行中"
        else -> null
    }
    val failure = group?.failureCount ?: 0
    val count = run?.turnProgress() ?: group?.count?.takeIf { it > 0 }?.let {
        if (group != null && group.thinkingCount == 0 && group.noticeCount == 0) "$it 步" else "$it 项"
    }
    val elapsed = header?.durationMs?.takeUnless { run?.isActive == true }?.let(::formatDuration)
    val label = listOfNotNull(status, count, elapsed, if (failure > 0) "$failure 项未通过" else null)
        .joinToString(" · ")
    if (name.isNullOrBlank() && label.isBlank()) return
    val expandable = group != null && group.records.isNotEmpty()
    val expanded = group != null && (group.expanded || group.firstBlockKey in state.expandedToolRuns)
    val colors = chatContentColors()
    val scheme = MaterialTheme.colorScheme
    val tone = when {
        phase == AgentRunPhase.WAITING_APPROVAL -> colors.warning
        phase == AgentRunPhase.WAITING_INPUT -> colors.interaction
        phase == AgentRunPhase.FAILED -> colors.error
        phase?.isActive == true -> colors.activity
        else -> scheme.onSurfaceVariant
    }
    val click = if (expandable && group != null) Modifier.clickable(
        role = Role.Button, onClickLabel = if (expanded) "收起执行记录" else "展开执行记录"
    ) {
        val keys = state.expandedToolRuns
        callbacks.onSetExpandedToolRuns(if (expanded) keys - group.firstBlockKey else keys + group.firstBlockKey)
    } else Modifier
    Column(Modifier.fillMaxWidth().padding(horizontal = AgclioDesign.spacing.screenHorizontal)) {
        Row(
            modifier = Modifier.fillMaxWidth().then(click).heightIn(min = AgclioDesign.sizes.agentExecutionRow),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
        ) {
            if (!name.isNullOrBlank()) {
                ModelBrandLogo(modelId.orEmpty(), name, size = AgclioDesign.iconSizes.md)
                Text(
                    name, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold,
                    color = scheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                if (!effort.isNullOrBlank()) Text(effort,
                    modifier = Modifier.widthIn(max = 84.dp), style = MaterialTheme.typography.labelMedium,
                    color = scheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (label.isNotBlank()) Text("│", color = scheme.outlineVariant, style = MaterialTheme.typography.labelSmall)
            } else {
                Icon(DsRoundedIcons.ExecutionTrace, contentDescription = null, tint = tone,
                    modifier = Modifier.size(AgclioDesign.sizes.agentExecutionIcon))
            }
            if (label.isNotBlank()) DsRollingText(
                text = label, color = tone, style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.weight(1.25f, fill = false), maxLines = 2
            )
            if (expandable) {
                val angle = AppMotion.disclosureRotation(expanded)
                Icon(DsRoundedIcons.Right, contentDescription = null, tint = scheme.onSurfaceVariant,
                    modifier = Modifier.size(AgclioDesign.sizes.agentExecutionIcon)
                        .graphicsLayer { rotationZ = angle.value })
            }
        }
        if (expandable && group != null) DsExpandableContent(expanded = expanded) {
            ExecutionRecordDetails(group.records, renderRecord, modifier = Modifier.heightIn(max = 420.dp), bounded = true)
        }
    }
}
