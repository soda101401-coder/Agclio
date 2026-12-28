package com.agclio.ui.settings

import com.agclio.ui.designsystem.DsTopBarIconButton
import com.agclio.theme.rememberDsPopupTriggerState
import com.agclio.ui.designsystem.dsPopupMenuTrigger
import com.agclio.ui.designsystem.DsSwitch
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.DisposableEffect
import com.agclio.data.local.LocalSkillImportStage
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.material3.Icon
import com.agclio.ui.designsystem.DsActionItem
import com.agclio.ui.designsystem.DsAnchoredPopup
import androidx.compose.foundation.layout.Box

import com.agclio.ui.designsystem.DsRoundedIcons

import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsActionSearchField
import com.agclio.ui.designsystem.DsBottomSheet
import com.agclio.ui.designsystem.DsSheetActionRow
import com.agclio.ui.designsystem.DsSheetDivider
import com.agclio.ui.designsystem.DsSheetScrollColumn
import com.agclio.ui.designsystem.DsSettingsGroup
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsExpandableContent
import com.agclio.ui.designsystem.DsEmptyState
import com.agclio.ui.designsystem.DsEmptyStateKind

import com.agclio.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.key
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.agclio.data.skills.AgentSkillDto
import com.agclio.data.agent.agy.AgyNativePluginManager
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.local.RuntimeEnvironmentType
import com.agclio.data.preferences.AuthPreferences
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ensureActive
import com.agclio.data.skills.AgentSkillsClient
import com.agclio.data.skills.RepoSkillsInspectResponse
import com.agclio.domain.model.AgentKind
import com.agclio.ui.components.AppToastHelper
import com.agclio.ui.components.ChatToastType
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsActionPair
import com.agclio.ui.designsystem.DsGroupedCard
import com.agclio.ui.designsystem.dsStatusContentColor
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsCheckbox
import com.agclio.ui.designsystem.DsConfirmDialog
import com.agclio.ui.designsystem.DsHairlineDivider
import com.agclio.ui.designsystem.DsInsetDivider
import com.agclio.ui.designsystem.DsIconButton
import com.agclio.ui.designsystem.DsLoadingRow
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsStatusPill
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.designsystem.DsSearchField
import com.agclio.ui.designsystem.DsTextField
import kotlinx.coroutines.launch

private fun toast(msg: String, ok: Boolean = true) =
    AppToastHelper.showToast(msg, if (ok) ChatToastType.SUCCESS else ChatToastType.ERROR)

/** What the plugin formats a repository holds mean for [agent], when it has no skills to add. */
private fun pluginHintRes(agent: AgentKind?, kinds: List<String>): Int? {
    if (kinds.isEmpty()) return null
    return when (agent) {
        AgentKind.CLAUDE -> if ("claude-marketplace" in kinds) R.string.agent_skills_panel_marketplace_claude else null
        AgentKind.CODEX -> if ("codex-plugin" in kinds || "claude-marketplace" in kinds) R.string.agent_skills_panel_marketplace_generic else null
        AgentKind.AGY -> if ("agy-plugin" in kinds || "claude-plugin" in kinds || "claude-marketplace" in kinds) R.string.agent_skills_panel_repository_plugin else null
        AgentKind.OPENCODE, AgentKind.DSH, null -> null
    }
}

/**
 * The skills of one agent's own skills folder: add skills from a GitHub repository (pick which ones), update the
 * ones that came from GitHub, remove any. The same for every agent; only the folder differs (the bridge knows it).
 * Not scrollable itself: put it in a scrolling column.
 */
@Composable
fun AgentSkillsPanel(agent: AgentKind, accent: Color, onChanged: () -> Unit = {}) {
    AgentSkillsContent(agent, accent, showAdd = true, showInstalled = true, onChanged = onChanged)
}

@Composable
internal fun AgentSkillsContent(agent: AgentKind?, accent: Color, showAdd: Boolean, showInstalled: Boolean, inventoryRevision: Int = 0, onChanged: () -> Unit = {}, onBusyChanged: (Boolean) -> Unit = {}) {
    val context = LocalContext.current
    val runtime by remember(context) { RuntimeEnvironments.observeCurrent(context) }
        .collectAsStateWithLifecycle(initialValue = RuntimeEnvironments.current(context))
    val auth = remember(context) { AuthPreferences.getInstance(context) }
    val remote by remember(auth) { auth.observeRemoteMode() }.collectAsStateWithLifecycle(initialValue = AuthPreferences.currentRemoteMode)
    val endpoint by auth.agyBridgeHttpUrl.collectAsStateWithLifecycle(initialValue = AuthPreferences.currentBridgeHttpUrl)
    val target = remember(runtime.id, remote, endpoint) {
        AgentSkillsClient.Target(if (remote) null else runtime.id, if (remote) endpoint.trimEnd('/') else null)
    }
    val epoch = observedSettingsReadEpoch(context)
    val owner = remember(context, agent, target, epoch) { SkillsSettingsRead.owner(context, agent, target) }
    key(owner) {
        AgentSkillsScopedContent(agent,accent,showAdd,showInstalled,owner,inventoryRevision,onChanged,onBusyChanged)
    }
}

@Composable
private fun AgentSkillsScopedContent(agent: AgentKind?, accent: Color, showAdd: Boolean, showInstalled: Boolean,
    owner: SkillsSettingsRead.Owner,inventoryRevision:Int,onChanged:()->Unit,onBusyChanged:(Boolean)->Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val skillsTarget = owner.target
    var skillQuery by remember(agent) { mutableStateOf("") }
    val readState = settingsReadDisplay(SkillsSettingsRead.projection, owner)
    val skills = readState?.snapshot?.skills
    val dir = readState?.snapshot?.dir.orEmpty()
    val loadError = readState?.error?.let {
        if (AgentSkillsClient.isDiscoveryTimeout(it)) context.getString(R.string.agent_skills_panel_discovery_timed_out)
        else it.message ?: context.getString(R.string.agent_skills_panel_read_failed)
    }
    val loading = readState?.refreshing ?: true
    var requestedRevision by remember { mutableStateOf<Int?>(null) }
    val busy = remember { mutableStateMapOf<String, String>() } // skill id → update | remove
    var confirmRemove by remember { mutableStateOf<AgentSkillDto?>(null) }

    var source by remember { mutableStateOf("") }
    var inspecting by remember { mutableStateOf(false) }
    var found by remember { mutableStateOf<Pair<String, RepoSkillsInspectResponse>?>(null) }
    var findError by remember { mutableStateOf<String?>(null) }
    // a repository AntiGem can't add by itself: (source, why) for the "Set up with AI" dialog
    var aiSetup by remember { mutableStateOf<Pair<String, String?>?>(null) }
    val picked = remember { mutableStateMapOf<String, Boolean>() } // repository path → add it
    var installing by remember { mutableStateOf(false) }
    var localStage by remember{mutableStateOf<LocalSkillImportStage?>(null)}
    var fileOwner by remember{mutableStateOf<Pair<String,String>?>(null)}
    DisposableEffect(localStage){val captured=localStage;onDispose{captured?.close()}}
    fun inspectLocal(uri:android.net.Uri?,tree:Boolean){
        val owner=fileOwner;fileOwner=null
        if(uri==null||owner==null||inspecting||installing||skillsTarget.remoteUrl!=null)return
        inspecting=true;found=null;findError=null;source="";localStage=null;picked.clear()
        scope.launch{
            var stage:LocalSkillImportStage?=null
            try{
                val prepared=LocalSkillImportStage.stage(context,uri,tree,owner.first,owner.second)
                stage=prepared
                val res=AgentSkillsClient.inspectLocal(agent,prepared).getOrThrow();ensureActive()
                localStage=prepared;stage=null;found="" to res;res.skills.forEach{picked[it.path]=!it.exists}
            }catch(cancelled:CancellationException){throw cancelled}catch(_:Exception){findError=context.getString(R.string.extension_local_import_failed)}
            finally{stage?.close();inspecting=false}
        }
    }
    val documentPicker=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()){inspectLocal(it,false)}
    val directoryPicker=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()){inspectLocal(it,true)}
    fun captureLocalOwner():Boolean{
        val runtime=skillsTarget.runtimeId?:return false;if(skillsTarget.remoteUrl!=null||inspecting||installing)return false
        fileOwner=runtime to runCatching{LocalSkillImportStage.captureProfile(context)}.getOrElse{return false};return true
    }

    suspend fun reload(force: Boolean = true) {
        SkillsSettingsRead.refresh(context, owner, force)
    }
    LaunchedEffect(owner, inventoryRevision) {
        val force = requestedRevision != null && requestedRevision != inventoryRevision
        requestedRevision = inventoryRevision
        if (force || SkillsSettingsRead.projection.states.value[owner]?.snapshot == null) reload(force)
    }

    fun find() {
        val text = source.trim()
        if (text.isBlank() || inspecting || installing) return
        inspecting = true
        localStage=null
        found = null
        findError = null
        scope.launch {
            val result = AgentSkillsClient.inspect(agent, text, skillsTarget)
            ensureActive()
            inspecting = false
            if (source.trim() != text) return@launch
            result
                .onSuccess { res ->
                    found = text to res
                    picked.clear()
                    res.skills.forEach { picked[it.path] = !it.exists || it.sameSource }
                    // no skills, and no plugin this agent's Plugins page can take: an AI agent can set it up
                    if (res.skills.isEmpty() && pluginHintRes(agent, res.pluginKinds) == null) aiSetup = text to context.getString(R.string.agent_skills_panel_no_skills_reason)
                }
                .onFailure {
                    if (it is CancellationException) throw it
                    val why = it.message ?: context.getString(R.string.agent_skills_panel_repository_failed)
                    findError = why
                    // a typo in the link is fixed by hand; anything else (private repository, GitHub limits…) an agent may manage
                    if (!why.startsWith("Use owner/repo") && !why.startsWith("Invalid")) aiSetup = text to why
                }
        }
    }

    var addSheetOpen by remember(agent) { mutableStateOf(false) }
    var lastAutoSource by remember(agent){mutableStateOf("")}
    LaunchedEffect(addSheetOpen,source,inspecting,installing,showAdd,showInstalled){
        val text=source.trim();if(showAdd&&(!showInstalled||addSheetOpen)&&!inspecting&&!installing&&text!=lastAutoSource&&text.isNotEmpty()&&com.agclio.data.local.LocalSkillsService.validRepositorySource(text)){
            kotlinx.coroutines.delay(650)
            if(text==source.trim()&&!inspecting&&!installing){lastAutoSource=text;find()}
        }
    }
    val mutationInFlight = installing || busy.isNotEmpty()
    androidx.compose.runtime.SideEffect { onBusyChanged(mutationInFlight) }
    DisposableEffect(Unit) { onDispose { onBusyChanged(false) } }
    var expandedSkills by remember(agent) { mutableStateOf(setOf<String>()) }
    var dirExpanded by remember(agent) { mutableStateOf(false) }
    val hasTopBarHost = LocalSettingsTopBarActions.current != null
    if (showAdd && showInstalled && hasTopBarHost) {
        SettingsTopBarActions {
            DsTopBarIconButton(
                icon = DsRoundedIcons.Add,
                contentDescription = stringResource(R.string.extension_add_skill),
                onClick = { addSheetOpen = true },
            )
        }
    }
    if (showAdd && showInstalled && !hasTopBarHost) {
        DsGroupedCard {
            DsSettingsRow(
                title = stringResource(R.string.extension_add_skill),
                icon = DsRoundedIcons.Add,
                showChevron = true,
                onClick = { addSheetOpen = true }
            )
        }
    }
    if (showInstalled && dir.isNotBlank()) {
        DsGroupedCard {
            DsSettingsRow(
                title = stringResource(R.string.agent_skills_panel_directory),
                icon = DsRoundedIcons.Terminal,
                expanded = dirExpanded,
                onClick = { dirExpanded = !dirExpanded }
            )
            DsExpandableContent(expanded = dirExpanded) {
                SelectionContainer(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(
                            start = 54.dp,
                            end = AgclioDesign.spacing.screenHorizontal,
                            bottom = AgclioDesign.spacing.md
                        )
                ) {
                    Text(
                        text = dir,
                        style = AgclioDesign.typography.codeInline,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
    val addSkillBody: @Composable (inSheet: Boolean) -> Unit = { inSheet ->
    val insetMod = if (inSheet) Modifier.padding(horizontal = AgclioDesign.spacing.screenHorizontal) else Modifier
    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
        DsActionSearchField(
            value = source,
            onValueChange = {
                if (source.trim() != it.trim()) {
                    localStage=null
                    found = null
                    picked.clear()
                }
                source = it
                findError = null
            },
            placeholder = stringResource(R.string.agent_skills_panel_owner_repo_or_github_com_link),
            submitDescription = stringResource(R.string.agent_skills_panel_find),
            onSubmit = { lastAutoSource = source.trim(); find() },
            enabled = !installing,
            loading = inspecting,
            modifier = insetMod,
        )
        if (skillsTarget.remoteUrl == null && skillsTarget.runtimeId != null) {
            if (inSheet) {
                Column(Modifier.padding(top = AgclioDesign.spacing.xs)) {
                    DsSheetActionRow(
                        title = stringResource(R.string.extension_import_skill_file),
                        icon = DsRoundedIcons.File,
                        enabled = !inspecting && !installing,
                        onClick = {
                            if (captureLocalOwner()) documentPicker.launch(arrayOf("text/*", "application/octet-stream"))
                        }
                    )
                    DsSheetDivider()
                    DsSheetActionRow(
                        title = stringResource(R.string.extension_import_skill_folder),
                        icon = DsRoundedIcons.FolderOpen,
                        enabled = !inspecting && !installing,
                        onClick = { if (captureLocalOwner()) directoryPicker.launch(null) }
                    )
                }
            } else {
                DsSettingsRow(
                    title = stringResource(R.string.extension_import_skill_file),
                    icon = DsRoundedIcons.File,
                    showChevron = true,
                    enabled = !inspecting && !installing,
                    onClick = {
                        if (captureLocalOwner()) documentPicker.launch(arrayOf("text/*", "application/octet-stream"))
                    }
                )
                DsInsetDivider()
                DsSettingsRow(
                    title = stringResource(R.string.extension_import_skill_folder),
                    icon = DsRoundedIcons.FolderOpen,
                    showChevron = true,
                    enabled = !inspecting && !installing,
                    onClick = { if (captureLocalOwner()) directoryPicker.launch(null) }
                )
            }
        }
        if (inspecting || findError != null || found != null) {
        Column(insetMod, verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
        if (inspecting) DsLoadingRow(label = stringResource(R.string.agclio_skills_inspecting))
        findError?.let {
            DsHintBanner(text = it, tone = DsStatusTone.DANGER)
            if (agent != null) SetupWithAiLink(accent) { aiSetup = source.trim() to it }
        }

        found?.let { (inspectedSource, res) ->
            Spacer(Modifier.height(AgclioDesign.spacing.md))
            if (res.skills.isEmpty()) {
                val location = if(localStage!=null)stringResource(R.string.extension_import_skill_local)else res.repo + (if (res.subpath.isNotBlank()) "/${res.subpath}" else "")
                Text(stringResource(R.string.agent_skills_panel_repository_empty, location),
                    style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurface)
                pluginHintRes(agent, res.pluginKinds)?.let { Hint(stringResource(it), Modifier.padding(top = AgclioDesign.spacing.xs)) }
                if (agent != null) SetupWithAiLink(accent) { aiSetup = inspectedSource to context.getString(R.string.agent_skills_panel_no_skills_reason) }
            } else {
                val count = picked.values.count { it }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.agent_skills_panel_skill_in, res.skills.size.toString(), (if (res.skills.size == 1) "" else "s").toString(), res.repo.ifBlank{stringResource(R.string.extension_import_skill_local)}), style = AgclioDesign.typography.sectionTitle, modifier = Modifier.weight(1f))
                    if (res.skills.size > 1) DsButton(
                        text = if (count < res.skills.size) stringResource(R.string.claude_providers_page_select_all) else stringResource(R.string.open_code_settings_screen_select_none),
                        onClick = {
                            val all = count < res.skills.size
                            res.skills.forEach { picked[it.path] = all }
                        },
                        kind = DsButtonKind.TEXT,
                        enabled = !installing,
                        minHeight = 36.dp
                    )
                }
                res.skills.forEach { s ->
                    DsHairlineDivider(Modifier.padding(vertical = AgclioDesign.spacing.xs))
                    Row(verticalAlignment = Alignment.Top) {
                        DsCheckbox(
                            checked = picked[s.path] == true,
                            onCheckedChange = { picked[s.path] = it },
                            enabled = !installing
                        )
                        Column(Modifier.weight(1f).padding(top = AgclioDesign.spacing.md)) {
                            Text(s.name, style = AgclioDesign.typography.rowTitle)
                            if (s.description.isNotBlank()) Text(s.description, style = AgclioDesign.typography.rowSubtitle, maxLines = 3, overflow = TextOverflow.Ellipsis,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(s.path.ifBlank { stringResource(R.string.agent_skills_panel_whole_repository) } + if (s.id != s.path.substringAfterLast('/')) "  →  ${s.id}" else "",
                                style = AgclioDesign.typography.codeInline, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            when {
                                s.sameSource -> Text(stringResource(R.string.agent_skills_panel_already_added_adding_it_again_updates_it), style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                s.exists -> Text(stringResource(R.string.agent_skills_panel_a_different_skill_named_is_installed_and, s.id.toString()), style = AgclioDesign.typography.rowSubtitle, color = dsStatusContentColor(DsStatusTone.WARNING))
                            }
                        }
                    }
                }
                Spacer(Modifier.height(AgclioDesign.spacing.sm))
                DsActionPair(
                        secondaryLabel = stringResource(R.string.accounts_ui_cancel),
                        onSecondary = { found = null;localStage=null },
                        secondaryEnabled = !installing,
                        primaryLabel = if (installing) stringResource(R.string.agent_skills_panel_adding)
                            else if (count == 1) stringResource(R.string.agent_skills_panel_add_1_skill)
                            else stringResource(R.string.agent_skills_panel_add_skills, count.toString()),
                        onPrimary = submit@{
                            val paths = res.skills.filter { picked[it.path] == true }.map { it.path }
                            val staged=localStage
                            if (installing || (staged==null&&source.trim()!=inspectedSource) || paths.isEmpty()) return@submit
                            installing = true
                            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                val receipt=if(staged!=null)AgentSkillsClient.installLocal(agent,staged,paths,replace=true)else AgentSkillsClient.install(agent,inspectedSource,paths,replace=true,target=skillsTarget)
                                receipt.onSuccess { r ->
                                        val installed = r.installed.size
                                        val updated = r.replaced.size
                                        toast(if (updated > 0) {
                                            context.resources.getQuantityString(R.plurals.agent_skills_panel_added_replace_done, installed, installed, updated)
                                        } else {
                                            context.resources.getQuantityString(R.plurals.agent_skills_panel_added_done, installed, installed)
                                        })
                                        found = null
                                        localStage=null
                                        source = ""
                                        lastAutoSource=""
                                        addSheetOpen=false
                                        reload()
                                        onChanged()
                                    }
                                    .onFailure { e ->
                                    val reason = e.message ?: context.getString(R.string.agent_skills_panel_add_failed)
                                    toast(reason, ok = false)
                                    if(staged==null)aiSetup = inspectedSource to reason else {localStage=null;found=null}
                                }
                                installing = false
                            }
                        },
                        primaryEnabled = count > 0 && !installing,
                        primaryLoading = installing
                )
            }
        }
        }
        }
    }
    }
    if (showAdd && !showInstalled) {
        SettingsContentCard { addSkillBody(false) }
    }
    if (showAdd && showInstalled && addSheetOpen) {
        DsBottomSheet(
            title = stringResource(R.string.extension_add_skill),
            dismissible = !installing && !inspecting,
            onDismiss = { if (!installing&&!inspecting){addSheetOpen=false;if(localStage!=null){localStage=null;found=null}} }
        ) {
            DsSheetScrollColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .imePadding()
                    .padding(bottom = AgclioDesign.spacing.lg),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
            ) {
                addSkillBody(true)
            }
        }
    }

    // ---- the skills folder
    if (showInstalled) SettingsSection(
        title = skills?.let { stringResource(R.string.agent_skills_panel_your_skills_count, it.size) }
            ?: stringResource(R.string.agent_skills_panel_your_skills),
        footer = if (!skills.isNullOrEmpty()) stringResource(R.string.agent_skills_panel_new_chats_hint) else null,
    ) {
        if (!loading) loadError?.let {
            DsHintBanner(
                text = it,
                tone = DsStatusTone.DANGER
            )
        }
        val list = skills
        val query = skillQuery.trim()
        val visibleSkills = list.orEmpty().filter { it.name.contains(query, ignoreCase = true) }
        when {
            list == null && (loading || loadError == null) ->
                DsLoadingRow(label = stringResource(R.string.agclio_skills_loading))
            list != null && list.isEmpty() ->
                DsEmptyState(icon = DsRoundedIcons.Skills, title = stringResource(R.string.agent_skills_panel_empty))
            else -> {
                DsSearchField(
                    value = skillQuery,
                    onValueChange = { skillQuery = it },
                    placeholder = stringResource(R.string.settings_search_installed_skills),
                    clearDescription = stringResource(R.string.custom_system_prompt_dialog_clear),
                    modifier = Modifier.fillMaxWidth()
                )
                if (visibleSkills.isEmpty()) {
                    DsEmptyState(
                        icon = DsRoundedIcons.Skills,
                        title = stringResource(R.string.settings_search_no_skills),
                        kind = DsEmptyStateKind.SEARCH
                    )
                } else SettingsContentCard {
        for ((index, s) in visibleSkills.withIndex()) key(s.id) {
            if (index > 0) DsHairlineDivider()
            val op = busy[s.id]
            Column(Modifier.fillMaxWidth().padding(vertical = AgclioDesign.spacing.sm)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = s.name,
                                style = AgclioDesign.typography.rowTitle,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false)
                            )
                            val trustBadge = when (s.trust?.lowercase()) {
                                "local" -> R.string.agent_skills_panel_trust_local to DsStatusTone.NEUTRAL
                                "trusted" -> R.string.agent_skills_panel_trust_trusted to DsStatusTone.SUCCESS
                                "untrusted" -> R.string.agent_skills_panel_trust_untrusted to DsStatusTone.WARNING
                                else -> null
                            }
                            trustBadge?.let { (labelRes, tone) ->
                                DsStatusPill(label = stringResource(labelRes), tone = tone)
                            }
                        }
                        Text(
                            text = s.source?.repo ?: stringResource(if (s.kind == "plugin") R.string.agclio_agent_skill_installed else R.string.settings_local),
                            style = AgclioDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (op != null) {
                        DsLoadingRow(label = stringResource(
                            when (op) {
                                "update" -> R.string.claude_settings_screen_updating
                                "assign" -> R.string.shared_tools_working
                                else -> R.string.claude_settings_screen_removing
                            }
                        ))
                    } else {
                        Box {
                            val popupTrigger = rememberDsPopupTriggerState()
                            DsIconButton(
                                icon = DsRoundedIcons.More,
                                label = s.name,
                                onClick = { expandedSkills = expandedSkills + s.id },
                                modifier = Modifier.dsPopupMenuTrigger(expanded = s.id in expandedSkills, trigger = popupTrigger, onOpen = { expandedSkills = expandedSkills + s.id }),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            DsAnchoredPopup(
                                expanded = s.id in expandedSkills, trigger = popupTrigger,
                                onDismissRequest = { expandedSkills = expandedSkills - s.id },
                                fitContent = true
                            ) {
                                if (s.source != null && !s.shared) {
                                    DsActionItem(
                                        text = { Text(stringResource(R.string.agent_skills_panel_update_from_github)) },
                                        leadingIcon = { Icon(DsRoundedIcons.Refresh, null) },
                                        onClick = {
                                            expandedSkills = expandedSkills - s.id
                                            busy[s.id] = "update"
                                            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                                AgentSkillsClient.update(agent, s.id, skillsTarget)
                                                    .onSuccess { toast(context.getString(R.string.agent_skills_panel_updated, s.name)); reload(); onChanged() }
                                                    .onFailure { toast(it.message ?: context.getString(R.string.agent_skills_panel_update_failed, s.name), ok = false) }
                                                busy.remove(s.id)
                                            }
                                        }
                                    )
                                    DsHairlineDivider()
                                }
                                DsActionItem(
                                    text = { Text(stringResource(R.string.browser_screen_remove), color = dsStatusContentColor(DsStatusTone.DANGER)) },
                                    leadingIcon = { Icon(DsRoundedIcons.Delete, null, tint = dsStatusContentColor(DsStatusTone.DANGER)) },
                                    onClick = {
                                        expandedSkills = expandedSkills - s.id
                                        confirmRemove = s
                                    }
                                )
                            }
                        }
                    }
                }
                if (s.description.isNotBlank()) {
                    Text(
                        text = s.description,
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }
                val metaParts = buildList {
                    s.license?.takeIf { it.isNotBlank() }?.let {
                        add(stringResource(R.string.agent_skills_panel_meta_license, it))
                    }
                    s.compatibility?.takeIf { it.isNotBlank() }?.let {
                        add(stringResource(R.string.agent_skills_panel_meta_compatibility, it))
                    }
                    if (s.allowedTools.isNotEmpty()) {
                        add(stringResource(R.string.agent_skills_panel_meta_allowed_tools, s.allowedTools.joinToString(", ")))
                    }
                }
                if (metaParts.isNotEmpty()) {
                    Text(
                        text = metaParts.joinToString(" · "),
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
                if (s.validationWarnings.isNotEmpty()) {
                    DsHintBanner(
                        text = s.validationWarnings.joinToString(" · "),
                        tone = DsStatusTone.WARNING,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }
                if (agent == null) {
                    // The local Skills service does not support assigning to DSH; Wave 24 adds cross-client .agents/skills ("agents").
                    val agentTargets = AgentKind.entries.filter { skillsTarget.remoteUrl != null || it != AgentKind.DSH }
                    val includeAgentsDir = skillsTarget.remoteUrl == null || AgentSkillsClient.SHARED_AGENTS_TARGET_ID in s.assigned
                    val totalTargets = agentTargets.size + if (includeAgentsDir) 1 else 0
                    DsSettingsGroup(
                        count = totalTargets,
                        modifier = Modifier.padding(top = AgclioDesign.spacing.xs)
                    ) { idx ->
                        val isSharedAgentsDir = idx == agentTargets.size
                        val target = if (isSharedAgentsDir) null else agentTargets[idx]
                        val targetId = if (isSharedAgentsDir) AgentSkillsClient.SHARED_AGENTS_TARGET_ID else AgentSkillsClient.agentId(target)
                        val enabled = targetId in s.assigned
                        val label = when (target) {
                            AgentKind.CLAUDE -> "Claude Code"
                            AgentKind.CODEX -> "Codex"
                            AgentKind.AGY -> "Antigravity"
                            AgentKind.OPENCODE -> "OpenCode"
                            AgentKind.DSH -> "DeepSeek Harness"
                            null -> stringResource(R.string.agent_skills_panel_target_agents)
                        }
                        val toggleAssign: () -> Unit = {
                            if (busy[s.id] == null) {
                                busy[s.id] = "assign"
                                scope.launch {
                                    val result = if (target != null) {
                                        AgentSkillsClient.assignShared(target, s.id, !enabled, target = skillsTarget)
                                    } else {
                                        AgentSkillsClient.assignSharedById(targetId, s.id, !enabled, target = skillsTarget)
                                    }
                                    result
                                        .onSuccess { reload(); onChanged() }
                                        .onFailure { toast(it.message ?: context.getString(R.string.agent_skills_panel_assignment_failed), ok = false) }
                                    busy.remove(s.id)
                                }
                            }
                        }
                        DsSettingsRow(
                            title = label,
                            enabled = busy[s.id] == null,
                            trailing = {
                                DsSwitch(
                                    checked = enabled,
                                    enabled = busy[s.id] == null,
                                    onCheckedChange = { toggleAssign() }
                                )
                            },
                            onClick = toggleAssign
                        )
                    }
                }
            }
        }
                }
            }
        }
    }

    if (agent != null) aiSetup?.let { (src, why) -> SetupWithAiDialog(src, agent, why) { aiSetup = null } }

    confirmRemove?.let { s ->
        DsConfirmDialog(
            title = stringResource(R.string.claude_providers_page_remove, s.name.toString()),
            message = stringResource(
                if (s.source == null) R.string.agent_skills_panel_remove_unrestorable_body else R.string.agent_skills_panel_remove_body,
                s.path
            ),
            confirmLabel = stringResource(R.string.browser_screen_remove),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = {
                confirmRemove = null
                busy[s.id] = "remove"
                scope.launch {
                    AgentSkillsClient.remove(agent, s.id, skillsTarget)
                        .onSuccess { toast(context.getString(R.string.agent_skills_panel_removed, s.name)); reload(); onChanged() }
                        .onFailure { toast(it.message ?: context.getString(R.string.agent_skills_panel_remove_failed, s.name), ok = false) }
                    busy.remove(s.id)
                }
            },
            onDismiss = { confirmRemove = null },
            destructive = true
        )
    }
}

@Composable
internal fun AgentSkillsSubPage(agent: AgentKind?, accent: Color, title: String, addOnly: Boolean = false,
    manageOnly: Boolean = false, onDismiss: () -> Unit) {
    SettingsSubPage(title = title, onBack = onDismiss,
        titleLeading = if (agent != null) { @Composable { com.agclio.ui.components.AgentBrandLogo(agent, size = 24.dp) } } else null
    ) {
        AgentSkillsContent(agent, accent, showAdd = !manageOnly, showInstalled = !addOnly)
    }
}

/**
 * Install through the documented AGY CLI repository interface for local root URLs.
 * Local branch/subfolder installs stage the exact selection for the same native CLI.
 */
@Composable
fun AgyGitHubPluginDialog(accent: Color, onInstalled: () -> Unit, onDismiss: () -> Unit) {
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val context = LocalContext.current.applicationContext
    val manager = remember(context) { AgyNativePluginManager(context) }
    var source by remember { mutableStateOf("") }
    var installing by remember { mutableStateOf(false) }
    var output by remember { mutableStateOf<String?>(null) }
    var failed by remember { mutableStateOf(false) }
    fun install() {
        if (source.isBlank() || installing) return
        installing = true
        output = null
        val input = source.trim()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val result = if (AuthPreferences.isRemoteEndpoint()) {
                // Remote Go backend remains compatible.
                // Never retry a native request through another backend after dispatch.
                AgentSkillsClient.installAgyPlugin(input)
            } else {
                runCatching { manager.installRepository(input) }.onSuccess {
                    AgentSkillsClient.notifyChanged(AgentKind.AGY)
                }
            }
            result.onFailure { if (it is CancellationException) throw it }
                .onSuccess {
                    failed = false
                    output = it.ifBlank { resources.getString(R.string.agclio_agy_plugins_github_installed_result) }
                    toast(resources.getString(R.string.agclio_agy_plugins_github_installed_feedback))
                    onInstalled()
                }
                .onFailure {
                    failed = true
                    output = it.message ?: resources.getString(R.string.agclio_agy_plugins_github_install_failed)
                }
            installing = false
        }
    }
    val finished = output != null && !failed
    DsConfirmDialog(
        title = stringResource(R.string.agent_skills_panel_install_a_plugin_from_github),
        confirmLabel = if (finished) stringResource(R.string.browser_screen_done) else stringResource(R.string.claude_settings_screen_install),
        dismissLabel = stringResource(R.string.accounts_ui_cancel),
        onConfirm = { if (finished) onDismiss() else install() },
        onDismiss = { if (!installing) onDismiss() },
        confirmEnabled = finished || (source.isNotBlank() && !installing)
    ) {
        Column {
            Hint(stringResource(R.string.agclio_agy_plugins_github_repository_help))
            Spacer(Modifier.height(AgclioDesign.spacing.md))
            DsTextField(
                value = source,
                onValueChange = { source = it },
                singleLine = true,
                enabled = !installing,
                placeholder = stringResource(R.string.agent_skills_panel_owner_repo_or_github_com_link),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { install() }),
                modifier = Modifier.fillMaxWidth()
            )
            if (installing) DsLoadingRow(label = stringResource(R.string.agclio_skills_installing))
            output?.let {
                Spacer(Modifier.height(AgclioDesign.spacing.md))
                DsGroupedCard {
                    Text(it, style = AgclioDesign.typography.codeBlock,
                        color = if (failed) dsStatusContentColor(DsStatusTone.DANGER) else MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(AgclioDesign.spacing.sm).fillMaxWidth())
                }
            }
        }
    }
}
