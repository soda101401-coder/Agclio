package ai.antigem.ui.dsh

import ai.antigem.core.resources.R
import ai.antigem.data.agent.dsh.DshChatBackend
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsEmptyStateKind
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.SettingsPageBody
import ai.antigem.ui.settings.SettingsSection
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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp

@Composable
internal fun DshMcpPage(backend: DshChatBackend) {
    DshMcpPageContent(backend)
}

@Composable
internal fun DshPluginsPage(backend: DshChatBackend) {
    DshPluginsPageContent(backend)
}

@Composable
internal fun DshSkillsPage(backend: DshChatBackend) {
    val connected by backend.connected.collectAsState()
    val runtimeSkills by backend.runtimeSkills.collectAsState()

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
    fullWidthButton: Boolean = false
) {
    val connectionHint = subtitle ?: stringResource(R.string.agent_dsh_extensions_connect_hint)
    val runtimeStatus by backend.runtimeStatus.collectAsState()
    val isStarting = runtimeStatus.phase == ai.antigem.data.local.DshLocalRuntime.Phase.STARTING
    val isInstalling = runtimeStatus.phase == ai.antigem.data.local.DshLocalRuntime.Phase.INSTALLING
    val isBusy = isStarting || isInstalling
    LaunchedEffect(backend, runtimeStatus.installed, runtimeStatus.phase) {
        if (runtimeStatus.installed && runtimeStatus.phase == ai.antigem.data.local.DshLocalRuntime.Phase.STOPPED) {
            backend.start(autoInstallIfMissing = false)
        }
    }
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
        if (!isBusy && (runtimeStatus.phase == ai.antigem.data.local.DshLocalRuntime.Phase.ERROR || !runtimeStatus.error.isNullOrBlank() || !runtimeStatus.installed)) {
            Spacer(Modifier.height(10.dp))
            DsButton(
                text = stringResource(R.string.agent_dsh_engine_connect_button),
                leadingIcon = DsRoundedIcons.Play,
                onClick = { backend.start(autoInstallIfMissing = false) },
                modifier = if (fullWidthButton) Modifier.fillMaxWidth() else Modifier
            )
        }
    }
}
