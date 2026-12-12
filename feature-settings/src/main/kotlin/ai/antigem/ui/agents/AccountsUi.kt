package ai.antigem.ui.agents

import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.label
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.settings.SettingsSheet
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsRoundedIcons
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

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
    dsh: AgentStatusEntry? = null,
    dshIdentity: String? = null,
    onDshSettings: () -> Unit = {},
    onDismiss: () -> Unit
) {
    val items = listOfNotNull(
        agy?.let { AccountOverviewItem(it, agyIdentity, onAgySettings) },
        claude?.let { AccountOverviewItem(it, claudeIdentity, onClaudeSettings) },
        openCode?.let { AccountOverviewItem(it, openCodeIdentity, onOpenCodeSettings) },
        codex?.let { AccountOverviewItem(it, codexIdentity, onCodexSettings) },
        dsh?.let { AccountOverviewItem(it, dshIdentity, onDshSettings) }
    )
    SettingsSheet(
        title = stringResource(R.string.accounts_ui_accounts),
        onDismiss = onDismiss
    ) {
        if (items.isNotEmpty()) {
            DsGroupedCard {
                Column {
                    items.forEachIndexed { index, item ->
                        if (index > 0) ai.antigem.ui.designsystem.DsHairlineDivider(Modifier.padding(start = 60.dp, end = 12.dp))
                        AccountOverviewRow(item) {
                            onDismiss()
                            item.onManage()
                        }
                    }
                }
            }
        } else {
            Text(
                stringResource(R.string.accounts_ui_no_agents),
                style = AgclioDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun AccountOverviewRow(item: AccountOverviewItem, onClick: () -> Unit) {
    val entry = item.entry
    val sub = listOfNotNull(entry.label.takeIf { it.isNotBlank() }, item.identity?.takeIf { it.isNotBlank() })
        .joinToString(" · ")
    DsSettingsRow(
        title = entry.agent.label(),
        subtitle = sub.ifBlank { null },
        leading = { AgentMark(entry.agent, size = 36.dp) },
        trailingText = stringResource(if (entry.isSignedOut) R.string.claude_settings_screen_sign_in else R.string.accounts_ui_manage),
        showChevron = true,
        onClick = onClick
    )
}
