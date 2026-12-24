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
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsFormFieldRow
import ai.antigem.ui.designsystem.DsFormGroup
import ai.antigem.ui.designsystem.DsTopBarExpandCard
import ai.antigem.ui.designsystem.DsDisclosureHeader
import ai.antigem.ui.designsystem.DsExpandableContent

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
        McpInput.LOCAL -> d.takeIf { nameOk && !splitMcpCommand(it.command).firstOrNull().isNullOrBlank() }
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
        AgentMcpServerFormFields(
            d = d,
            onDraftChange = { d = it },
            mode = mode,
            onModeChange = { next ->
                mode = next
                if (next != McpInput.JSON) d = d.copy(remote = next == McpInput.REMOTE)
            },
            modeOptions = modeOptions,
            raw = raw,
            onRawChange = { raw = it },
            parsed = parsed,
            duplicate = duplicate,
            nameOk = nameOk,
            isNew = initial.isNew,
            saving = saving,
            serverHint = serverHint
        )
    }
}

@Composable
internal fun AgentMcpAddCard(
    expanded: Boolean,
    initial: McpDraft,
    serverHint: String,
    onDismiss: () -> Unit,
    sharedNames: List<String>? = null,
    subtitle: String? = null,
    sharedManager: ai.antigem.data.agent.extensions.SharedMcpManager? = null,
    sharedWorkspace: String? = null,
    onSaveShared: ((McpDraft, SharedMcpActivation, () -> Unit) -> Unit)? = null,
    onSave: ((McpDraft, () -> Unit) -> Unit)? = null
) {
    var d by remember(expanded, initial) { mutableStateOf(initial) }
    var saving by remember(expanded, initial) { mutableStateOf(false) }
    var mode by remember(expanded, initial) { mutableStateOf(if (initial.remote) McpInput.REMOTE else McpInput.LOCAL) }
    var raw by remember(expanded, initial) { mutableStateOf("") }
    val parsed = remember(raw) { parseSharedMcpDraft(raw) }
    val duplicate = parsed != null && sharedNames?.any { it.equals(parsed.name, ignoreCase = true) } == true
    val nameOk = Regex("^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$").matches(d.name.trim())
    val candidate = when (mode) {
        McpInput.JSON -> parsed?.takeIf { sharedNames != null && !duplicate }
            ?.let { McpDraft(name = it.name, url = it.url) }
        McpInput.REMOTE -> d.takeIf { nameOk && (it.url.trim().startsWith("http://") || it.url.trim().startsWith("https://")) }
        McpInput.LOCAL -> d.takeIf { nameOk && !splitMcpCommand(it.command).firstOrNull().isNullOrBlank() }
    }
    val modeOptions = buildList {
        add(DsSegmentOption(McpInput.REMOTE, stringResource(R.string.codex_mcp_page_remote_http)))
        add(DsSegmentOption(McpInput.LOCAL, stringResource(R.string.codex_mcp_page_local_command)))
        if (sharedNames != null) add(DsSegmentOption(McpInput.JSON, "JSON"))
    }
    val activation=if(sharedManager!=null&&expanded)rememberSharedMcpActivation(sharedManager,mode!=McpInput.LOCAL,sharedWorkspace,initial,
        explicitDevice=requiresExplicitDeviceTargets(candidate?.url.orEmpty()))else null
    DsTopBarExpandCard(
        expanded = expanded,
        title = stringResource(R.string.codex_mcp_page_add_an_mcp_server),
        subtitle = subtitle,
        label = "agent_mcp_add_card"
    ) {
        AgentMcpServerFormFields(
            d = d,
            onDraftChange = { d = it },
            mode = mode,
            onModeChange = { next ->
                mode = next
                if (next != McpInput.JSON) d = d.copy(remote = next == McpInput.REMOTE)
            },
            modeOptions = modeOptions,
            raw = raw,
            onRawChange = { raw = it },
            parsed = parsed,
            duplicate = duplicate,
            nameOk = nameOk,
            isNew = true,
            saving = saving,
            serverHint = serverHint
        )
        activation?.let { SharedMcpScopePicker(it,!saving) }
        DsActionPair(
            secondaryLabel = stringResource(R.string.accounts_ui_cancel),
            primaryLabel = stringResource(if(sharedManager==null)R.string.claude_providers_page_save else R.string.shared_mcp_add_enable),
            secondaryEnabled = !saving,
            primaryEnabled = candidate != null && !saving && (sharedManager==null || activation?.ready==true),
            primaryLoading = saving,
            onSecondary = { if (!saving) onDismiss() },
            onPrimary = {
                if (candidate != null && !saving) {
                    saving = true
                    if(activation!=null&&activation.ready&&onSaveShared!=null)onSaveShared(candidate,activation){saving=false}
                    else if(sharedManager==null&&onSave!=null)onSave(candidate){saving=false}
                    else saving=false
                }
            }
        )
    }
}

@Composable
private fun AgentMcpServerFormFields(
    d: McpDraft,
    onDraftChange: (McpDraft) -> Unit,
    mode: McpInput,
    onModeChange: (McpInput) -> Unit,
    modeOptions: List<DsSegmentOption<McpInput>>,
    raw: String,
    onRawChange: (String) -> Unit,
    parsed: SharedMcpDraft?,
    duplicate: Boolean,
    nameOk: Boolean,
    isNew: Boolean,
    saving: Boolean,
    serverHint: String
) {
    val importing = mode == McpInput.JSON
    var advanced by remember(mode){mutableStateOf(false)}
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)) {
            DsAdaptiveSlidingSelector(
                style = DsSlidingSelectorStyle.HighContrast,
                options = modeOptions,
                selected = mode,
                onSelect = { next -> if (!saving) onModeChange(next) },
                enabled = !saving,
                modifier = Modifier.fillMaxWidth()
            )
            DsFormGroup {
                DsFormFieldRow(
                    label = stringResource(R.string.browser_screen_name),
                    value = if (importing) parsed?.name.orEmpty() else d.name,
                    onValueChange = { if (!importing) onDraftChange(d.copy(name = it)) },
                    placeholder = if (importing) null else "例如 filesystem 或 github",
                    enabled = isNew && !importing,
                    isError = if (importing) duplicate else d.name.isNotBlank() && !nameOk,
                    showDivider = false
                )
            }
            d.disabled?.let { disabled ->
                DsSettingsGroup(1) {
                    DsSettingsRow(
                        title = "配置中启用",
                        trailing = {
                            DsSwitch(
                                checked = !disabled,
                                enabled = !saving,
                                onCheckedChange = { onDraftChange(d.copy(disabled = !it)) }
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
                                onValueChange = { onRawChange(it.take(MCP_DRAFT_LIMIT + 1)) },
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
                        }
                    }
                    McpInput.REMOTE -> Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)) {
                        DsFormGroup {
                            DsFormFieldRow(
                                label = "URL",
                                value = d.url,
                                onValueChange = { onDraftChange(d.copy(url = it)) },
                                placeholder = "https://example.com/mcp",
                                isUrl = true,
                                showDivider = false
                            )
                        }
                        DsDisclosureHeader(title=stringResource(R.string.extension_form_optional_auth),expanded=advanced,
                            summary=if(d.headers.isNotBlank())stringResource(R.string.extension_form_configured)else null,
                            onToggle={if(!saving)advanced=!advanced},compact=true)
                        DsExpandableContent(expanded=advanced){DsSettingsGroup(1){Box(Modifier.padding(AgclioDesign.spacing.cardPadding)){
                            DsTextField(value=d.headers,onValueChange={onDraftChange(d.copy(headers=it))},
                                label=stringResource(R.string.codex_mcp_page_headers_one_per_line_name_value),singleLine=false,minLines=2,
                                modifier=Modifier.fillMaxWidth(),placeholder="Authorization: Bearer ...",enabled=!saving)
                        }}}
                    }
                    McpInput.LOCAL -> Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)) {
                        DsFormGroup {
                            DsFormFieldRow(
                                label = stringResource(R.string.agy_cloud_ui_command),
                                value = d.command,
                                onValueChange = { onDraftChange(d.copy(command = it)) },
                                placeholder = "npx -y @modelcontextprotocol/server-filesystem ~/projects",
                                showDivider = false
                            )
                        }
                        DsDisclosureHeader(title=stringResource(R.string.extension_form_optional_env),expanded=advanced,
                            summary=if(d.env.isNotBlank())stringResource(R.string.extension_form_configured)else null,
                            onToggle={if(!saving)advanced=!advanced},compact=true)
                        DsExpandableContent(expanded=advanced){DsSettingsGroup(1){Column(modifier=Modifier.padding(AgclioDesign.spacing.cardPadding),verticalArrangement=Arrangement.spacedBy(AgclioDesign.spacing.sm)){
                            DsTextField(value=d.env,onValueChange={onDraftChange(d.copy(env=it))},label=stringResource(R.string.codex_mcp_page_environment_one_per_line_key_value),
                                singleLine=false,minLines=2,modifier=Modifier.fillMaxWidth(),placeholder="API_KEY=your_value",enabled=!saving)
                            Hint(serverHint)
                        }}}
                    }
                }
            }
        }
}
