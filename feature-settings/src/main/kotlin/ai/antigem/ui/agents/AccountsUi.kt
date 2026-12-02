package ai.antigem.ui.agents

import ai.antigem.core.resources.R
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.components.label
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.designsystem.DsContentDialog
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsRoundedIcons
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * Safely parses base64 data URIs ("data:image/jpeg;base64,...") into ByteArray for Coil,
 * or returns original string for standard HTTP/HTTPS URLs.
 */
fun parseProfileAvatarModel(profilePictureUrl: String?): Any? {
    if (profilePictureUrl.isNullOrBlank()) return null
    if (profilePictureUrl.startsWith("data:image/", ignoreCase = true)) {
        try {
            val commaIdx = profilePictureUrl.indexOf(',')
            if (commaIdx != -1) {
                val base64Part = profilePictureUrl.substring(commaIdx + 1).trim()
                return android.util.Base64.decode(base64Part, android.util.Base64.DEFAULT)
            }
        } catch (_: Exception) {}
    }
    return profilePictureUrl
}


private data class AccountOverviewItem(
    val entry: AgentStatusEntry,
    val identity: String?,
    val onManage: () -> Unit
)

/** Account overview only. Authentication, switching and logout belong to the existing account pages. */
@Composable
fun AccountsDialog(
    agy: AgentStatusEntry?,
    agyIdentity: String?,
    onAgySettings: () -> Unit,
    claude: AgentStatusEntry?,
    claudeIdentity: String?,
    onClaudeSettings: () -> Unit,
    codex: AgentStatusEntry?,
    codexIdentity: String?,
    onCodexSettings: () -> Unit,
    openCode: AgentStatusEntry?,
    openCodeIdentity: String?,
    onOpenCodeSettings: () -> Unit,
    onDismiss: () -> Unit
) {
    val items = listOfNotNull(
        agy?.let { AccountOverviewItem(it, agyIdentity, onAgySettings) },
        claude?.let { AccountOverviewItem(it, claudeIdentity, onClaudeSettings) },
        openCode?.let { AccountOverviewItem(it, openCodeIdentity, onOpenCodeSettings) },
        codex?.let { AccountOverviewItem(it, codexIdentity, onCodexSettings) }
    )
    DsContentDialog(onDismiss = onDismiss, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.accounts_ui_accounts), style = AntiGemDesign.typography.pageTitle,
                    modifier = Modifier.weight(1f))
                DsCircleIconButton(
                    icon = DsRoundedIcons.Close,
                    contentDescription = stringResource(R.string.accounts_ui_close),
                    onClick = onDismiss, size = 36.dp, iconSize = 18.dp
                )
            }
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                if (items.isNotEmpty()) {
                    DsGroupedCard {
                        Column {
                            items.forEachIndexed { index, item ->
                                if (index > 0) HorizontalDivider(Modifier.padding(start = 60.dp, end = 12.dp),
                                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                                AccountOverviewRow(item) {
                                    onDismiss()
                                    item.onManage()
                                }
                            }
                        }
                    }
                } else {
                    Text(stringResource(R.string.accounts_ui_no_agents), style = AntiGemDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun AccountOverviewRow(item: AccountOverviewItem, onClick: () -> Unit) {
    val entry = item.entry
    Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        AgentMark(entry.agent, size = 36.dp)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(entry.agent.label(), style = AntiGemDesign.typography.rowTitle,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(entry.label, style = AntiGemDesign.typography.rowSubtitle,
                color = entry.color, maxLines = 1, overflow = TextOverflow.Ellipsis)
            item.identity?.takeIf { it.isNotBlank() }?.let { identity ->
                Text(identity, style = AntiGemDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        DsButton(
            text = stringResource(if (entry.isSignedOut) R.string.claude_settings_screen_sign_in else R.string.accounts_ui_manage),
            kind = if (entry.isSignedOut) DsButtonKind.PRIMARY else DsButtonKind.TEXT,
            minHeight = 36.dp, onClick = onClick
        )
    }
}
