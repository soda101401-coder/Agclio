@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package ai.antigem.ui.team

import ai.antigem.core.resources.R
import ai.antigem.data.agent.acp.AcpPreferences
import android.app.Application
import ai.antigem.data.agent.team.AgentTeamRepository
import ai.antigem.data.agent.team.NativeTeamRuntime
import ai.antigem.data.agent.team.TeamRoleRecord
import ai.antigem.data.agent.team.TeamSettingsConfig
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AiModel
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.AgentBrandLogo
import ai.antigem.ui.components.label
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionFooter
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSelectionCheck
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.settings.SettingsSheet
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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
    val roles by repository.roles.collectAsState()
    val teamSettings by repository.teamSettings.collectAsState()
    val lastSyncedAtMs by repository.lastSyncedAtMs.collectAsState()
    val acpProviders by remember(context) { AcpPreferences.get(context).providers }.collectAsState()
    val teamRuntime = remember(context) {
        (context.applicationContext as? Application)?.let(NativeTeamRuntime::get)
    }
    val controlHealth = teamRuntime?.controlHealth?.collectAsState()?.value
    val scope = rememberCoroutineScope()
    val scrollState = rememberScrollState()

    var isSyncing by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf<TeamFeedbackBanner?>(null) }
    var editorTarget by remember(repository) { mutableStateOf<RoleEditorTarget?>(null) }
    var editorOperationFailed by remember(editorTarget) { mutableStateOf(false) }
    var showDepthSheet by remember { mutableStateOf(false) }

    fun triggerSync() {
        if (isSyncing) return
        isSyncing = true
        teamRuntime?.refreshControlHealth()
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { repository.syncFromDisk() } }
            isSyncing = false
            result.onSuccess { synced ->
                feedback = TeamFeedbackBanner(
                    message = resources.getString(R.string.agent_team_feedback_synced, synced.size),
                    tone = DsStatusTone.SUCCESS,
                )
            }.onFailure { _ ->
                feedback = TeamFeedbackBanner(
                    message = resources.getString(R.string.agent_team_feedback_error),
                    tone = DsStatusTone.DANGER,
                )
            }
        }
    }

    androidx.compose.runtime.LaunchedEffect(repository) {
        teamRuntime?.refreshControlHealth()
        runCatching { withContext(Dispatchers.IO) { repository.syncFromDisk() } }
            .onFailure { feedback = TeamFeedbackBanner(resources.getString(R.string.agent_team_feedback_error), DsStatusTone.DANGER) }
    }

    fun changeRole(block: () -> Unit) {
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

    androidx.compose.runtime.key(repository) {
        val activeCount = remember(roles) { roles.count { it.config.enabled } }
        val formattedSyncTime = remember(lastSyncedAtMs) {
            if (lastSyncedAtMs <= 0L) null
            else SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(lastSyncedAtMs))
        }
        val depthValueLabel = if (teamSettings.maxDepth == 1) {
            stringResource(R.string.agent_team_max_depth_value_single)
        } else {
            stringResource(R.string.agent_team_max_depth_value, teamSettings.maxDepth)
        }

        ai.antigem.ui.settings.SettingsPageBody(scrollState = scrollState) {
            // 1. Overview & live sync header card
            DsGroupedCard(
                contentPadding = PaddingValues(AgclioDesign.spacing.lg),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
                ) {
                    Icon(
                        imageVector = DsRoundedIcons.Hub,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(24.dp),
                    )
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.agent_team_overview_title),
                            style = AgclioDesign.typography.rowTitle,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = stringResource(
                                R.string.agent_team_overview_active_count,
                                activeCount,
                                roles.size,
                            ),
                            style = AgclioDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Surface(
                        shape = RoundedCornerShape(AgclioDesign.radii.sm),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                    ) {
                        Text(
                            text = if (formattedSyncTime != null) {
                                stringResource(R.string.agent_team_overview_last_synced, formattedSyncTime)
                            } else {
                                stringResource(R.string.agent_team_overview_never_synced)
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                }

                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                ) {
                    DsButton(
                        text = stringResource(R.string.agent_team_action_create_role),
                        onClick = { editorTarget = RoleEditorTarget.Create },
                        kind = DsButtonKind.PRIMARY,
                        size = DsButtonSize.COMPACT,
                        leadingIcon = DsRoundedIcons.Add,
                    )
                    DsButton(
                        text = stringResource(R.string.agent_team_action_sync_disk),
                        onClick = { triggerSync() },
                        kind = DsButtonKind.SECONDARY,
                        size = DsButtonSize.COMPACT,
                        loading = isSyncing,
                        leadingIcon = DsRoundedIcons.Refresh,
                    )
                }
            }

            feedback?.let { banner ->
                DsHintBanner(
                    text = banner.message,
                    tone = banner.tone,
                )
            }

            // 2. Team Guardrails (团队护栏)
            DsSectionHeader(
                title = stringResource(R.string.agent_team_guardrails_section_title),
                subtitle = stringResource(R.string.agent_team_guardrails_section_subtitle),
            )

            DsSettingsGroup(count = 2) { index ->
                if (index == 0) {
                    DsSettingsRow(
                        title = stringResource(R.string.agent_team_max_depth_title),
                        subtitle = stringResource(R.string.agent_team_max_depth_subtitle),
                        trailingText = depthValueLabel,
                        showChevron = true,
                        onClick = { showDepthSheet = true },
                    )
                } else {
                    val engineReady = controlHealth?.ready == true
                    val engineSubtitle = if (engineReady && controlHealth != null) {
                        stringResource(
                            R.string.agent_team_control_plane_subtitle_ready,
                            controlHealth.activeNodes,
                            controlHealth.queuedMessages + controlHealth.heldMessages,
                            controlHealth.recovery.recoveredNodes,
                        )
                    } else {
                        stringResource(R.string.agent_team_control_plane_subtitle_offline)
                    }
                    DsSettingsRow(
                        title = stringResource(R.string.agent_team_control_plane_title),
                        subtitle = engineSubtitle,
                        trailing = {
                            DsStatusPill(
                                label = stringResource(
                                    if (engineReady) R.string.agent_team_control_plane_ready
                                    else R.string.agent_team_control_plane_offline,
                                ),
                                tone = if (engineReady) DsStatusTone.SUCCESS else DsStatusTone.NEUTRAL,
                                lifecycleDot = engineReady,
                            )
                        },
                    )
                }
            }

            // 3. Role list (岗位列表)
            DsSectionHeader(
                title = stringResource(R.string.agent_team_roles_section_title),
                subtitle = stringResource(R.string.agent_team_roles_section_subtitle),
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
                DsSettingsGroup(count = roles.size) { index ->
                    val record = roles[index]
                    val acpId = record.config.acpProviderId?.trim()?.takeIf { it.isNotEmpty() }
                    val providerLabel = acpProviders.firstOrNull { it.id == acpId }?.name?.ifBlank { acpId }
                        ?: acpId
                        ?: record.config.agentKind.label()
                    val modelLabel = record.config.modelId.ifBlank {
                        stringResource(R.string.agent_team_role_default_model)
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
                                    changeRole { checkNotNull(repository.setRoleEnabled(record.id, enabled)) }
                                },
                            )
                        },
                        onClick = { editorTarget = RoleEditorTarget.Edit(record) },
                    )
                }
            }

            DsSectionFooter(text = stringResource(R.string.agent_team_sync_footer))
        }
    }

    if (showDepthSheet) {
        val depthChoices = (TeamSettingsConfig.MIN_MAX_DEPTH..TeamSettingsConfig.MAX_MAX_DEPTH).toList()
        SettingsSheet(
            title = stringResource(R.string.agent_team_max_depth_sheet_title),
            subtitle = stringResource(R.string.agent_team_max_depth_sheet_subtitle),
            onDismiss = { showDepthSheet = false },
        ) {
            DsSettingsGroup(count = depthChoices.size) { index ->
                val depth = depthChoices[index]
                val label = if (depth == 1) {
                    stringResource(R.string.agent_team_max_depth_value_single)
                } else {
                    stringResource(R.string.agent_team_max_depth_value, depth)
                }
                DsSettingsRow(
                    title = label,
                    trailing = if (teamSettings.maxDepth == depth) {
                        { DsSelectionCheck() }
                    } else null,
                    onClick = {
                        showDepthSheet = false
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
        }
    }

    // Role detail & standalone .md editor dialog
    when (val target = editorTarget) {
        null -> Unit
        RoleEditorTarget.Create -> {
            AgentTeamRoleEditorScreen(
                existingRole = null,
                rolesDirectoryPath = repository.rolesDirectoryPath,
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
                                runCatching { repository.deleteCustomRole(currentRecord.id) }.getOrDefault(false)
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
                                runCatching { repository.resetBuiltInRole(currentRecord.id) }.getOrNull()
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
