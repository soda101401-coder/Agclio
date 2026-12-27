package ai.antigem.ui.chat

import androidx.compose.ui.res.stringResource
import ai.antigem.core.resources.R
import ai.antigem.ui.components.WorkspacePickerRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionHeader
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp

private const val CLAUDE_CLOUD_WEB_URL = "https://claude.ai/code"

/**
 * Official web entry for Claude Code Cloud (`claude.ai/code`) inside the Claude workspace picker.
 */
internal fun LazyListScope.claudeCloudWebSection(
    onOpened: () -> Unit,
) {
    item(key = "claude_cloud_web_header") {
        DsSectionHeader(
            title = stringResource(R.string.claude_cloud_header),
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
        )
    }
    item(key = "claude_cloud_web_entry") {
        val uriHandler = LocalUriHandler.current
        WorkspacePickerRow(
            title = stringResource(R.string.claude_cloud_web_title),
            description = stringResource(R.string.claude_cloud_web_description),
            icon = DsRoundedIcons.Cloud,
            selected = false,
            index = 0,
            count = 1,
        ) {
            runCatching { uriHandler.openUri(CLAUDE_CLOUD_WEB_URL) }
            onOpened()
        }
    }
}
