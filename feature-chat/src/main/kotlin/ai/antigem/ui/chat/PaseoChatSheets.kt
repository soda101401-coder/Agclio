package ai.antigem.ui.chat

import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.core.resources.R
import android.content.res.Resources
import androidx.compose.ui.res.stringResource

import ai.antigem.ui.designsystem.DsButtonKind

import ai.antigem.ui.designsystem.DsButton


import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.data.agent.paseo.PaseoAgentProfile
import ai.antigem.data.agent.paseo.PaseoProvider
import ai.antigem.data.agent.paseo.PaseoSelectionState
import ai.antigem.data.agent.paseo.PaseoSubmission
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.SmartToy
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** Paseo contributes its own provider/model/profile data to the common model list. */
@Composable
fun PaseoModelSelectorSheet(
    providers: List<PaseoProvider>,
    profiles: List<PaseoAgentProfile>,
    selection: PaseoSelectionState,
    activeProviderId: String?,
    activeModelId: String?,
    draft: Boolean,
    onSelectProviderModel: (String, String) -> Unit,
    onSelectProfile: (PaseoAgentProfile) -> Unit,
    onRefreshProviders: () -> Unit,
    onOpenSettings: () -> Unit,
    onDismiss: () -> Unit
) {
    LaunchedEffect(activeProviderId) {
        onRefreshProviders()
    }
    val visibleProviders = if (draft) providers else providers.filter { it.id == activeProviderId }
    ai.antigem.ui.models.ModelChoiceSheet(
        onDismiss = onDismiss,
        refreshing = false,
        onRefresh = onRefreshProviders,
        modelCount = visibleProviders.filter { it.available }.sumOf { provider -> provider.models.count { it.isSelectable } },
        actions = {
            ai.antigem.ui.designsystem.DsIconButton(
                icon = DsRoundedIcons.Settings,
                label = stringResource(R.string.agclio_team_open_settings),
                onClick = { onDismiss(); onOpenSettings() }
            )
        }
    ) { query, noMatches, choose ->
        var first = true
        visibleProviders.forEach { provider ->
            val models = provider.models.filter { model ->
                model.isSelectable && ai.antigem.ui.models.modelMatches(query, provider.id, model.id, model.label)
            }
            if (models.isNotEmpty() && provider.available) {
                val firstGroup = first
                first = false
                item("provider:${provider.id}") {
                    ai.antigem.ui.models.ModelChoiceGroupLabel(provider.id, models.size, firstGroup)
                }
                items(models.size, key = { index -> "model:${provider.id}/${models[index].id}" }) { index ->
                    val model = models[index]
                    val title = model.label.ifBlank { model.id }
                    val description = listOfNotNull(
                        model.description?.takeIf { it.isNotBlank() },
                        model.id.takeIf { it.isNotBlank() && !it.equals(title, ignoreCase = true) }
                    ).joinToString(" · ")
                    ai.antigem.ui.models.ModelChoiceRow(
                        title = title,
                        description = description,
                        index = index,
                        count = models.size,
                        selected = provider.id == activeProviderId && model.id == activeModelId,
                        onSelect = { choose { onSelectProviderModel(provider.id, model.id) } },
                        leading = {
                            ai.antigem.ui.components.ModelBrandLogo(
                                modelId = model.id,
                                displayName = title,
                                size = ai.antigem.ui.components.BrandLogoSizes.Menu,
                                tone = ai.antigem.ui.components.BrandLogoTone.BrandColor
                            )
                        }
                    )
                }
            } else if (query.isEmpty() && (!provider.available || models.isEmpty())) {
                val firstGroup = first
                first = false
                item("unavailable:${provider.id}") {
                    ai.antigem.ui.models.ModelChoiceGroupLabel(provider.id, 0, firstGroup)
                    val message = provider.error ?: stringResource(
                        when (provider.status) {
                            "loading" -> R.string.paseo_picker_provider_loading
                            "disabled" -> R.string.paseo_picker_provider_disabled
                            "unavailable" -> R.string.paseo_picker_provider_unavailable
                            "error" -> R.string.paseo_picker_provider_error
                            else -> R.string.paseo_picker_provider_no_models
                        }
                    )
                    ai.antigem.ui.models.ModelChoiceMessage(message, error = provider.status == "error")
                }
            }
        }
        if (draft && query.isEmpty() && profiles.isNotEmpty()) {
            val firstGroup = first
            first = false
            item("profiles") {
                ai.antigem.ui.models.ModelChoiceGroupLabel(stringResource(R.string.agent_control_profile), profiles.size, firstGroup)
            }
            items(profiles.size, key = { index -> "profile:${profiles[index].id}" }) { index ->
                val profile = profiles[index]
                val provider = providers.firstOrNull { it.id == profile.provider }
                val explicitModel = profile.model?.takeIf(String::isNotBlank)
                val modelId = explicitModel ?: activeModelId.takeIf { profile.provider == activeProviderId }
                val model = provider?.models?.firstOrNull { it.id == modelId }
                val unavailable = when {
                    provider?.available != true -> stringResource(R.string.paseo_picker_profile_provider_unavailable)
                    explicitModel == null && model == null -> stringResource(R.string.agent_control_select_provider_model)
                    model == null -> stringResource(R.string.paseo_picker_profile_model_missing)
                    !model.isSelectable -> stringResource(R.string.paseo_picker_profile_model_unselectable)
                    else -> null
                }
                val modelLabel = model?.label?.takeIf { it.isNotBlank() } ?: explicitModel
                ai.antigem.ui.models.ModelChoiceRow(
                    title = profile.name,
                    description = listOfNotNull(profile.provider.takeIf { it.isNotBlank() }, modelLabel ?: stringResource(R.string.paseo_picker_profile_current_model), unavailable).joinToString(" · "),
                    index = index,
                    count = profiles.size,
                    selected = selection.profileId == profile.id,
                    onSelect = { choose { onSelectProfile(profile) } },
                    enabled = unavailable == null,
                    warning = unavailable != null,
                    leading = { Icon(DsRoundedIcons.Agent, contentDescription = null) }
                )
            }
        }
        if (first) item("empty") {
            ai.antigem.ui.models.ModelChoiceMessage(if (query.isNotEmpty()) noMatches else stringResource(R.string.paseo_picker_empty))
        }
    }
}

@Composable
internal fun PaseoSubmissionStatus(submission: PaseoSubmission, canRestore: Boolean, onRestore: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalAlignment = Alignment.End) {
        if (submission.failed) {
            DsButton(text = stringResource(R.string.paseo_submission_not_confirmed_restore), onClick = onRestore, enabled = canRestore, kind = DsButtonKind.TEXT)
        } else {
            Text(
                stringResource(
                    if (submission.accepted) R.string.paseo_submission_syncing else R.string.paseo_submission_sending
                ),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

internal fun ai.antigem.data.agent.paseo.PaseoPermission.toApprovalItem(
    agent: ai.antigem.domain.model.AgentKind,
    resources: Resources,
    onAction: (ai.antigem.data.agent.paseo.PaseoPermissionAction) -> Unit,
): ai.antigem.ui.agents.ApprovalItem {
    val primaryActionIndex = actions.indexOfFirst {
        it.behavior.equals("allow", ignoreCase = true) ||
            it.behavior.equals("approve", ignoreCase = true) ||
            it.behavior.equals("allow_once", ignoreCase = true)
    }.takeIf { it >= 0 } ?: actions.indexOfFirst { !it.behavior.equals("deny", ignoreCase = true) }
    val nativeActions = actions.mapIndexed { index, action ->
        val denied = action.behavior.equals("deny", ignoreCase = true)
        val kind = when {
            denied -> ai.antigem.ui.designsystem.DsButtonKind.DANGER
            index == primaryActionIndex -> ai.antigem.ui.designsystem.DsButtonKind.PRIMARY
            else -> ai.antigem.ui.designsystem.DsButtonKind.SECONDARY
        }
        val label = if (action.id != null) action.label else resources.getString(
            if (denied) R.string.agent_approval_panel_deny else R.string.agclio_chat_approval_allow
        )
        ai.antigem.ui.agents.ApprovalChoice(label) { onAction(action) } to kind
    }
    return ai.antigem.ui.agents.ApprovalItem(
        key = "$serverId:$key",
        agent = agent,
        icon = DsRoundedIcons.Security,
        title = request.optString("title").ifBlank { request.optString("name") }.ifBlank {
            resources.getString(R.string.agclio_chat_paseo_permission_title)
        },
        reason = request.optString("description").takeIf { it.isNotBlank() },
        // nativeActions owns the entire visible action set; no synthetic approval/deny buttons.
        primary = nativeActions.getOrNull(primaryActionIndex)?.first
            ?: nativeActions.firstOrNull()?.first
            ?: ai.antigem.ui.agents.ApprovalChoice("") {},
        nativeActions = nativeActions,
        onDeny = {},
    )
}
