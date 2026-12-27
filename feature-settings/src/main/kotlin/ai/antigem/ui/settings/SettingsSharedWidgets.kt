package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsLoadingRow
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource

/** Shared muted helper caption used across settings screens and engine panels. */
@Composable
internal fun Hint(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = AgclioDesign.typography.rowSubtitle,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier,
    )
}

/** Shared inline progress indicator for plugin and marketplace lifecycle actions. */
@Composable
internal fun PluginActionProgress(action: String) {
    DsLoadingRow(
        when (action) {
            "install" -> stringResource(R.string.claude_settings_screen_installing)
            "uninstall", "remove", "marketplace-remove" -> stringResource(R.string.claude_settings_screen_removing)
            "enable" -> stringResource(R.string.claude_settings_screen_enabling)
            "disable" -> stringResource(R.string.claude_settings_screen_disabling)
            "update", "marketplace-update" -> stringResource(R.string.claude_settings_screen_updating)
            else -> stringResource(R.string.claude_settings_screen_working)
        }
    )
}
