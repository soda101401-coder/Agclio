package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSegmentedContent
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource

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

private enum class McpInput { REMOTE, LOCAL, JSON }

@Composable
internal fun AgentMcpServerEditor(
    initial: McpDraft,
    serverHint: String,
    onDismiss: () -> Unit,
    sharedNames: List<String>? = null,
    onSave: (McpDraft, () -> Unit) -> Unit
) {
    var d by remember { mutableStateOf(initial) }
    var saving by remember { mutableStateOf(false) }
    var mode by remember { mutableStateOf(if (initial.remote) McpInput.REMOTE else McpInput.LOCAL) }
    var raw by remember { mutableStateOf("") }
    val importing = mode == McpInput.JSON
    val parsed = remember(raw) { parseSharedMcpDraft(raw) }
    val duplicate = parsed != null && sharedNames?.any { it.equals(parsed.name, ignoreCase = true) } == true
    val nameOk = Regex("^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$").matches(d.name.trim())
    val candidate = when (mode) {
        McpInput.JSON -> parsed?.takeIf { sharedNames != null && !duplicate }
            ?.let { McpDraft(name = it.name, url = it.url) }
        McpInput.REMOTE -> d.takeIf { nameOk && (it.url.trim().startsWith("http://") || it.url.trim().startsWith("https://")) }
        McpInput.LOCAL -> d.takeIf { nameOk && splitMcpCommand(it.command).isNotEmpty() }
    }
    val modeOptions = buildList {
        add(DsSegmentOption(McpInput.REMOTE, stringResource(R.string.codex_mcp_page_remote_http)))
        add(DsSegmentOption(McpInput.LOCAL, stringResource(R.string.codex_mcp_page_local_command)))
        if (sharedNames != null) add(DsSegmentOption(McpInput.JSON, "JSON"))
    }
    SettingsEditor(
        title = if (initial.isNew) stringResource(R.string.codex_mcp_page_add_an_mcp_server) else stringResource(R.string.claude_providers_page_edit, initial.name.toString()),
        canSave = candidate != null && !saving,
        onSave = {
            if (candidate != null && !saving) {
                saving = true
                onSave(candidate) { saving = false }
            }
        },
        onBack = { if (!saving) onDismiss() }
    ) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)) {
            DsAdaptiveSlidingSelector(
                style = DsSlidingSelectorStyle.HighContrast,
                options = modeOptions,
                selected = mode,
                onSelect = { next ->
                    if (!saving) {
                        mode = next
                        if (next != McpInput.JSON) d = d.copy(remote = next == McpInput.REMOTE)
                    }
                },
                enabled = !saving,
                modifier = Modifier.fillMaxWidth()
            )
            DsSettingsGroup(1) {
                Box(Modifier.padding(AgclioDesign.spacing.cardPadding)) {
                    DsTextField(
                        value = if (importing) parsed?.name.orEmpty() else d.name,
                        onValueChange = { if (!importing) d = d.copy(name = it) },
                        label = stringResource(R.string.browser_screen_name),
                        enabled = initial.isNew && !importing,
                        isError = if (importing) duplicate else d.name.isNotBlank() && !nameOk,
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = if (importing) null else "例如 filesystem 或 github"
                    )
                }
            }
            d.disabled?.let { disabled ->
                DsSettingsGroup(1) {
                    DsSettingsRow(
                        title = "配置中启用",
                        subtitle = "与当前连接状态独立，重启后仍生效",
                        trailing = {
                            DsSwitch(
                                checked = !disabled,
                                enabled = !saving,
                                onCheckedChange = { d = d.copy(disabled = !it) }
                            )
                        }
                    )
                }
            }
            DsSegmentedContent(
                selected = mode,
                indexOf = { it.ordinal },
                modifier = Modifier.fillMaxWidth(),
                label = "agent_mcp_transport"
            ) { channel ->
                when (channel) {
                    McpInput.JSON -> DsSettingsGroup(1) {
                        Column(
                            modifier = Modifier.padding(AgclioDesign.spacing.cardPadding),
                            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                        ) {
                            val error = when {
                                duplicate -> stringResource(R.string.shared_mcp_draft_duplicate)
                                raw.isNotEmpty() && parsed == null -> stringResource(R.string.shared_mcp_draft_invalid)
                                else -> null
                            }
                            DsTextField(
                                value = raw,
                                onValueChange = { raw = it.take(MCP_DRAFT_LIMIT + 1) },
                                enabled = !saving,
                                singleLine = false,
                                minLines = 3,
                                maxLines = 6,
                                label = stringResource(R.string.shared_mcp_draft_paste),
                                placeholder = MCP_DRAFT_EXAMPLE,
                                isError = error != null,
                                supportingText = error,
                                modifier = Modifier.fillMaxWidth()
                            )
                            if (parsed != null) Hint(stringResource(R.string.shared_mcp_draft_review, parsed.name, parsed.url))
                            Hint(stringResource(R.string.shared_mcp_draft_scope))
                        }
                    }
                    McpInput.REMOTE -> DsSettingsGroup(2) { index ->
                        Box(Modifier.padding(AgclioDesign.spacing.cardPadding)) {
                            if (index == 0) {
                                DsTextField(
                                    value = d.url,
                                    onValueChange = { d = d.copy(url = it) },
                                    label = "URL",
                                    placeholder = "https://example.com/mcp",
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            } else {
                                DsTextField(
                                    value = d.headers,
                                    onValueChange = { d = d.copy(headers = it) },
                                    label = stringResource(R.string.codex_mcp_page_headers_one_per_line_name_value),
                                    singleLine = false,
                                    minLines = 2,
                                    modifier = Modifier.fillMaxWidth(),
                                    placeholder = "Authorization: Bearer ..."
                                )
                            }
                        }
                    }
                    McpInput.LOCAL -> DsSettingsGroup(2) { index ->
                        if (index == 0) {
                            Box(Modifier.padding(AgclioDesign.spacing.cardPadding)) {
                                DsTextField(
                                    value = d.command,
                                    onValueChange = { d = d.copy(command = it) },
                                    label = stringResource(R.string.agy_cloud_ui_command),
                                    placeholder = "npx -y @modelcontextprotocol/server-filesystem ~/projects",
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        } else {
                            Column(
                                modifier = Modifier.padding(AgclioDesign.spacing.cardPadding),
                                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                            ) {
                                DsTextField(
                                    value = d.env,
                                    onValueChange = { d = d.copy(env = it) },
                                    label = stringResource(R.string.codex_mcp_page_environment_one_per_line_key_value),
                                    singleLine = false,
                                    minLines = 2,
                                    modifier = Modifier.fillMaxWidth(),
                                    placeholder = "API_KEY=your_value"
                                )
                                Hint(serverHint)
                            }
                        }
                    }
                }
            }
        }
    }
}
