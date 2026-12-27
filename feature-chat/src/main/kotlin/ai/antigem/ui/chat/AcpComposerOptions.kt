package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.data.agent.AgentChatControls
import ai.antigem.data.agent.AgentConnection
import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentControlCategory
import ai.antigem.data.agent.AgentControlPlacement
import ai.antigem.data.agent.AgentControlType
import ai.antigem.data.agent.canRenderSwitch
import ai.antigem.domain.model.Conversation
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.AgentControlText
import ai.antigem.ui.designsystem.DsOptionRow
import ai.antigem.ui.designsystem.DsSectionFooter
import ai.antigem.ui.designsystem.DsSelectionSheet
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.settings.SettingsSubPage
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource

/** Only synthetic booleans and fully localized, collision-free option sets use application labels.
 * Avoid half-translated mixed-language rows (e.g. "高 | On (default)" or "Always Ask | 计划 | Auto"). */
internal fun acpControlText(context: Context, control: AgentControl): AgentControl {
    val quick = control.placement == AgentControlPlacement.QUICK
    if (control.type == AgentControlType.TOGGLE) {
        val title = if (quick) AgentControlText.localize(context, control).label else control.label
        return control.copy(label = title, choices = control.choices.map { choice ->
            choice.copy(label = context.getString(if (choice.id == "true") R.string.agclio_composer_on else R.string.agclio_ui_off))
        })
    }
    val display = AgentControlText.localize(context, control)
    val allChoicesLocalized = control.choices.isNotEmpty() &&
        control.choices.all { choice ->
            AgentControlText.choiceRes(control, choice) != null || choice.label.any { it.code > 127 }
        } &&
        display.choices.map { it.displayLabel }.distinct().size == control.choices.size
    return when (control.semantic) {
        AgentControlCategory.MODE, AgentControlCategory.PERMISSION -> control.copy(
            label = if (quick || control.id == "session/set_mode") display.label else control.label,
            choices = if (allChoicesLocalized) display.choices else control.choices,
        )
        AgentControlCategory.REASONING, AgentControlCategory.SPEED -> control.copy(
            label = if (quick) display.label else control.label,
            choices = if (allChoicesLocalized) display.choices else control.choices,
        )
        else -> control
    }
}

/** The standalone page can localize a known option without renaming its native neighbors. */
internal fun acpSessionSettingsControlText(context: Context, control: AgentControl): AgentControl {
    val label = control.label.trim().lowercase()
    val titleRes = when (control.semantic) {
        AgentControlCategory.MODE -> R.string.agent_control_mode.takeIf { label in setOf("mode", "session/set_mode", "模式") }
        AgentControlCategory.REASONING -> R.string.agent_control_reasoning.takeIf { label in setOf("thought_level", "thought level", "推理档位") }
        AgentControlCategory.MODEL_CONFIG -> R.string.acp_composer_option_model_config.takeIf { label in setOf("model_config", "model config", "model configuration", "模型配置") }
        AgentControlCategory.SPEED -> R.string.agent_control_speed.takeIf { label == "speed" || label == "速度" }
        AgentControlCategory.MODEL -> R.string.acp_composer_option_model.takeIf { label == "model" || label == "模型" }
        else -> null
    }
    val localizedTitle = titleRes ?: when (label) {
        "审批策略" -> R.string.agent_control_approval_policy
        "沙箱" -> R.string.agent_control_sandbox
        "网络访问" -> R.string.agent_control_network
        "网页搜索" -> R.string.agent_control_web_search
        "自动批准" -> R.string.agent_control_auto_accept
        else -> null
    }
    val standardTitle = localizedTitle?.let { context.getString(it) }
    if (control.semantic == AgentControlCategory.MODEL) return control.copy(label = standardTitle ?: control.label)

    val knownPolicyTitle = label in setOf("permission", "permissions", "permission mode", "permission policy",
        "tool approval", "approval policy", "sandbox", "sandbox mode", "network access", "web search", "auto accept",
        "权限", "审批策略", "沙箱", "网络访问", "网页搜索", "自动批准")
    val knownControl = control.semantic != AgentControlCategory.OTHER || knownPolicyTitle
    val display = AgentControlText.localize(context, control.copy(choices = control.choices.map { choice ->
        val alias = when (control.semantic) {
            AgentControlCategory.REASONING -> when (choice.label.trim()) {
                "低" -> "low"
                "中" -> "medium"
                "高" -> "high"
                else -> null
            }
            AgentControlCategory.SPEED -> when (choice.label.trim()) {
                "标准" -> "standard"
                "快速" -> "fast"
                else -> null
            }
            else -> null
        }
        if (alias == null) choice else choice.copy(label = alias)
    }))
    val knownCategoryTitle = when (control.semantic) {
        AgentControlCategory.MODE -> label in setOf("execution mode", "agent mode", "session mode", "collaboration mode")
        AgentControlCategory.REASONING -> label in setOf("推理", "reasoning", "reasoning effort", "thinking level", "thinking", "effort")
        AgentControlCategory.MODEL_CONFIG -> label in setOf("模型变体", "model variant", "variant")
        AgentControlCategory.SPEED -> label in setOf("service tier", "fast", "fast mode")
        else -> false
    }
    val title = standardTitle ?: if (knownPolicyTitle || knownCategoryTitle) display.label else control.label
    if (control.type == AgentControlType.TOGGLE) {
        // The protocol supplies real booleans; keep the existing synthetic On/Off labels.
        return acpControlText(context, control).copy(
            label = title,
            description = if (knownControl) display.description else control.description,
        )
    }
    if (!knownControl) return control
    val nativeLabels = control.choices.map { it.displayLabel }.toSet()
    val translatedCounts = display.choices.groupingBy { it.displayLabel }.eachCount()
    val choices = display.choices.zip(control.choices) { translated, raw ->
        // Preserve the native labels only for rows that would become indistinguishable.
        val text = translated.displayLabel
        if (text != raw.displayLabel && (translatedCounts.getValue(text) > 1 || text in nativeLabels)) {
            translated.copy(label = raw.label)
        } else translated
    }
    return display.copy(label = title, choices = choices)
}

/** Share the same native reads and writes; each surface chooses its own display labels. */
@Composable
internal fun projectAcpSessionControlGroups(
    context: Context,
    viewModel: ChatViewModel,
    controls: AgentChatControls,
    provider: String,
    nativeSession: String?,
    localize: (AgentControl) -> AgentControl = { acpControlText(context, it) },
): List<ComposerOptionGroup> {
    val id = controls.conversationId
    val actual = viewModel.currentConversation.value?.takeIf { it.id == id } ?: return emptyList()
    val surface = viewModel.routedControlSurface(controls)
    if (nativeSession.isNullOrBlank() || actual.sessionId != nativeSession ||
        actual.acpProvider != provider || surface == null) return emptyList()
    return liveComposerControlGroups(viewModel, surface, controls.options, "$id:$nativeSession", localize)
}

@Composable
internal fun AcpSessionSettingsPage(
    viewModel: ChatViewModel,
    conversation: Conversation?,
    controls: AgentChatControls?,
    target: AcpSessionSettingsTarget,
    onBack: () -> Unit,
) {
    val provider = conversation?.acpProvider
    val isCurrent = target.matches(conversation?.id, provider, conversation?.sessionId)
    if (!isCurrent) {
        LaunchedEffect(target, isCurrent) { onBack() }
        return
    }

    val liveControls = controls?.takeIf { it.conversationId == target.conversationId }
    val context = LocalContext.current
    val groups = liveControls?.let {
        projectAcpSessionControlGroups(
            context, viewModel, it, target.providerId, target.sessionId,
            localize = { control -> acpSessionSettingsControlText(context, control) },
        ).acpSessionGroups()
    }.orEmpty()
    val enabled = liveControls != null && conversation?.readOnly == false && groups.isNotEmpty()
    SettingsSubPage(title = stringResource(R.string.acp_composer_session_settings), onBack = onBack) {
        if (groups.isEmpty() || !enabled) {
            DsSectionFooter(text = stringResource(
                if (enabled) R.string.acp_composer_no_extra_options else R.string.acp_composer_unconfirmed
            ))
        }
        groups.forEach { group ->
            key(group.id) { AcpSessionSettingsGroup(group, enabled) }
        }
        DsSectionFooter(text = stringResource(R.string.acp_composer_scope))
    }
}

@Composable
private fun AcpSessionSettingsGroup(group: ComposerOptionGroup, enabled: Boolean) {
    val current = group.options.firstOrNull { it.selected }
    val isSwitch = group.type.canRenderSwitch(current?.id, group.options.map { it.id })
    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)) {
        if (isSwitch) {
            DsSettingsGroup(count = 1) {
                DsSettingsRow(
                    title = group.title,
                    enabled = enabled,
                    trailing = {
                        DsSwitch(
                            checked = current?.id == "true",
                            enabled = enabled,
                            onCheckedChange = { checked ->
                                group.options.firstOrNull { it.id == checked.toString() && !it.selected }
                                    ?.onSelect?.invoke()
                            }
                        )
                    }
                )
            }
        } else if (group.type == AgentControlType.READ_ONLY) {
            DsSectionHeader(title = group.title)
            DsSettingsGroup(count = group.options.size) { index ->
                val option = group.options[index]
                DsSettingsRow(
                    title = option.label,
                    enabled = enabled,
                    onClick = null,
                )
            }
        } else {
            val selectOption: (String) -> Unit = { value ->
                group.options.firstOrNull { it.id == value }?.let { option ->
                    val blocked = option.selected &&
                        group.options.none { it.id != option.id && it.requested && (it.confirming || it.prepared) }
                    if (!blocked) option.onSelect()
                }
            }
            val options = group.options
            val useSelectionSheet = options.size >= 6 || options.any { it.description.isNotBlank() }
            var pickerOpen by remember { mutableStateOf(false) }
            LaunchedEffect(enabled, useSelectionSheet) {
                if (!enabled || !useSelectionSheet) pickerOpen = false
            }
            DsSettingsGroup(count = 1) {
                when {
                    options.isEmpty() -> DsSettingsRow(title = group.title, enabled = false)
                    useSelectionSheet -> DsSettingsRow(
                        title = group.title,
                        trailingText = current?.label,
                        showChevron = true,
                        enabled = enabled,
                        onClick = { pickerOpen = true },
                    )
                    options.size == 1 -> {
                        val option = options.single()
                        DsSettingsRow(
                            title = group.title,
                            trailingText = option.label,
                            enabled = enabled,
                            onClick = if (option.selected) null else ({ selectOption(option.id) }),
                        )
                    }
                    else -> DsOptionRow(
                        title = group.title,
                        options = options.map { DsSegmentOption<String?>(it.id, it.label, enabled = enabled) },
                        selected = current?.id,
                        onSelect = { id -> id?.let(selectOption) },
                        enabled = enabled,
                    )
                }
            }
            if (pickerOpen && enabled && useSelectionSheet) {
                DsSelectionSheet(
                    title = group.title,
                    items = options,
                    selectedItem = current,
                    itemLabel = { it.label },
                    itemSubtitle = { it.description.takeIf(String::isNotBlank) },
                    itemKey = { it.id },
                    onSelect = { selectOption(it.id) },
                    onDismiss = { pickerOpen = false },
                    searchPlaceholder = stringResource(R.string.acp_composer_option_search),
                    clearSearchDescription = stringResource(R.string.acp_composer_option_clear_search),
                    emptyTitle = stringResource(R.string.acp_composer_option_no_match),
                )
            }
        }
        val status = composerControlStatus(group.transition, group.options)
        if (status != null) DsSectionFooter(text = status)
        else if (current == null) DsSectionFooter(text = stringResource(R.string.acp_composer_unconfirmed))
        else current.description.takeIf { it.isNotBlank() }?.let { DsSectionFooter(text = it) }
    }
}
