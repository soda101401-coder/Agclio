package ai.antigem.ui.claude

import ai.antigem.core.resources.R
import ai.antigem.data.agent.claude.ClaudeMcpAddRequest
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsFormFieldRow
import ai.antigem.ui.designsystem.DsFormGroup
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsOptionRow
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSegmentedContent
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.DsTopBarExpandCard
import ai.antigem.ui.designsystem.LocalDsScrollToTop
import ai.antigem.ui.settings.SettingsContentCard
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp

@Composable
internal fun ClaudeAddMcpExpandCard(
    expanded: Boolean,
    initial: ClaudeMcpAddRequest,
    cwd: String?,
    error: String?,
    onDismiss: () -> Unit,
    onAdd: (ClaudeMcpAddRequest) -> Unit
) {
    val scrollToTop = LocalDsScrollToTop.current
    var lastInitial by remember { mutableStateOf(initial) }
    var name by remember { mutableStateOf(initial.name) }
    var transport by remember { mutableStateOf(initial.transport) }
    var scope by remember { mutableStateOf(initial.scope) }
    var command by remember { mutableStateOf((listOf(initial.command) + initial.args).filter { it.isNotBlank() }.joinToString(" ")) }
    var url by remember { mutableStateOf(initial.url) }
    var pairs by remember {
        mutableStateOf(
            if (initial.transport == "stdio") initial.env.entries.joinToString("\n") { "${it.key}=${it.value}" }
            else initial.headers.entries.joinToString("\n") { "${it.key}: ${it.value}" }
        )
    }

    LaunchedEffect(expanded, initial) {
        if (!expanded) return@LaunchedEffect
        val switchedWhileOpen = lastInitial != initial
        lastInitial = initial
        name = initial.name
        transport = initial.transport
        scope = initial.scope
        command = (listOf(initial.command) + initial.args).filter { it.isNotBlank() }.joinToString(" ")
        url = initial.url
        pairs = if (initial.transport == "stdio") {
            initial.env.entries.joinToString("\n") { "${it.key}=${it.value}" }
        } else {
            initial.headers.entries.joinToString("\n") { "${it.key}: ${it.value}" }
        }
        if (switchedWhileOpen) scrollToTop?.invoke()
    }

    val displayInitial = if (expanded) initial else lastInitial
    val transportOptions = remember {
        listOf(
            DsSegmentOption("stdio", "Stdio"),
            DsSegmentOption("http", "HTTP"),
            DsSegmentOption("sse", "SSE")
        )
    }
    val userScopeLabel = stringResource(R.string.claude_mcp_scope_user)
    val localScopeLabel = stringResource(R.string.claude_mcp_scope_local)
    val projectScopeLabel = stringResource(R.string.claude_mcp_scope_project)
    val scopeOptions = remember(cwd, userScopeLabel, localScopeLabel, projectScopeLabel) {
        listOf(
            DsSegmentOption("user", userScopeLabel),
            DsSegmentOption("local", localScopeLabel),
            DsSegmentOption("project", projectScopeLabel)
        ).filter { it.value == "user" || cwd != null }
    }
    val canSave = name.isNotBlank() && (if (transport == "stdio") command.isNotBlank() else url.isNotBlank())

    DsTopBarExpandCard(
        expanded = expanded,
        title = if (displayInitial.name.isBlank()) {
            stringResource(R.string.claude_settings_screen_add_mcp_server)
        } else {
            stringResource(R.string.claude_providers_page_add, displayInitial.name)
        },
        label = "claude_mcp_add_card"
    ) {
        error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }

        SettingsContentCard {
            Column(Modifier.fillMaxWidth()) {
                DsOptionRow(
                    title = stringResource(R.string.claude_settings_screen_transport),
                    options = transportOptions,
                    selected = transport,
                    onSelect = { transport = it }
                )
                if (scopeOptions.size > 1) {
                    DsHairlineDivider(Modifier.padding(horizontal = 16.dp))
                    DsOptionRow(
                        title = stringResource(R.string.claude_mcp_scope),
                        options = scopeOptions,
                        selected = scope,
                        onSelect = { scope = it }
                    )
                }
            }
        }

        DsSegmentedContent(
            selected = transport,
            indexOf = { when (it) { "stdio" -> 0; "http" -> 1; else -> 2 } },
            contentKey = { it == "stdio" },
            modifier = Modifier.fillMaxWidth(),
            label = "claude_mcp_transport"
        ) { selectedTransport ->
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
            ) {
                DsFormGroup {
                    DsFormFieldRow(
                        label = stringResource(R.string.browser_screen_name),
                        value = name,
                        onValueChange = { name = it.trim() },
                        placeholder = stringResource(R.string.claude_mcp_name_example),
                        imeAction = ImeAction.Next,
                        required = true,
                        showDivider = selectedTransport != "stdio"
                    )
                    if (selectedTransport != "stdio") {
                        DsFormFieldRow(
                            label = "URL",
                            value = url,
                            onValueChange = { url = it.trim() },
                            placeholder = "https://example.com/mcp",
                            isUrl = true,
                            imeAction = ImeAction.Next,
                            required = true,
                            showDivider = false
                        )
                    }
                }
                DsSettingsGroup(if (selectedTransport == "stdio") 2 else 1) { index ->
                    Box(Modifier.padding(AgclioDesign.spacing.cardPadding)) {
                        if (selectedTransport == "stdio" && index == 0) {
                            DsTextField(
                                value = command,
                                onValueChange = { command = it },
                                label = stringResource(R.string.claude_settings_screen_command_and_arguments),
                                placeholder = "npx -y @modelcontextprotocol/server-filesystem /sdcard",
                                singleLine = false,
                                modifier = Modifier.fillMaxWidth()
                            )
                        } else if (selectedTransport == "stdio") {
                            DsTextField(
                                value = pairs,
                                onValueChange = { pairs = it },
                                label = stringResource(R.string.claude_settings_screen_environment_key_value_per_line),
                                singleLine = false,
                                minLines = 2,
                                modifier = Modifier.fillMaxWidth(),
                                placeholder = "API_KEY=your_value"
                            )
                        } else {
                            DsTextField(
                                value = pairs,
                                onValueChange = { pairs = it },
                                label = stringResource(R.string.claude_settings_screen_headers_name_value_per_line),
                                singleLine = false,
                                minLines = 2,
                                modifier = Modifier.fillMaxWidth(),
                                placeholder = "Authorization: Bearer ..."
                            )
                        }
                    }
                }
            }
        }

        DsActionPair(
            secondaryLabel = stringResource(R.string.accounts_ui_cancel),
            primaryLabel = stringResource(R.string.browser_screen_add),
            onSecondary = onDismiss,
            primaryEnabled = canSave,
            onPrimary = submit@{
                if (!canSave) return@submit
                val parts = command.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
                val sep = if (transport == "stdio") "=" else ":"
                val map = pairs.lines().mapNotNull { line ->
                    val i = line.indexOf(sep)
                    if (i <= 0) null else line.substring(0, i).trim() to line.substring(i + 1).trim()
                }.toMap()
                onAdd(
                    ClaudeMcpAddRequest(
                        name = name,
                        scope = scope,
                        transport = transport,
                        command = parts.firstOrNull().orEmpty(),
                        args = parts.drop(1),
                        env = if (transport == "stdio") map else emptyMap(),
                        url = url,
                        headers = if (transport != "stdio") map else emptyMap(),
                        cwd = cwd.orEmpty()
                    )
                )
            }
        )
    }
}
