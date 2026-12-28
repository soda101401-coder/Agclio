package com.agclio.ui.dsh

import com.agclio.core.resources.R
import com.agclio.data.agent.dsh.DshChatBackend
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsEmptyState
import com.agclio.ui.designsystem.DsEmptyStateKind
import com.agclio.ui.designsystem.DsHairlineDivider
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.settings.SettingsContentCard
import com.agclio.ui.settings.SettingsPageBody
import com.agclio.ui.settings.SettingsSection
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp

@Composable
internal fun DshPluginsPage(backend: DshChatBackend) {
    DshPluginsPageContent(backend)
}

@Composable
internal fun DshSkillsPage(backend: DshChatBackend) {
    val connected by backend.connected.collectAsStateWithLifecycle()
    val runtimeSkills by backend.runtimeSkills.collectAsStateWithLifecycle()

    LaunchedEffect(connected) {
        if (connected) backend.refreshSlashCommands()
    }

    SettingsPageBody {
        if (connected) {
            SettingsSection(
                footer = stringResource(R.string.agent_dsh_native_skills_footer)
            ) {
                SettingsContentCard {
                    if (runtimeSkills.isEmpty()) {
                        DsEmptyState(
                            icon = DsRoundedIcons.Skills,
                            title = stringResource(R.string.agent_dsh_native_skills_empty),
                            kind = DsEmptyStateKind.INLINE
                        )
                    } else {
                        runtimeSkills.forEachIndexed { idx, skill ->
                            if (idx > 0) DsHairlineDivider()
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Text(
                                    "/${skill.name}",
                                    style = AgclioDesign.typography.rowTitle.copy(fontFamily = FontFamily.Monospace)
                                )
                                val desc = skill.description.ifBlank { skill.whenToUse.orEmpty() }
                                if (desc.isNotBlank()) {
                                    Text(
                                        desc,
                                        style = AgclioDesign.typography.rowSubtitle,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
            }
        } else {
            SettingsContentCard {
                DsEmptyState(
                    icon = DsRoundedIcons.Skills,
                    title = stringResource(R.string.agent_dsh_native_skills_disconnected),
                    kind = DsEmptyStateKind.INLINE
                )
            }
        }
    }
}

@Composable
internal fun DshNotConnectedCard(
    backend: DshChatBackend,
    subtitle: String? = null,
) {
    val connectionHint = subtitle ?: stringResource(R.string.chat_cli_wakes_on_send)
    val runtimeStatus by backend.runtimeStatus.collectAsStateWithLifecycle()
    val isStarting = runtimeStatus.phase == com.agclio.data.local.DshLocalRuntime.Phase.STARTING
    val isInstalling = runtimeStatus.phase == com.agclio.data.local.DshLocalRuntime.Phase.INSTALLING
    SettingsContentCard {
        Text(
            text = when {
                isInstalling -> stringResource(R.string.agent_dsh_engine_installing_title)
                isStarting -> stringResource(R.string.agent_dsh_engine_starting_title)
                else -> stringResource(R.string.agent_dsh_engine_disconnected_title)
            },
            style = AgclioDesign.typography.rowTitle
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = when {
                isInstalling -> stringResource(R.string.agent_dsh_engine_installing_hint)
                isStarting -> stringResource(R.string.agent_dsh_engine_starting_hint)
                !runtimeStatus.error.isNullOrBlank() -> stringResource(
                    R.string.agent_dsh_engine_recent_error, connectionHint, runtimeStatus.error.orEmpty()
                )
                else -> connectionHint
            },
            style = AgclioDesign.typography.rowSubtitle,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
