package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.local.SharedTool
import ai.antigem.data.local.SharedTools
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.components.bouncyVerticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

@Composable
internal fun SharedToolsScreen(cardBg: Color) {
    val context = LocalContext.current
    val states by SharedTools.states.collectAsState()
    Column(Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.shared_tools_description), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        val groups = listOf(
            R.string.shared_tools_languages to listOf(SharedTool.NODE, SharedTool.PYTHON, SharedTool.BUN, SharedTool.GO, SharedTool.RUST, SharedTool.JAVA, SharedTool.UV),
            R.string.shared_tools_commands to listOf(SharedTool.GIT, SharedTool.RIPGREP, SharedTool.JQ, SharedTool.FD),
            R.string.shared_tools_build to listOf(SharedTool.GRADLE, SharedTool.CMAKE, SharedTool.NINJA),
            R.string.shared_tools_android to listOf(SharedTool.ANDROID_BUILD_TOOLS)
        )
        groups.forEach { (label, tools) ->
            DsSectionHeader(stringResource(label))
            if (label == R.string.shared_tools_android) {
                Text(stringResource(R.string.shared_tools_android_note), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            DsSettingsGroup(tools.size, containerColor = cardBg) { index ->
            val tool = tools[index]
            val state = states[tool]
            val version = SharedTools.version(context, tool)
            val busy = state?.running == true
            val action = when {
                busy -> stringResource(R.string.shared_tools_cancel)
                version == null -> stringResource(R.string.shared_tools_install)
                else -> stringResource(R.string.shared_tools_update, version)
            }
            DsSettingsRow(title = tool.title, subtitle = "${tool.source} · $action",
                icon = DsRoundedIcons.Download, enabled = SharedTools.supported(context), showChevron = false,
                onClick = { if (busy) SharedTools.cancel(tool) else SharedTools.install(context, tool) })
            }
        }
        SharedTool.entries.forEach { tool ->
            val state = states[tool]
            if (!state?.message.isNullOrBlank()) Text("${tool.title}: ${state?.message}",
                color = if (state?.failed == true) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall)
        }
        Text(stringResource(R.string.shared_tools_scope), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
