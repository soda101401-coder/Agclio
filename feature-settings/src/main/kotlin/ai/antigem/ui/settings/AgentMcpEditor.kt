package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.ui.designsystem.DsTextField
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import ai.antigem.ui.designsystem.DsSegmentedContent

internal data class McpDraft(
    val name: String = "",
    val remote: Boolean = true,
    val url: String = "",
    val headers: String = "",
    val command: String = "",
    val env: String = "",
    val isNew: Boolean = true,
    val disabled: Boolean? = null
)

internal fun splitMcpCommand(text: String): List<String> {
    val out = mutableListOf<String>()
    val cur = StringBuilder()
    var quote: Char? = null
    for (c in text.trim()) {
        when {
            quote != null && c == quote -> quote = null
            quote == null && (c == '"' || c == '\'') -> quote = c
            quote == null && c.isWhitespace() -> if (cur.isNotEmpty()) { out.add(cur.toString()); cur.setLength(0) }
            else -> cur.append(c)
        }
    }
    if (cur.isNotEmpty()) out.add(cur.toString())
    return out
}

@Composable
internal fun AgentMcpServerEditor(initial: McpDraft, serverHint: String, onDismiss: () -> Unit, onSave: (McpDraft, () -> Unit) -> Unit) {
    var d by remember { mutableStateOf(initial) }
    var saving by remember { mutableStateOf(false) }
    val nameOk = Regex("^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$").matches(d.name.trim())
    val ok = nameOk && if (d.remote) d.url.trim().let { it.startsWith("http://") || it.startsWith("https://") } else splitMcpCommand(d.command).isNotEmpty()
    SettingsEditor(
        title = if (initial.isNew) stringResource(R.string.codex_mcp_page_add_an_mcp_server) else stringResource(R.string.claude_providers_page_edit, initial.name.toString()),
        canSave = ok && !saving,
        onSave = { saving = true; onSave(d) { saving = false } },
        onBack = { if (!saving) onDismiss() }
    ) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            DsTextField(
                value = d.name,
                onValueChange = { d = d.copy(name = it) },
                label = stringResource(R.string.browser_screen_name),
                enabled = initial.isNew,
                isError = d.name.isNotBlank() && !nameOk,
                modifier = Modifier.fillMaxWidth(),
                placeholder = "例如 filesystem 或 github",
                colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor())
            )
            SettingsSegments(listOf(
                true to stringResource(R.string.codex_mcp_page_remote_http),
                false to stringResource(R.string.codex_mcp_page_local_command)), d.remote, { d = d.copy(remote = it) })
            d.disabled?.let { disabled ->
                ai.antigem.ui.designsystem.DsSettingsRow(
                    title = "配置中启用", subtitle = "与当前连接状态独立，重启后仍生效",
                    trailing = { ai.antigem.ui.designsystem.DsSwitch(checked = !disabled,
                        enabled = !saving, onCheckedChange = { d = d.copy(disabled = !it) }) }
                )
            }
            DsSegmentedContent(
                selected = d.remote,
                indexOf = { if (it) 0 else 1 },
                modifier = Modifier.fillMaxWidth(),
                label = "agent_mcp_transport"
            ) { isRemote ->
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    if (isRemote) {
                        DsTextField(
                            value = d.url,
                            onValueChange = { d = d.copy(url = it) },
                            label = "URL",
                            placeholder = "https://example.com/mcp",
                            modifier = Modifier.fillMaxWidth()
                        )
                        DsTextField(
                            value = d.headers,
                            onValueChange = { d = d.copy(headers = it) },
                            label = stringResource(R.string.codex_mcp_page_headers_one_per_line_name_value),
                            singleLine = false,
                            minLines = 2,
                            modifier = Modifier.fillMaxWidth(),
                            placeholder = "Authorization: Bearer ...",
                            colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor())
                        )
                    } else {
                        DsTextField(
                            value = d.command,
                            onValueChange = { d = d.copy(command = it) },
                            label = stringResource(R.string.agy_cloud_ui_command),
                            placeholder = "npx -y @modelcontextprotocol/server-filesystem ~/projects",
                            modifier = Modifier.fillMaxWidth()
                        )
                        DsTextField(
                            value = d.env,
                            onValueChange = { d = d.copy(env = it) },
                            label = stringResource(R.string.codex_mcp_page_environment_one_per_line_key_value),
                            singleLine = false,
                            minLines = 2,
                            modifier = Modifier.fillMaxWidth(),
                            placeholder = "API_KEY=your_value",
                            colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor())
                        )
                        Hint(serverHint)
                    }
                }
            }
        }
    }
}
