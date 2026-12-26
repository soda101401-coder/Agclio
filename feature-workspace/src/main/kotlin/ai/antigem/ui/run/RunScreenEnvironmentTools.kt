package ai.antigem.ui.run

import ai.antigem.core.resources.R
import ai.antigem.feature.workspace.R as WorkspaceResources
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsDangerRow
import ai.antigem.ui.designsystem.DsInsetDivider
import ai.antigem.ui.designsystem.DsOptionRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSheetHeader
import ai.antigem.ui.designsystem.DsSheetScrollColumn
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.dsSheetHeightCap
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics

@Composable
internal fun EnvironmentToolsSheet(
    colorScheme: String,
    motionPaused: Boolean,
    networkSim: String,
    recentRoutes: List<String>,
    onColorScheme: (String) -> Unit,
    onMotionPaused: (Boolean) -> Unit,
    onNetworkSim: (String) -> Unit,
    onCleanSlate: () -> Unit,
    onJumpRoute: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var confirmCleanSlate by remember { mutableStateOf(false) }
    val pauseLabel = stringResource(R.string.run_preview_env_pause_motion)

    DsBottomSheet(onDismiss = onDismiss) {
        Column(Modifier.fillMaxWidth().dsSheetHeightCap(0.85f).padding(horizontal = AgclioDesign.spacing.lg)) {
            DsSheetHeader(title = stringResource(R.string.run_preview_env_sheet_title))
            DsSheetScrollColumn(contentPadding = PaddingValues(bottom = AgclioDesign.spacing.lg)) {
                DsOptionRow(
                    title = stringResource(R.string.run_preview_env_theme),
                    options = listOf(
                        DsSegmentOption("system", stringResource(R.string.run_preview_env_system)),
                        DsSegmentOption("light", stringResource(R.string.run_preview_env_light)),
                        DsSegmentOption("dark", stringResource(R.string.run_preview_env_dark)),
                    ),
                    icon = DsRoundedIcons.Theme,
                    selected = colorScheme,
                    onSelect = onColorScheme,
                )
                DsInsetDivider()
                DsOptionRow(
                    title = stringResource(R.string.run_preview_env_network),
                    options = listOf(
                        DsSegmentOption("normal", stringResource(R.string.run_preview_env_net_normal)),
                        DsSegmentOption("slow", stringResource(R.string.run_preview_env_net_slow)),
                        DsSegmentOption("offline", stringResource(R.string.run_preview_env_net_offline)),
                    ),
                    icon = DsRoundedIcons.Network,
                    selected = networkSim,
                    onSelect = onNetworkSim,
                )
                DsInsetDivider()
                DsSettingsRow(
                    title = pauseLabel,
                    icon = DsRoundedIcons.Pause,
                    trailing = {
                        DsSwitch(
                            checked = motionPaused,
                            onCheckedChange = onMotionPaused,
                            modifier = Modifier.semantics { contentDescription = pauseLabel },
                        )
                    },
                )
                if (recentRoutes.isNotEmpty()) {
                    DsSectionHeader(
                        title = stringResource(R.string.run_preview_env_recent_routes),
                        modifier = Modifier.padding(top = AgclioDesign.spacing.md),
                    )
                    recentRoutes.forEachIndexed { index, route ->
                        if (index > 0) DsInsetDivider()
                        DsSettingsRow(
                            title = route,
                            icon = DsRoundedIcons.RouteSwitch,
                            showChevron = true,
                            onClick = { onJumpRoute(route) },
                        )
                    }
                }
                DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
                DsDangerRow(
                    label = stringResource(R.string.run_preview_env_clean_slate),
                    icon = DsRoundedIcons.Delete,
                    standalone = false,
                    onClick = { confirmCleanSlate = true },
                )
            }
        }
    }

    if (confirmCleanSlate) {
        DsConfirmDialog(
            title = stringResource(R.string.run_preview_env_clean_slate),
            message = stringResource(WorkspaceResources.string.workspace_preview_reset_confirmation),
            confirmLabel = stringResource(R.string.run_preview_env_clean_slate),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onDismiss = { confirmCleanSlate = false },
            onConfirm = {
                confirmCleanSlate = false
                onCleanSlate()
            },
        )
    }
}
