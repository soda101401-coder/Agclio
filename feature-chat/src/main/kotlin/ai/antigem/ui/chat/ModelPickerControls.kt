package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.data.agent.AgentChatControls
import ai.antigem.data.agent.AgentControlCategory
import ai.antigem.data.agent.AgentControlType
import ai.antigem.data.session.ProviderAuthStatus
import ai.antigem.data.session.ProviderId
import ai.antigem.data.session.toProviderId
import ai.antigem.domain.model.Conversation
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.dsStatusContentColor
import ai.antigem.ui.models.ModelChoiceTools
import ai.antigem.ui.dsh.DshSettingsPage
import ai.antigem.ui.opencode.OpenCodeSettingsPage
import ai.antigem.ui.settings.SettingsSection
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle

internal fun ComposerOptionGroup.persistentChoice() = options.firstOrNull {
    id == "effort" && category == AgentControlCategory.REASONING && it.id == "persistent"
}

internal fun List<ComposerOptionGroup>.withoutPersistentEffort() = mapNotNull { group ->
    val persistent = group.persistentChoice() ?: return@mapNotNull group
    if (persistent.selected || persistent.prepared || group.options.size == 1) null
    else group.copy(options = group.options - persistent)
}

/** Speed variants are model IDs. Keep the original bound model write for each variant. */
internal fun modelSpeedGroup(model: ComposerOptionGroup): ComposerOptionGroup? {
    val selected = model.options.firstOrNull { it.prepared } ?: model.options.firstOrNull { it.selected } ?: return null
    val base = selected.speedBase ?: selected.id
    val standard = model.options.singleOrNull { it.id == base } ?: return null
    val variants = model.options.filter { it.speedBase == base && it.id != base }
    if (variants.isEmpty()) return null
    return model.copy(category = AgentControlCategory.SPEED, options = listOf(standard) + variants)
}

internal fun modelPickerSettings(mode: ChatAgentMode): ChatSettingsRequest = when {
    mode.isAcp -> ChatSettingsRequest(section = SettingsSection.AGENTS)
    mode.isCodex -> ChatSettingsRequest(section = SettingsSection.CODEX)
    mode.isClaude -> ChatSettingsRequest(section = SettingsSection.CLAUDE)
    mode.isOpenCode -> ChatSettingsRequest(openCodePage = OpenCodeSettingsPage.PROVIDERS)
    mode.isDsh -> ChatSettingsRequest(section = SettingsSection.DSH_PAGE, dshPage = DshSettingsPage.ACCOUNT)
    else -> ChatSettingsRequest(section = SettingsSection.ANTIGRAVITY)
}

@Composable
internal fun rememberModelChoiceTools(
    viewModel: ChatViewModel,
    conversation: Conversation?,
    mode: ChatAgentMode,
    model: String,
    auth: ProviderAuthStatus?,
    active: AgentChatControls?,
    onOpenSettings: (ChatSettingsRequest) -> Unit,
    onOpenSessionSettings: (AcpSessionSettingsTarget) -> Unit,
): ModelChoiceTools {
    val unified by viewModel.unifiedComposerControls.collectAsStateWithLifecycle()
    val controls = unified?.takeIf { it.conversationId == conversation?.id }
        ?: active?.takeIf { it.conversationId == conversation?.id }
    val session = resolveAcpSessionSettingsTarget(conversation, active)
    val open: () -> Unit = {
        if (session != null) onOpenSessionSettings(session) else onOpenSettings(modelPickerSettings(mode))
    }
    if (conversation == null || conversation.readOnly) return ModelChoiceTools(open)
    val provider = conversation.toProviderId()
    val live = controls?.let { owner ->
        viewModel.routedControlSurface(owner)?.let { liveComposerControlGroups(viewModel, it, owner.options) }
    }.orEmpty()
    val draft = rememberDraftQuickPanelControls(viewModel, conversation, model, auth, provider, live.isNotEmpty())
    val groups = draft?.groups ?: live
    val secondary = projectMoreComposerControlGroups(groups).filter {
        it.category == AgentControlCategory.SPEED ||
            (it.category == AgentControlCategory.MODEL_CONFIG && it.type == AgentControlType.TOGGLE)
    }.toMutableList()
    if (secondary.none { it.category == AgentControlCategory.SPEED }) {
        groups.firstOrNull { it.category == AgentControlCategory.MODEL }?.let(::modelSpeedGroup)?.let(secondary::add)
    }
    val effort = groups.firstOrNull { provider == ProviderId.CODEX && it.persistentChoice() != null }
    if (secondary.isEmpty() && effort == null && draft?.retry == null) return ModelChoiceTools(open)
    return ModelChoiceTools(open) {
        Column(Modifier.fillMaxWidth().padding(vertical = AgclioDesign.spacing.sm),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            DsHairlineDivider()
            draft?.retry?.let { retry ->
                DsButton(text = stringResource(R.string.chat_screen_retry), kind = DsButtonKind.SECONDARY, onClick = retry)
            }
            secondary.forEach { group ->
                UnifiedControlsList(listOf(group))
                if (provider == ProviderId.CODEX && group.category == AgentControlCategory.SPEED) {
                    ServiceTierHint(group)
                }
            }
            if (effort != null) PersistentModeControl(effort)
        }
    }
}

@Composable
private fun ServiceTierHint(group: ComposerOptionGroup) {
    val tier = group.options.firstOrNull { it.prepared } ?: group.options.firstOrNull { it.selected }
    val hint = when {
        tier?.prepared == true -> tier.label + " · " + stringResource(R.string.composer_applies_on_send)
        tier == null -> stringResource(R.string.agclio_native_chat_codex_tier_no_override)
        else -> tier.description.ifBlank { tier.label }
    }
    val warning = tier != null && tier.id !in setOf("default", "flex", "inherit")
    Text(hint, style = AgclioDesign.typography.rowSubtitle,
        color = if (warning) dsStatusContentColor(DsStatusTone.WARNING) else composerPanelSecondaryTextColor())
}

/** Exiting persistent mode requires a real tier choice, never a guessed default. */
@Composable
private fun PersistentModeControl(effort: ComposerOptionGroup) {
    val persistent = effort.persistentChoice() ?: return
    composerControlStatus(effort.transition, effort.options)?.let { status ->
        Text(status, style = AgclioDesign.typography.rowSubtitle)
    }
    if (effort.options.size == 1 && (persistent.selected || persistent.prepared)) {
        Text(persistent.label, style = AgclioDesign.typography.rowSubtitle)
    } else if (persistent.selected || persistent.prepared) {
        Text(stringResource(R.string.agent_control_exit_persistent), style = AgclioDesign.typography.rowSubtitle)
        ControlSelector(effort.options - persistent, Modifier.fillMaxWidth())
    } else {
        DsButton(text = stringResource(R.string.agclio_attachment_menu_codex_persistent),
            kind = DsButtonKind.SECONDARY, enabled = !persistent.confirming, onClick = persistent.onSelect)
    }
}
