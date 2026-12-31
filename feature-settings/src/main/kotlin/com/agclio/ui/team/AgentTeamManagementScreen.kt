package com.agclio.ui.team

import com.agclio.core.resources.R
import com.agclio.data.agent.acp.AcpPreferences
import com.agclio.data.agent.team.AgentTeamRepository
import com.agclio.data.agent.team.TeamRoleRecord
import com.agclio.data.agent.team.TeamSettingsConfig
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.AiModel
import com.agclio.domain.model.resolveNativeCatalogDisplayName
import com.agclio.theme.AgclioDesign
import com.agclio.ui.components.AgentBrandLogo
import com.agclio.ui.components.label
import com.agclio.ui.designsystem.DsOptionRow
import com.agclio.ui.designsystem.DsEmptyState
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSectionFooter
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsSegmentOption
import com.agclio.ui.designsystem.DsSettingsGroup
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.designsystem.DsSwitch
import com.agclio.ui.designsystem.DsTopBarIconButton
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class TeamFeedbackBanner(
    val message: String,
    val tone: DsStatusTone,
)

private sealed interface RoleEditorTarget {
    data object Create : RoleEditorTarget
    data class Edit(val record: TeamRoleRecord) : RoleEditorTarget
}

@Composable
internal fun AgentTeamManagementScreen(
    teamModelCatalog: (AgentKind, String?) -> List<AiModel> = { _, _ -> emptyList() },
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val repository = AgentTeamRepository.get(context)
    val roles by repository.roles.collectAsStateWithLifecycle()
    val teamSettings by repository.teamSettings.collectAsStateWithLifecycle()
    val acpProviders by remember(context) { AcpPreferences.get(context).providers }.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val scrollState = rememberScrollState()

    var feedback by remember { mutableStateOf<TeamFeedbackBanner?>(null) }
    var editorTarget by remember(repository) { mutableStateOf<RoleEditorTarget?>(null) }
    var editorOperationFailed by remember(editorTarget) { mutableStateOf(false) }

    LaunchedEffect(repository) {
        runCatching { withContext(Dispatchers.IO) { repository.syncFromDisk() } }
            .onFailure {
                feedback = TeamFeedbackBanner(
                    resources.getString(R.string.agent_team_feedback_error),
                    DsStatusTone.DANGER,
                )
            }
    }

    fun changeRole(block: suspend () -> Unit) {
        scope.launch {
            try {
                withContext(Dispatchers.IO) { block() }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                feedback = TeamFeedbackBanner(resources.getString(R.string.agent_team_feedback_error), DsStatusTone.DANGER)
            }
        }
    }

    key(repository) {
        val activeCount = remember(roles) { roles.count { it.config.enabled } }
        val depthOptions = (TeamSettingsConfig.MIN_MAX_DEPTH..TeamSettingsConfig.MAX_MAX_DEPTH).map { depth ->
            DsSegmentOption(
                value = depth,
                label = if (depth == 1) {
                    stringResource(R.string.agent_team_max_depth_value_single)
                } else {
                    stringResource(R.string.agent_team_max_depth_value, depth)
                },
            )
        }

        com.agclio.ui.settings.SettingsTopBarActions {
            DsTopBarIconButton(
                icon = DsRoundedIcons.Add,
                contentDescription = stringResource(R.string.agent_team_action_create_role),
                onClick = { editorTarget = RoleEditorTarget.Create },
            )
        }

        com.agclio.ui.settings.SettingsPageBody(scrollState = scrollState) {
            feedback?.let { banner ->
                DsHintBanner(
                    text = banner.message,
                    tone = banner.tone,
                )
            }

            // 1. Permanent Role Library list (常驻角色)
            DsSectionHeader(
                title = stringResource(R.string.agent_team_roles_section_title),
                subtitle = "${stringResource(R.string.agent_team_overview_active_count, activeCount, roles.size)} · ${stringResource(R.string.agent_team_roles_section_subtitle)}",
            )

            if (roles.isEmpty()) {
                DsEmptyState(
                    icon = DsRoundedIcons.Hub,
                    title = stringResource(R.string.agent_team_role_empty_title),
                    subtitle = stringResource(R.string.agent_team_role_empty_subtitle),
                    actionLabel = stringResource(R.string.agent_team_action_create_role),
                    onAction = { editorTarget = RoleEditorTarget.Create },
                )
            } else {
                DsSettingsGroup(count = roles.size, dividerStartIndent = 54.dp) { index ->
                    val record = roles[index]
                    val acpId = record.config.acpProviderId?.trim()?.takeIf { it.isNotEmpty() }
                    val providerLabel = acpProviders.firstOrNull { it.id == acpId }?.name?.ifBlank { acpId }
                        ?: acpId
                        ?: record.config.agentKind.label()
                    val modelLabel = if (record.config.modelId.isBlank()) {
                        stringResource(R.string.agent_team_role_default_model)
                    } else {
                        resolveNativeCatalogDisplayName(
                            record.config.modelId, teamModelCatalog(record.config.agentKind, acpId),
                            record.config.agentKind, acpId,
                        ) ?: stringResource(R.string.chat_local_team_mention_model_unsynced)
                    }
                    val providerModelMeta = "$providerLabel · $modelLabel"
                    val subtitleLine = if (record.config.summary.isBlank()) {
                        providerModelMeta
                    } else {
                        "$providerModelMeta\n${record.config.summary}"
                    }

                    DsSettingsRow(
                        title = record.config.displayName,
                        subtitle = subtitleLine,
                        leading = {
                            if (acpId != null) {
                                Icon(
                                    imageVector = DsRoundedIcons.Hub,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(24.dp),
                                )
                            } else {
                                AgentBrandLogo(
                                    agent = record.config.agentKind,
                                    size = 24.dp,
                                )
                            }
                        },
                        trailing = {
                            DsSwitch(
                                checked = record.config.enabled,
                                onCheckedChange = { enabled ->
                                    changeRole { checkNotNull(repository.setRoleEnabled(record, enabled)) }
                                },
                            )
                        },
                        onClick = { editorTarget = RoleEditorTarget.Edit(record) },
                    )
                }
            }

            // 2. Delegation Guardrails (协作限制)
            DsSectionHeader(
                title = stringResource(R.string.agent_team_guardrails_section_title),
            )

            DsSettingsGroup(count = 1) { _ ->
                DsOptionRow(
                    title = stringResource(R.string.agent_team_max_depth_title),
                    options = depthOptions,
                    selected = teamSettings.maxDepth,
                    onSelect = { depth ->
                        scope.launch {
                            val result = withContext(Dispatchers.IO) {
                                repository.updateTeamSettings(depth)
                            }
                            result.onSuccess { updated ->
                                feedback = TeamFeedbackBanner(
                                    message = resources.getString(
                                        R.string.agent_team_feedback_depth_updated,
                                        updated.maxDepth,
                                    ),
                                    tone = DsStatusTone.SUCCESS,
                                )
                            }.onFailure { _ ->
                                feedback = TeamFeedbackBanner(
                                    message = resources.getString(R.string.agent_team_feedback_error),
                                    tone = DsStatusTone.DANGER,
                                )
                            }
                        }
                    },
                )
            }

            DsSectionFooter(text = stringResource(R.string.agent_team_sync_footer))
        }
    }

    // Role detail & standalone .md editor dialog
    when (val target = editorTarget) {
        null -> Unit
        RoleEditorTarget.Create -> {
            AgentTeamRoleEditorScreen(
                existingRole = null,
                rolesDirectoryPath = repository.rolesDirectoryPath,
                markdownTemplate = repository::draftFor,
                teamModelCatalog = teamModelCatalog,
                operationFailed = editorOperationFailed,
                onDismiss = { editorTarget = null },
                onSave = { idInput, name, summary, agentKind, acpProviderId, modelId, enabled, markdown ->
                    editorOperationFailed = false
                    scope.launch {
                        val result = withContext(Dispatchers.IO) {
                            runCatching {
                                repository.createRole(
                                    idInput = idInput,
                                    displayName = name,
                                    summary = summary,
                                    agentKind = agentKind,
                                    modelId = modelId,
                                    markdownContent = markdown,
                                    enabled = enabled,
                                    acpProviderId = acpProviderId,
                                )
                            }
                        }
                        result.onSuccess { created ->
                            editorTarget = null
                            feedback = TeamFeedbackBanner(
                                message = resources.getString(
                                    R.string.agent_team_feedback_created,
                                    created.config.displayName,
                                    created.markdownFileName,
                                ),
                                tone = DsStatusTone.SUCCESS,
                            )
                        }.onFailure { _ ->
                            editorOperationFailed = true
                        }
                    }
                },
                onDelete = null,
                onResetBuiltIn = null,
            )
        }
        is RoleEditorTarget.Edit -> {
            val currentRecord = roles.firstOrNull { it.id == target.record.id } ?: target.record
            AgentTeamRoleEditorScreen(
                existingRole = currentRecord,
                rolesDirectoryPath = repository.rolesDirectoryPath,
                markdownTemplate = repository::draftFor,
                teamModelCatalog = teamModelCatalog,
                operationFailed = editorOperationFailed,
                onDismiss = { editorTarget = null },
                onSave = { _, name, summary, agentKind, acpProviderId, modelId, enabled, markdown ->
                    editorOperationFailed = false
                    scope.launch {
                        val result = withContext(Dispatchers.IO) {
                            runCatching {
                                repository.updateRole(
                                    id = currentRecord.id,
                                    expectedMarkdown = target.record.markdownContent,
                                    displayName = name,
                                    summary = summary,
                                    agentKind = agentKind,
                                    modelId = modelId,
                                    enabled = enabled,
                                    markdownContent = markdown,
                                    acpProviderId = acpProviderId,
                                )
                            }
                        }
                        result.onSuccess { updated ->
                            editorTarget = null
                            feedback = TeamFeedbackBanner(
                                message = resources.getString(
                                    R.string.agent_team_feedback_saved,
                                    updated.config.displayName,
                                    updated.markdownFileName,
                                ),
                                tone = DsStatusTone.SUCCESS,
                            )
                        }.onFailure { _ ->
                            editorOperationFailed = true
                        }
                    }
                },
                onDelete = if (!currentRecord.config.builtIn) {
                    {
                        editorOperationFailed = false
                        scope.launch {
                            val deleted = withContext(Dispatchers.IO) {
                                runCatching { repository.deleteCustomRole(target.record) }.getOrDefault(false)
                            }
                            if (!deleted) editorOperationFailed = true
                            if (deleted) {
                                editorTarget = null
                                feedback = TeamFeedbackBanner(
                                    message = resources.getString(
                                        R.string.agent_team_feedback_deleted,
                                        currentRecord.config.displayName,
                                    ),
                                    tone = DsStatusTone.NEUTRAL,
                                )
                            }
                        }
                    }
                } else null,
                onResetBuiltIn = if (currentRecord.config.builtIn) {
                    {
                        editorOperationFailed = false
                        scope.launch {
                            val restored = withContext(Dispatchers.IO) {
                                runCatching { repository.resetBuiltInRole(target.record) }.getOrNull()
                            }
                            if (restored == null) editorOperationFailed = true
                            if (restored != null) {
                                editorTarget = null
                                feedback = TeamFeedbackBanner(
                                    message = resources.getString(
                                        R.string.agent_team_feedback_reset,
                                        restored.config.displayName,
                                    ),
                                    tone = DsStatusTone.SUCCESS,
                                )
                            }
                        }
                    }
                } else null,
            )
        }
    }
}
