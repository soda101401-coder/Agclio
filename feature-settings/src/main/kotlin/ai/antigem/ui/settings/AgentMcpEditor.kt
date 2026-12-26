package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.agent.extensions.SharedMcpDefinition
import ai.antigem.data.agent.extensions.SharedMcpManager
import ai.antigem.data.agent.extensions.SharedMcpImportResult
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsSpacedColumn
import ai.antigem.ui.designsystem.DsStatusTone
import androidx.compose.material3.Text
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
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
import ai.antigem.ui.designsystem.DsTopBarIconButton
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsDisclosureHeader
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsOptionRow
import ai.antigem.ui.designsystem.LocalDsScrollToTop
import androidx.compose.ui.text.input.ImeAction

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

internal data class AgentMcpPreset(
    val name: String,
    val subtitle: String,
    val icon: androidx.compose.ui.graphics.vector.ImageVector,
    val draft: McpDraft
)

@Composable
internal fun rememberLocalAgentMcpPresets(
    terminalTitle: String = stringResource(R.string.shared_mcp_terminal),
    themeTitle: String = stringResource(R.string.shared_mcp_theme),
): List<AgentMcpPreset> {
    val context = LocalContext.current
    val deviceId = remember(context) {
        runCatching {
            android.provider.Settings.Secure.getString(
                context.contentResolver,
                android.provider.Settings.Secure.ANDROID_ID
            )
        }.getOrNull().orEmpty()
    }
    val deviceHeaders = if (deviceId.isNotBlank()) mapOf("X-Device-Id" to deviceId) else emptyMap()
    val bridge = ai.antigem.data.remote.AndroidLocalBridgeServer
    fun local(name: String, path: String): McpDraft {
        val port = bridge.instance.listeningPort() ?: bridge.instance.boundPort
        return McpDraft(
            name = name,
            remote = true,
            transport = "http",
            url = "http://127.0.0.1:$port$path",
            headers = formatMcpFieldLines(deviceHeaders, ": ")
        )
    }
    return listOf(
        AgentMcpPreset(terminalTitle, stringResource(R.string.codex_mcp_page_terminal_desc), DsRoundedIcons.Terminal, local("terminal_mcp", "/terminal")),
        AgentMcpPreset(themeTitle, stringResource(R.string.codex_mcp_page_themes_desc), DsRoundedIcons.Theme, local(bridge.THEME_MCP_NAME, "/theme")),
        AgentMcpPreset(stringResource(R.string.shared_mcp_web_preview), stringResource(R.string.codex_mcp_page_web_preview_desc), DsRoundedIcons.Globe, local(bridge.WEB_PREVIEW_MCP_NAME, "/web-preview")),
        AgentMcpPreset(
            "Stitch",
            stringResource(R.string.codex_mcp_page_stitch_desc),
            DsRoundedIcons.Palette,
            McpDraft(name = "stitch", remote = true, transport = "http", url = "https://stitch.googleapis.com/mcp", headers = "X-Goog-Api-Key: ")
        )
    )
}

@Composable
internal fun LocalAgentMcpPresetsSection(
    presets: List<AgentMcpPreset>,
    existingNames: Set<String>,
    busyNames: Set<String> = emptySet(),
    enabled: Boolean = true,
    onSelect: (McpDraft) -> Unit,
) {
    val context = LocalContext.current
    val bridge = ai.antigem.data.remote.AndroidLocalBridgeServer
    AgentMcpPresets(presets.map { p ->
        val name = p.draft.name
        val added = name.isNotBlank() && name in existingNames
        val busy = name in busyNames
        AgentMcpPresetUi(p.name, p.subtitle, p.icon, added, enabled && !added && !busy) {
            if (enabled && !added && !busy) {
                if (p.draft.url.startsWith("http://127.0.0.1:")) bridge.instance.start(context)
                onSelect(p.draft)
            }
        }
    })
}

private enum class McpInput { REMOTE, LOCAL }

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
    val nameOk=Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,63}").matches(d.name.trim())
    val candidate=d.takeIf{nameOk&&(if(it.remote)it.url.trim().startsWith("http://")||it.url.trim().startsWith("https://") else !splitMcpCommand(it.command).firstOrNull().isNullOrBlank())}
    val modeOptions=listOf(DsSegmentOption(McpInput.REMOTE,stringResource(R.string.codex_mcp_page_remote_http)),DsSegmentOption(McpInput.LOCAL,stringResource(R.string.codex_mcp_page_local_command)))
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
    val nameOk = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,63}").matches(draft.name.trim())
    val candidate = draft.takeIf {
        nameOk && if (it.remote) {
            it.url.trim().startsWith("http://") || it.url.trim().startsWith("https://")
        } else {
            !splitMcpCommand(it.command).firstOrNull().isNullOrBlank()
        }
    }
    val modeOptions = listOf(
        DsSegmentOption(McpInput.REMOTE, stringResource(R.string.codex_mcp_page_remote_http)),
        DsSegmentOption(McpInput.LOCAL, stringResource(R.string.codex_mcp_page_local_command))
    )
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
        DsFormFieldRow(
            label = stringResource(R.string.browser_screen_name),
            value = d.name,
            onValueChange = { onDraftChange(d.copy(name = it)) },
            placeholder = "filesystem / github",
            enabled = isNew && !saving,
            isError = d.name.isNotBlank() && !nameOk,
            required = true,
            showDivider = false
        )
        d.disabled?.let { disabled ->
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
                    DsFormFieldRow(
                        label = "URL",
                        value = d.url,
                        onValueChange = { onDraftChange(d.copy(url = it)) },
                        placeholder = "https://example.com/mcp",
                        enabled = !saving,
                        isUrl = true,
                        required = true,
                        showDivider = false
                    )
                } else {
                    DsFormFieldRow(
                        label = stringResource(R.string.agy_cloud_ui_command),
                        value = d.command,
                        onValueChange = { onDraftChange(d.copy(command = it)) },
                        placeholder = "npx -y @modelcontextprotocol/server-filesystem ~/projects",
                        enabled = !saving,
                        required = true,
                        showDivider = false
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
    val nameOk=Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,63}").matches(d.name.trim())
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
    if(manual){
        val modes=listOf(DsSegmentOption(McpInput.REMOTE,stringResource(R.string.codex_mcp_page_remote_http)),DsSegmentOption(McpInput.LOCAL,stringResource(R.string.codex_mcp_page_local_command)))
        AgentMcpServerFormFields(d,{if(!busy)d=it},if(d.remote)McpInput.REMOTE else McpInput.LOCAL,{if(!busy)d=d.copy(remote=it==McpInput.REMOTE)},modes,nameOk,true,busy,stringResource(R.string.shared_mcp_scope))
    }else{
        DsTextField(value=raw,onValueChange={if(!busy){raw=it.take(MCP_IMPORT_LIMIT+1);failed=false}},singleLine=false,minLines=3,maxLines=6,enabled=!busy,
            label=stringResource(R.string.extension_import_paste),placeholder="https://example.com/mcp / JSON",isError=raw.isNotBlank()&&parsed==null,
            visualTransformation=if(visible||!raw.trimStart().startsWith("{"))VisualTransformation.None else PasswordVisualTransformation(),modifier=Modifier.fillMaxWidth())
        if(raw.trimStart().startsWith("{"))DsButton(text=stringResource(if(visible)R.string.agclio_dsh_models_hide_key else R.string.agclio_dsh_models_show_key),onClick={visible=!visible},kind=DsButtonKind.TEXT,enabled=!busy)
        if(raw.isNotBlank()&&parsed==null)SettingsSectionFooter(stringResource(R.string.extension_import_invalid))
        parsed?.forEach{entry->
            Text(entry.name,style=MaterialTheme.typography.titleSmall)
            SettingsSectionFooter(if(entry.remote)entry.url.substringBefore('?') else stringResource(R.string.extension_import_command,entry.command.first(),entry.command.size-1))
            if(entry.headers.isNotEmpty()||entry.env.isNotEmpty())SettingsSectionFooter(stringResource(R.string.extension_import_credentials,entry.headers.size+entry.env.size))
            if(showArgs&&!entry.remote)Text(formatMcpCommand(entry.command),style=AgclioDesign.typography.codeInline)
        }
        if(parsed?.any{!it.remote}==true){DsDisclosureHeader(title=stringResource(R.string.extension_import_review_command),expanded=showArgs,onToggle={showArgs=!showArgs},compact=true);SettingsSectionFooter(stringResource(R.string.extension_import_security))}
    }
    DsButton(text=stringResource(if(manual)R.string.extension_import_paste else R.string.extension_import_manual),kind=DsButtonKind.TEXT,enabled=!busy,onClick={manual=!manual;failed=false})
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

@Composable
internal fun AgentMcpExpandCard(
    expanded: Boolean,
    initial: McpDraft?,
    serverHint: String,
    cardLabel: String,
    transportLabel: String,
    showRedactedHints: Boolean = false,
    error: String? = null,
    busy: Boolean = false,
    showEnabledToggle: Boolean = true,
    allowNameEdit: Boolean = false,
    transportOptions: List<DsSegmentOption<String>>? = null,
    scopeOptions: List<DsSegmentOption<String>> = emptyList(),
    namePattern: Regex = Regex("^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$"),
    titleOverride: String? = null,
    primaryAddLabel: String? = null,
    primaryEditLabel: String? = null,
    commandPlaceholder: String? = null,
    onDismiss: () -> Unit,
    onSave: (McpDraft, () -> Unit) -> Unit
) {
    var lastInitial by remember { mutableStateOf(initial ?: McpDraft()) }
    var d by remember { mutableStateOf((initial ?: McpDraft()).copy(disabled = initial?.disabled ?: false)) }
    var saving by remember { mutableStateOf(false) }
    val scrollToTop = LocalDsScrollToTop.current

    LaunchedEffect(expanded, initial) {
        if (!expanded || initial == null) return@LaunchedEffect
        val switchedWhileOpen = lastInitial != initial
        lastInitial = initial
        d = initial.copy(disabled = initial.disabled ?: false)
        saving = false
        if (switchedWhileOpen) scrollToTop?.invoke()
    }

    val effectiveBusy = saving || busy
    val displayInitial = if (expanded && initial != null) initial else lastInitial
    val nameOk = namePattern.matches(d.name.trim())
    val candidate = if (d.remote) {
        d.takeIf { nameOk && (it.url.trim().startsWith("http://") || it.url.trim().startsWith("https://")) }
    } else {
        d.takeIf { nameOk && !splitMcpCommand(it.command).firstOrNull().isNullOrBlank() }
    }
    val hasScopeRow = scopeOptions.size > 1
    val headerRows = buildList {
        add("transport")
        if (hasScopeRow) add("scope")
        add("name")
        if (showEnabledToggle) add("enabled")
    }
    val selectedTransportKey = d.transport.ifBlank { if (d.remote) "http" else "stdio" }

    DsTopBarExpandCard(
        expanded = expanded,
        title = titleOverride ?: if (displayInitial.isNew) stringResource(R.string.codex_mcp_page_add_an_mcp_server)
        else stringResource(R.string.claude_providers_page_edit, displayInitial.name),
        label = cardLabel
    ) {
        error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }

        DsSettingsGroup(headerRows.size) { index ->
            when (headerRows[index]) {
                "transport" -> if (transportOptions != null) {
                    DsOptionRow(
                        title = stringResource(R.string.ordinary_mcp_transport),
                        options = transportOptions,
                        selected = selectedTransportKey,
                        onSelect = { next ->
                            if (!effectiveBusy) d = d.copy(transport = next, remote = next != "stdio")
                        },
                        enabled = !effectiveBusy
                    )
                } else {
                    DsOptionRow(
                        title = stringResource(R.string.ordinary_mcp_transport),
                        options = listOf(
                            DsSegmentOption(true, stringResource(R.string.codex_mcp_page_remote_http)),
                            DsSegmentOption(false, stringResource(R.string.codex_mcp_page_local_command))
                        ),
                        selected = d.remote,
                        onSelect = { next -> if (!effectiveBusy) d = d.copy(remote = next) },
                        enabled = !effectiveBusy
                    )
                }
                "scope" -> DsOptionRow(
                    title = stringResource(R.string.claude_mcp_scope),
                    options = scopeOptions,
                    selected = d.scope,
                    onSelect = { next -> if (!effectiveBusy) d = d.copy(scope = next) },
                    enabled = !effectiveBusy
                )
                "name" -> DsFormFieldRow(
                    label = stringResource(R.string.browser_screen_name),
                    value = d.name,
                    onValueChange = { d = d.copy(name = it) },
                    placeholder = stringResource(R.string.codex_mcp_page_name_example),
                    enabled = (displayInitial.isNew || allowNameEdit) && !effectiveBusy,
                    isError = d.name.isNotBlank() && !nameOk,
                    isValid = d.name.isNotBlank() && nameOk,
                    required = true,
                    imeAction = ImeAction.Next,
                    showDivider = false
                )
                else -> {
                    val disabled = d.disabled ?: false
                    DsSettingsRow(
                        title = stringResource(R.string.codex_mcp_page_config_enabled),
                        subtitle = stringResource(R.string.codex_mcp_page_config_enabled_desc),
                        trailing = {
                            DsSwitch(
                                checked = !disabled,
                                enabled = !effectiveBusy,
                                onCheckedChange = { d = d.copy(disabled = !it) }
                            )
                        }
                    )
                }
            }
        }
        DsSegmentedContent(
            selected = d.remote,
            indexOf = { if (it) 0 else 1 },
            modifier = Modifier.fillMaxWidth(),
            label = transportLabel
        ) { isRemote ->
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
            ) {
                if (isRemote) {
                    DsFormGroup {
                        DsFormFieldRow(
                            label = "URL",
                            value = d.url,
                            onValueChange = { d = d.copy(url = it) },
                            placeholder = "https://example.com/mcp",
                            enabled = !effectiveBusy,
                            isUrl = true,
                            imeAction = ImeAction.Next,
                            required = true,
                            showDivider = false
                        )
                    }
                    val redactedHeaderCount = if (showRedactedHints) countRedactedLines(d.headers, ':') else 0
                    DsSettingsGroup(1) {
                        Column(
                            modifier = Modifier.padding(AgclioDesign.spacing.cardPadding),
                            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                        ) {
                            DsTextField(
                                value = d.headers,
                                onValueChange = { d = d.copy(headers = it) },
                                label = stringResource(R.string.codex_mcp_page_headers_one_per_line_name_value),
                                singleLine = false,
                                minLines = 2,
                                enabled = !effectiveBusy,
                                modifier = Modifier.fillMaxWidth(),
                                placeholder = "Authorization: Bearer ..."
                            )
                            if (redactedHeaderCount > 0) {
                                DsHintBanner(
                                    text = stringResource(
                                        R.string.open_code_mcp_redacted_headers_hint,
                                        redactedHeaderCount
                                    ),
                                    tone = DsStatusTone.NEUTRAL
                                )
                            }
                        }
                    }
                } else {
                    DsFormGroup {
                        DsFormFieldRow(
                            label = stringResource(R.string.agy_cloud_ui_command),
                            value = d.command,
                            onValueChange = { d = d.copy(command = it) },
                            placeholder = commandPlaceholder ?: "npx -y @modelcontextprotocol/server-filesystem ~/projects",
                            enabled = !effectiveBusy,
                            imeAction = ImeAction.Next,
                            required = true,
                            showDivider = false
                        )
                    }
                    DsSettingsGroup(1) {
                        Column(
                            modifier = Modifier.padding(AgclioDesign.spacing.cardPadding),
                            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                        ) {
                            val redactedEnvCount = if (showRedactedHints) countRedactedLines(d.env, '=') else 0
                            DsTextField(
                                value = d.env,
                                onValueChange = { d = d.copy(env = it) },
                                label = stringResource(R.string.codex_mcp_page_environment_one_per_line_key_value),
                                singleLine = false,
                                minLines = 2,
                                enabled = !effectiveBusy,
                                modifier = Modifier.fillMaxWidth(),
                                placeholder = "API_KEY=your_value"
                            )
                            if (redactedEnvCount > 0) {
                                DsHintBanner(
                                    text = stringResource(
                                        R.string.open_code_mcp_redacted_env_hint,
                                        redactedEnvCount
                                    ),
                                    tone = DsStatusTone.NEUTRAL
                                )
                            }
                            if (serverHint.isNotBlank()) {
                                Text(
                                    text = serverHint,
                                    style = AgclioDesign.typography.rowSubtitle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
        }
        DsActionPair(
            secondaryLabel = stringResource(R.string.accounts_ui_cancel),
            primaryLabel = if (displayInitial.isNew) {
                primaryAddLabel ?: stringResource(R.string.browser_screen_add)
            } else {
                primaryEditLabel ?: stringResource(R.string.claude_hooks_dialog_confirm)
            },
            onSecondary = { if (!effectiveBusy) onDismiss() },
            secondaryEnabled = !effectiveBusy,
            primaryEnabled = candidate != null && !effectiveBusy,
            primaryLoading = effectiveBusy,
            onPrimary = {
                if (candidate != null && !effectiveBusy) {
                    saving = true
                    onSave(candidate) { saving = false }
                }
            }
        )
    }
}

private fun countRedactedLines(raw: String, separator: Char): Int =
    raw.lineSequence().count { line ->
        val idx = line.indexOf(separator)
        idx > 0 && line.substring(idx + 1).trim() == "[REDACTED]"
    }
