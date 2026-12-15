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
import ai.antigem.ui.designsystem.DsSectionFooter
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSelectionCheck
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.lifecycle.compose.collectAsStateWithLifecycle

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

/** Share the same native reads, labels and writes between the model card and the session page. */
internal fun projectAcpSessionControlGroups(
    context: Context,
    viewModel: ChatViewModel,
    controls: AgentChatControls,
    provider: String,
    nativeSession: String?,
): List<ComposerOptionGroup> {
    val id = controls.conversationId
    return projectComposerControlGroups(controls.options, { acpControlText(context, it) }, acpSessionKey = "$id:$nativeSession") { option, choice ->
        val current = viewModel.acpBackend.sessions.value[id]?.transcript
        val latest = viewModel.acpBackend.controls(id)
        if (nativeSession != null && nativeSession == current?.conversation?.sessionId &&
            current?.provider?.id == provider && latest != null && latest.modelId == controls.modelId &&
            latest.options == controls.options
        ) {
            viewModel.selectChatOption(option.id, choice, id)
        }
    }
}

@Composable
internal fun AcpSessionSettingsPage(
    viewModel: ChatViewModel,
    conversation: Conversation?,
    controls: AgentChatControls?,
    target: AcpSessionSettingsTarget,
    onBack: () -> Unit,
) {
    val sessions by viewModel.acpBackend.sessions.collectAsStateWithLifecycle()
    val transcript = sessions[target.conversationId]?.transcript
    val provider = conversation?.acpProvider?.takeIf { it == transcript?.provider?.id }
    val isCurrent = target.matches(conversation?.id, provider, transcript?.conversation?.sessionId)
    if (!isCurrent) {
        LaunchedEffect(target, isCurrent) { onBack() }
        return
    }

    val liveControls = controls?.takeIf { it.conversationId == target.conversationId }
    val context = LocalContext.current
    val groups = liveControls?.let {
        projectAcpSessionControlGroups(context, viewModel, it, target.providerId, target.sessionId)
            .acpAdvancedSessionGroups()
    }.orEmpty()
    val enabled = liveControls?.connection == AgentConnection.READY
    SettingsSubPage(title = stringResource(R.string.acp_composer_session_settings), onBack = onBack) {
        if (groups.isEmpty() || !enabled) {
            DsSectionFooter(text = stringResource(R.string.acp_composer_unconfirmed))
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
        } else {
            DsSectionHeader(title = group.title)
            DsSettingsGroup(count = group.options.size) { index ->
                val option = group.options[index]
                DsSettingsRow(
                    title = option.label,
                    modifier = Modifier.semantics { selected = option.selected },
                    trailing = if (option.selected) { { DsSelectionCheck() } } else null,
                    enabled = enabled,
                    onClick = option.onSelect.takeUnless { option.selected || group.type == AgentControlType.READ_ONLY },
                )
            }
        }
        if (current == null) DsSectionFooter(text = stringResource(R.string.acp_composer_unconfirmed))
        current?.description?.takeIf { it.isNotBlank() }?.let { DsSectionFooter(text = it) }
    }
}
