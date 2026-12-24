package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.preferences.WebPreviewPrefs
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSettingsSubPage
import ai.antigem.ui.designsystem.DsSwitch
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource

/**
 * Settings -> Web Preview: selective switches for interactive preview overlays,
 * diagnostics, HMR visual feedback, and dev-server detection.
 */
@Composable
internal fun WebPreviewSettingsScreen() {
    val context = LocalContext.current
    LaunchedEffect(context) { WebPreviewPrefs.ensureInit(context) }
    val settings by WebPreviewPrefs.settings.collectAsStateWithLifecycle()

    DsSettingsSubPage {
        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            DsSectionHeader(title = stringResource(R.string.web_preview_settings_section_master))
            DsSettingsGroup(count = 1) {
                WebPreviewToggleRow(
                    title = stringResource(R.string.web_preview_setting_agent_mcp_title),
                    subtitle = stringResource(R.string.web_preview_setting_agent_mcp_subtitle),
                    checked = settings.agentMcpEnabled,
                    onCheckedChange = { v ->
                        WebPreviewPrefs.update(context) { it.copy(agentMcpEnabled = v) }
                        if (v) ai.antigem.data.remote.AndroidLocalBridgeServer.instance.start(context)
                    },
                )
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            DsSectionHeader(title = stringResource(R.string.web_preview_settings_section_visual))
            DsSettingsGroup(count = 3) { index ->
                when (index) {
                    0 -> WebPreviewToggleRow(
                        title = stringResource(R.string.web_preview_setting_box_model_title),
                        subtitle = stringResource(R.string.web_preview_setting_box_model_subtitle),
                        checked = settings.boxModelOverlay,
                        onCheckedChange = { v -> WebPreviewPrefs.update(context) { it.copy(boxModelOverlay = v) } },
                    )
                    1 -> WebPreviewToggleRow(
                        title = stringResource(R.string.web_preview_setting_diagnostic_badge_title),
                        subtitle = stringResource(R.string.web_preview_setting_diagnostic_badge_subtitle),
                        checked = settings.diagnosticBadge,
                        onCheckedChange = { v -> WebPreviewPrefs.update(context) { it.copy(diagnosticBadge = v) } },
                    )
                    else -> WebPreviewToggleRow(
                        title = stringResource(R.string.web_preview_setting_before_after_title),
                        subtitle = stringResource(R.string.web_preview_setting_before_after_subtitle),
                        checked = settings.beforeAfterCompare,
                        onCheckedChange = { v -> WebPreviewPrefs.update(context) { it.copy(beforeAfterCompare = v) } },
                    )
                }
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            DsSectionHeader(title = stringResource(R.string.web_preview_settings_section_agent))
            DsSettingsGroup(count = 4) { index ->
                when (index) {
                    0 -> WebPreviewToggleRow(
                        title = stringResource(R.string.web_preview_setting_agent_overlay_title),
                        subtitle = stringResource(R.string.web_preview_setting_agent_overlay_subtitle),
                        checked = settings.agentActionOverlay,
                        onCheckedChange = { v -> WebPreviewPrefs.update(context) { it.copy(agentActionOverlay = v) } },
                    )
                    1 -> WebPreviewToggleRow(
                        title = stringResource(R.string.web_preview_setting_hmr_pulse_title),
                        subtitle = stringResource(R.string.web_preview_setting_hmr_pulse_subtitle),
                        checked = settings.hmrPulseAndFlash,
                        onCheckedChange = { v -> WebPreviewPrefs.update(context) { it.copy(hmrPulseAndFlash = v) } },
                    )
                    2 -> WebPreviewToggleRow(
                        title = stringResource(R.string.web_preview_setting_error_banner_title),
                        subtitle = stringResource(R.string.web_preview_setting_error_banner_subtitle),
                        checked = settings.autoErrorBanner,
                        onCheckedChange = { v -> WebPreviewPrefs.update(context) { it.copy(autoErrorBanner = v) } },
                    )
                    else -> WebPreviewToggleRow(
                        title = stringResource(R.string.web_preview_setting_auto_detect_title),
                        subtitle = stringResource(R.string.web_preview_setting_auto_detect_subtitle),
                        checked = settings.autoDetectDevUrls,
                        onCheckedChange = { v -> WebPreviewPrefs.update(context) { it.copy(autoDetectDevUrls = v) } },
                    )
                }
            }
        }
    }
}

@Composable
private fun WebPreviewToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    DsSettingsRow(
        title = title,
        subtitle = subtitle,
        trailing = { DsSwitch(checked = checked, onCheckedChange = onCheckedChange) },
        onClick = { onCheckedChange(!checked) },
    )
}
