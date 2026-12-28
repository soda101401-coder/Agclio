package com.agclio.ui.settings

import com.agclio.core.resources.R
import com.agclio.data.agent.extensions.SharedMcpDefinition
import com.agclio.data.agent.extensions.SharedMcpManager
import com.agclio.data.agent.extensions.SharedMcpImportResult
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsSpacedColumn
import com.agclio.ui.designsystem.DsStatusTone
import androidx.compose.material3.Text
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsAdaptiveSlidingSelector
import com.agclio.ui.designsystem.DsSegmentOption
import com.agclio.ui.designsystem.DsSegmentedContent
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsSlidingSelectorStyle
import com.agclio.ui.designsystem.DsSwitch
import com.agclio.ui.designsystem.DsTextField
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.agclio.ui.designsystem.DsActionPair
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import com.agclio.ui.designsystem.DsTopBarIconButton
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsLoadingRow
import com.agclio.ui.designsystem.DsDisclosureHeader
import com.agclio.ui.designsystem.DsExpandableContent

internal data class McpDraft(
    val name: String = "",
    val remote: Boolean = true,
    val url: String = "",
    val headers: String = "",
    val command: String = "",
    val env: String = "",
    val isNew: Boolean = true,
    val disabled: Boolean? = null,
    val transport: String = "",
    val scope: String = "user"
)

private enum class McpInput { REMOTE, LOCAL }

private val MCP_NAME_REGEX = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,63}")

private fun isValidMcpName(name: String): Boolean = MCP_NAME_REGEX.matches(name.trim())

private fun McpDraft.toValidatedCandidate(): McpDraft? = takeIf {
    isValidMcpName(it.name) && if (it.remote) {
        val trimmedUrl = it.url.trim()
        trimmedUrl.startsWith("http://") || trimmedUrl.startsWith("https://")
    } else {
        !splitMcpCommand(it.command).firstOrNull().isNullOrBlank()
    }
}

@Composable
private fun mcpInputOptions(): List<DsSegmentOption<McpInput>> = listOf(
    DsSegmentOption(McpInput.REMOTE, stringResource(R.string.codex_mcp_page_remote_http)),
    DsSegmentOption(McpInput.LOCAL, stringResource(R.string.codex_mcp_page_local_command)),
)

@Composable
internal fun AgentMcpServerEditor(
    initial: McpDraft,
    serverHint: String,
    onDismiss: () -> Unit,
    onSave: (McpDraft, () -> Unit) -> Unit
) {
    var d by remember { mutableStateOf(initial) }
    var saving by remember { mutableStateOf(false) }
    var mode by remember { mutableStateOf(if (initial.remote) McpInput.REMOTE else McpInput.LOCAL) }
    val nameOk = isValidMcpName(d.name)
    val candidate = d.toValidatedCandidate()
    val modeOptions = mcpInputOptions()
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
                d = d.copy(remote = next == McpInput.REMOTE)
            },
            modeOptions = modeOptions,
            nameOk = nameOk,
            isNew = initial.isNew,
            saving = saving,
            serverHint = serverHint
        )
    }
}

@Composable
internal fun AgentMcpAddSheet(
    initial: McpDraft,
    serverHint: String,
    onDismiss: () -> Unit,
    subtitle: String? = null,
    error: String? = null,
    onSave: (McpDraft, () -> Unit) -> Unit
) {
    var draft by remember(initial) { mutableStateOf(initial) }
    var saving by remember(initial) { mutableStateOf(false) }
    var mode by remember(initial) { mutableStateOf(if (initial.remote) McpInput.REMOTE else McpInput.LOCAL) }
    val nameOk = isValidMcpName(draft.name)
    val candidate = draft.toValidatedCandidate()
    val modeOptions = mcpInputOptions()
    SettingsSheet(
        title = stringResource(R.string.codex_mcp_page_add_an_mcp_server),
        subtitle = subtitle,
        dismissible = !saving,
        onDismiss = { if (!saving) onDismiss() },
        leading = {
            DsTopBarIconButton(
                icon = DsRoundedIcons.Close,
                contentDescription = stringResource(R.string.accounts_ui_cancel),
                enabled = !saving,
                onClick = onDismiss
            )
        },
        headerActions = {
            DsTopBarIconButton(
                icon = DsRoundedIcons.Check,
                contentDescription = stringResource(R.string.claude_providers_page_save),
                enabled = candidate != null && !saving,
                onClick = {
                    if (candidate != null && !saving) {
                        saving = true
                        onSave(candidate) { saving = false }
                    }
                }
            )
        }
    ) {
        if (saving) DsLoadingRow(stringResource(R.string.agclio_agy_native_working))
        error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
        AgentMcpServerFormFields(
            d = draft,
            onDraftChange = { draft = it },
            mode = mode,
            onModeChange = { next ->
                mode = next
                draft = draft.copy(remote = next == McpInput.REMOTE)
            },
            modeOptions = modeOptions,
            nameOk = nameOk,
            isNew = true,
            saving = saving,
            serverHint = serverHint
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
    nameOk: Boolean,
    isNew: Boolean,
    saving: Boolean,
    serverHint: String
) {
    var advanced by remember(mode) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)) {
        DsAdaptiveSlidingSelector(
            style = DsSlidingSelectorStyle.HighContrast,
            options = modeOptions,
            selected = mode,
            onSelect = { next -> if (!saving) onModeChange(next) },
            enabled = !saving,
            modifier = Modifier.fillMaxWidth()
        )
        DsTextField(
            value = d.name,
            onValueChange = { onDraftChange(d.copy(name = it)) },
            label = stringResource(R.string.browser_screen_name),
            placeholder = "filesystem / github",
            enabled = isNew && !saving,
            isError = d.name.isNotBlank() && !nameOk,
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
            modifier = Modifier.fillMaxWidth()
        )
        d.disabled?.let { disabled ->
            DsSettingsRow(
                title = "启用",
                trailing = {
                    DsSwitch(
                        checked = !disabled,
                        enabled = !saving,
                        onCheckedChange = { onDraftChange(d.copy(disabled = !it)) }
                    )
                }
            )
        }
        DsSegmentedContent(
            selected = mode,
            indexOf = { it.ordinal },
            modifier = Modifier.fillMaxWidth(),
            label = "agent_mcp_transport"
        ) { channel ->
            val remote = channel == McpInput.REMOTE
            val details = if (remote) d.headers else d.env
            DsSpacedColumn(verticalSpacing = AgclioDesign.spacing.sm) {
                if (remote) {
                    DsTextField(
                        value = d.url,
                        onValueChange = { onDraftChange(d.copy(url = it)) },
                        label = "URL",
                        placeholder = "https://example.com/mcp",
                        enabled = !saving,
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Uri,
                            imeAction = ImeAction.Done
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )
                } else {
                    DsTextField(
                        value = d.command,
                        onValueChange = { onDraftChange(d.copy(command = it)) },
                        label = stringResource(R.string.agy_cloud_ui_command),
                        placeholder = "npx -y @modelcontextprotocol/server-filesystem ~/projects",
                        enabled = !saving,
                        singleLine = false,
                        minLines = 2,
                        maxLines = 4,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                DsDisclosureHeader(
                    title = stringResource(if (remote) R.string.extension_form_optional_auth else R.string.extension_form_optional_env),
                    expanded = advanced,
                    summary = if (details.isNotBlank()) stringResource(R.string.extension_form_configured) else null,
                    onToggle = { if (!saving) advanced = !advanced },
                    compact = true
                )
                DsExpandableContent(expanded = advanced) {
                    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                        DsTextField(
                            value = details,
                            onValueChange = { onDraftChange(if (remote) d.copy(headers = it) else d.copy(env = it)) },
                            label = stringResource(if (remote) R.string.codex_mcp_page_headers_one_per_line_name_value
                                else R.string.codex_mcp_page_environment_one_per_line_key_value),
                            singleLine = false,
                            minLines = 2,
                            modifier = Modifier.fillMaxWidth(),
                            placeholder = if (remote) "Authorization: Bearer ..." else "API_KEY=your_value",
                            enabled = !saving
                        )
                        if (!remote && serverHint.isNotBlank()) SettingsSectionFooter(serverHint)
                    }
                }
            }
        }
    }
}

/** Both shared + entrypoints use one import and confirmation. */
@Composable
internal fun SharedMcpAddContent(manager:SharedMcpManager,initial:McpDraft=McpDraft(),workspace:String?=null,
    onDismiss:()->Unit,onChanged:()->Unit,onBusyChanged:(Boolean)->Unit={}){
    val context=LocalContext.current;val scope=rememberCoroutineScope()
    var manual by remember(initial){mutableStateOf(initial!=McpDraft())}
    var d by remember(initial){mutableStateOf(initial)}
    var raw by remember{mutableStateOf("")};var visible by remember{mutableStateOf(false)}
    var showArgs by remember{mutableStateOf(false)};var busy by remember{mutableStateOf(false)}
    var result by remember{mutableStateOf<SharedMcpImportResult?>(null)}
    var failed by remember{mutableStateOf(false)}
    val nameOk = isValidMcpName(d.name)
    val parsed=remember(raw){parseSharedMcpImport(raw)}
    val manualEntry=remember(d){runCatching{
        require(nameOk)
        val def=if(d.remote){require(parseSharedMcpImport(d.url.trim())?.singleOrNull()?.url==d.url.trim());McpImportEntry(d.name.trim(),url=d.url.trim(),headers=requireNotNull(parseMcpFieldLines(d.headers,':')))}
        else{val command=splitMcpCommand(d.command);require(command.firstOrNull()?.isNotBlank()==true);McpImportEntry(d.name.trim(),command=command,env=requireNotNull(parseMcpFieldLines(d.env,'=')))};listOf(def)
    }.getOrNull()}
    val entries=if(manual)manualEntry else parsed
    val activation=rememberSharedMcpActivation(manager,entries?.all{it.remote}?:d.remote,workspace,initial,
        explicitDevice=entries?.any{!it.remote||requiresExplicitDeviceTargets(it.url)}==true)
    val done=result
    if(done!=null){
        done.completed.forEach{(name,receipt)->Text(name,style=MaterialTheme.typography.titleSmall);SettingsSectionFooter(receipt.receiptSummary(context))}
        if(done.conflict)DsHintBanner(stringResource(R.string.extension_import_duplicate),tone=DsStatusTone.WARNING)
        done.uncertain?.let{DsHintBanner(stringResource(R.string.extension_import_unknown,it),tone=DsStatusTone.WARNING)}
        if(done.notAttempted.isNotEmpty())SettingsSectionFooter(stringResource(R.string.extension_import_skipped,done.notAttempted.joinToString(", ")))
        DsButton(text=stringResource(R.string.browser_screen_dismiss),onClick=onDismiss,kind=DsButtonKind.PRIMARY);return
    }
    DsAdaptiveSlidingSelector(
        options = listOf(
            DsSegmentOption(false, stringResource(R.string.extension_import_paste)),
            DsSegmentOption(true, stringResource(R.string.extension_import_manual)),
        ),
        selected = manual,
        onSelect = { if (!busy) { manual = it; failed = false } },
        modifier = Modifier.fillMaxWidth()
    )
    if(manual){
        val modes = mcpInputOptions()
        AgentMcpServerFormFields(d,{if(!busy)d=it},if(d.remote)McpInput.REMOTE else McpInput.LOCAL,{if(!busy)d=d.copy(remote=it==McpInput.REMOTE)},modes,nameOk,true,busy,stringResource(R.string.shared_mcp_scope))
    }else{
        DsTextField(value=raw,onValueChange={if(!busy){raw=it.take(MCP_IMPORT_LIMIT+1);failed=false}},singleLine=false,minLines=3,maxLines=6,enabled=!busy,
            label=stringResource(R.string.extension_import_paste),placeholder="https://example.com/mcp / JSON",isError=raw.isNotBlank()&&parsed==null,
            visualTransformation=if(visible||!raw.trimStart().startsWith("{"))VisualTransformation.None else PasswordVisualTransformation(),modifier=Modifier.fillMaxWidth())
        if(raw.trimStart().startsWith("{"))DsButton(text=stringResource(if(visible)R.string.agclio_dsh_models_hide_key else R.string.agclio_dsh_models_show_key),onClick={visible=!visible},kind=DsButtonKind.TEXT,enabled=!busy)
        if(raw.isNotBlank()&&parsed==null)SettingsSectionFooter(stringResource(R.string.extension_import_invalid))
        if(parsed!=null&&raw.trimStart().startsWith("{"))SettingsSectionFooter(stringResource(R.string.extension_import_connection_only))
        parsed?.forEach{entry->
            Text(entry.name,style=MaterialTheme.typography.titleSmall)
            SettingsSectionFooter(if(entry.remote)entry.url.substringBefore('?') else stringResource(R.string.extension_import_command,entry.command.first(),entry.command.size-1))
            if(entry.headers.isNotEmpty()||entry.env.isNotEmpty())SettingsSectionFooter(stringResource(R.string.extension_import_credentials,entry.headers.size+entry.env.size))
            if(showArgs&&!entry.remote)Text(formatMcpCommand(entry.command),style=AgclioDesign.typography.codeInline)
        }
        if(parsed?.any{!it.remote}==true){DsDisclosureHeader(title=stringResource(R.string.extension_import_review_command),expanded=showArgs,onToggle={showArgs=!showArgs},compact=true);SettingsSectionFooter(stringResource(R.string.extension_import_security))}
    }
    SharedMcpScopePicker(activation,!busy)
    if(failed)DsHintBanner(stringResource(R.string.shared_mcp_failure),tone=DsStatusTone.DANGER)
    DsActionPair(secondaryLabel=stringResource(R.string.accounts_ui_cancel),primaryLabel=stringResource(R.string.shared_mcp_add_enable),
        onSecondary=onDismiss,secondaryEnabled=!busy,primaryEnabled=!busy&&!entries.isNullOrEmpty()&&activation.ready,primaryLoading=busy,onPrimary={
            val selected=entries?:return@DsActionPair;val pinned=activation.scope?:return@DsActionPair;val targets=activation.selected.toList();if(busy||targets.isEmpty())return@DsActionPair
            val definitions=selected.map{SharedMcpDefinition(name=it.name,url=it.url,command=it.command,headers=it.headers,env=it.env)}
            busy=true;onBusyChanged(true);failed=false;scope.launch{
                try{result=manager.importDefinitions(definitions,pinned,targets);raw="";d=McpDraft();onChanged()}
                catch(cancelled:CancellationException){throw cancelled}catch(_:Exception){failed=true;onChanged()}
                finally{busy=false;onBusyChanged(false)}
            }
        })
}
