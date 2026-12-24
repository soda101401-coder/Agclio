package ai.antigem.ui.cloud

import ai.antigem.ui.designsystem.LocalPageHeaderHeight
import ai.antigem.ui.designsystem.DsTopBar
import ai.antigem.ui.designsystem.DsPageFrame
import ai.antigem.ui.designsystem.DsIconKind
import ai.antigem.ui.designsystem.DsInsetDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.settings.SettingsDesign
import ai.antigem.ui.settings.SettingsSection
import ai.antigem.ui.settings.SettingsSectionFooter
import ai.antigem.ui.settings.SettingsSheet
import ai.antigem.ui.settings.AgentSettingAction
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.dsGroupedCanvasColor
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.components.WorkspacePickerRow
import androidx.compose.foundation.lazy.itemsIndexed
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsAnchoredChoiceMenu
import ai.antigem.ui.designsystem.DsChoiceMenuOption
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsCheckbox
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsInputDialog
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsSearchField
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ai.antigem.ui.designsystem.DsFullScreenDialog
import ai.antigem.data.agent.agy.AgyCloud
import exa.language_server_pb.RemoteResource
import kotlinx.coroutines.launch
import ai.antigem.ui.designsystem.DsSegmentedContent
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsExpandableContent
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalHapticFeedback
import java.util.Locale
import ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector
import ai.antigem.ui.designsystem.DsSegmentOption

private val subtleAlpha = 0.6f

@Composable
private fun subtle() = MaterialTheme.colorScheme.onSurface.copy(alpha = subtleAlpha)

/** Runs [onResume] when the app comes back to the front (e.g. from the browser after connecting a service). */
@Composable
internal fun OnAppResume(onResume: () -> Unit) {
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    val latest = androidx.compose.runtime.rememberUpdatedState(onResume)
    androidx.compose.runtime.DisposableEffect(owner) {
        var paused = false
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_PAUSE) paused = true
            else if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME && paused) {
                paused = false
                latest.value()
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
}

/**
 * Settings → Antigravity → Cloud agents: thin Rust V2 card backed by [ai.antigem.data.session.RustBridgeControlStore]
 * (`/api/v2/agy/cloud/projects`). Replaces the retired `AgyCloudSettingsCard`.
 */
@Composable
fun RustAgyCloudSettingsCard(modifier: Modifier = Modifier) {
    val enabled by ai.antigem.data.session.RustBridgeControlStore.agyCloudEnabled.collectAsStateWithLifecycle()
    val projects by ai.antigem.data.session.RustBridgeControlStore.agyCloudProjects.collectAsStateWithLifecycle()
    val loading by ai.antigem.data.session.RustBridgeControlStore.agyCloudLoading.collectAsStateWithLifecycle()
    val cloudError by ai.antigem.data.session.RustBridgeControlStore.agyCloudError.collectAsStateWithLifecycle()
    /** The projects dialog on screen: its tab (0 projects, 1 connections), or null. */
    var dialogTab by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(enabled, dialogTab) {
        if (enabled && dialogTab == null) {
            ai.antigem.data.session.RustBridgeControlStore.refreshAgyCloudProjects()
        }
    }
    dialogTab?.let { CloudProjectsDialog(initialTab = it, onStartChatIn = null, onDismiss = { dialogTab = null }) }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.lg)) {
        SettingsSection(footer = stringResource(R.string.agclio_agent_cloud_scope)) {
            DsSettingsGroup(1) {
                DsSettingsRow(
                    title = stringResource(R.string.agy_cloud_ui_cloud_agents),
                    icon = DsRoundedIcons.Cloud,
                    trailing = { DsSwitch(enabled, { ai.antigem.data.session.RustBridgeControlStore.setAgyCloudEnabled(it) }) },
                )
            }
        }
        if (enabled) {
            DsSettingsGroup(2) { index ->
                if (index == 0) {
                    DsSettingsRow(
                        title = stringResource(R.string.agy_cloud_ui_projects_and_repos),
                        icon = DsRoundedIcons.Cloud,
                        trailingText = when {
                            loading && projects.isEmpty() -> stringResource(R.string.agy_cloud_ui_loading)
                            cloudError != null && projects.isEmpty() -> stringResource(R.string.agy_cloud_ui_not_ready)
                            projects.size == 1 -> stringResource(R.string.agy_cloud_ui_one_project)
                            else -> stringResource(R.string.agy_cloud_ui_n_projects, projects.size)
                        },
                        showChevron = true,
                        onClick = { dialogTab = 0 },
                    )
                } else {
                    DsSettingsRow(
                        title = stringResource(R.string.agy_cloud_ui_connections_row),
                        icon = DsRoundedIcons.Link,
                        showChevron = true,
                        onClick = { dialogTab = 1 },
                    )
                }
            }
            cloudError?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
        }
    }
}

@Composable
private fun repoSummary(p: AgyCloud.CloudProject): String = when (p.repos.size) {
    0 -> stringResource(R.string.agy_cloud_ui_no_repos)
    1 -> p.repos[0].display_name.ifBlank { p.repos[0].resource_id }
    else -> "${p.repos[0].display_name.ifBlank { p.repos[0].resource_id }} +${p.repos.size - 1}"
}

// ------------------------------------------------------------------------------------------------ project chooser section

/**
 * The cloud part of the project chooser: the account's Antigravity cloud projects (chats run in Google's VM with the
 * project's repos), a new one, and managing them.
 */
@Composable
private fun repoSummaryV2(p: ai.antigem.data.session.AgyCloudProjectV2): String {
    val raw = p.repositoryUrl?.trim()?.takeIf { it.isNotEmpty() }
        ?: return stringResource(R.string.agy_cloud_ui_no_repos)
    return raw.removePrefix("https://github.com/").removeSuffix(".git").ifBlank { raw }
}

fun LazyListScope.cloudProjectsSection(
    projects: List<ai.antigem.data.session.AgyCloudProjectV2>,
    selectedId: String?,
    error: String?,
    onSelect: (String) -> Unit
) {
    item(key = "cloud_header") {
        DsSectionHeader(
            title = stringResource(R.string.agy_cloud_ui_cloud),
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
        )
    }
    if (error != null && projects.isEmpty()) {
        item(key = "cloud_error") {
            DsHintBanner(text = error, tone = DsStatusTone.DANGER,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp))
        }
    }
    itemsIndexed(projects, key = { _, project -> "cloud_" + project.id }) { index, project ->
        WorkspacePickerRow(
            title = project.name.ifBlank { stringResource(R.string.agy_cloud_ui_cloud) },
            description = repoSummaryV2(project),
            icon = DsRoundedIcons.Cloud,
            selected = project.id == selectedId,
            index = index,
            count = projects.size
        ) { onSelect(project.id) }
    }
}

// ------------------------------------------------------------------------------------------------ manage dialog

/**
 * Antigravity cloud agents: the cloud projects (repos, rename, delete, start a chat) and the connections the cloud
 * agent may use (GitHub, Google Drive, …; connected on antigravity.google.com).
 */
@Composable
fun CloudProjectsDialog(
    startWithCreate: Boolean = false,
    /** 0 = Projects, 1 = Connections. */
    initialTab: Int = 0,
    /** Starts a chat in a project; null (from Settings): manage only, no chat buttons. */
    onStartChatIn: ((String) -> Unit)? = null,
    onDismiss: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val uri = LocalUriHandler.current
    val projects by AgyCloud.projects.collectAsStateWithLifecycle()
    val loading by AgyCloud.loading.collectAsStateWithLifecycle()
    val error by AgyCloud.error.collectAsStateWithLifecycle()
    val owner by ai.antigem.data.local.LocalServerManager.agyHubPreviewStatus.collectAsStateWithLifecycle()
    val origin = AgyCloud.resourceOrigin()
    var tab by remember { mutableIntStateOf(initialTab) }
    var editor by remember(origin, owner.accountRevision) { mutableStateOf<EditorTarget?>(if (startWithCreate) EditorTarget.New else null) }
    var renaming by remember { mutableStateOf<AgyCloud.CloudProject?>(null) }
    var deleting by remember { mutableStateOf<AgyCloud.CloudProject?>(null) }
    /** A rename or delete that failed (shown here: the app's toasts are drawn under this dialog). */
    var actionError by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { AgyCloud.refreshProjects() }

    val background = dsGroupedCanvasColor()
    DsFullScreenDialog(onDismissRequest = onDismiss, systemBarSurfaceColor = background) {
        DsPageFrame(
            overlayHeader = true,
            containerColor = background,
            header = {
                DsTopBar(
                    title = stringResource(R.string.agy_cloud_ui_cloud_agents),
                    navigationIcon = DsIconKind.Close.vector,
                    navigationDescription = stringResource(R.string.accounts_ui_close),
                    onNavigateBack = onDismiss,
                    scrolled = false,
                    titleLeading = {
                        Icon(
                            DsRoundedIcons.Cloud,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                )
            }
        ) {
            Column(
                Modifier
                    .fillMaxSize()
                    .padding(top = LocalPageHeaderHeight.current)
                    .padding(horizontal = SettingsDesign.PageGutter, vertical = 10.dp)
            ) {
                DsAdaptiveSlidingSelector(
                    options = listOf(
                        DsSegmentOption(0, stringResource(R.string.agy_cloud_ui_projects)),
                        DsSegmentOption(1, stringResource(R.string.agy_cloud_ui_connections))
                    ),
                    selected = tab,
                    onSelect = { tab = it }
                )
                actionError?.let {
                    DsHintBanner(text = it, tone = DsStatusTone.DANGER, modifier = Modifier.padding(top = 8.dp),
                        actionLabel = "关闭", onAction = { actionError = null })
                }
                Spacer(Modifier.height(10.dp))
                DsSegmentedContent(
                    selected = tab,
                    indexOf = { it },
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    label = "agy_cloud_projects_tab"
                ) { selectedTab ->
                    if (selectedTab == 0) {
                        Column(Modifier.fillMaxSize()) {
                            DsButton(
                                text = stringResource(R.string.agy_cloud_ui_new_cloud_project),
                                onClick = { editor = EditorTarget.New },
                                kind = DsButtonKind.PRIMARY,
                                leadingIcon = DsRoundedIcons.Add
                            )
                            if (error != null) DsHintBanner(text = error!!, tone = DsStatusTone.DANGER, modifier = Modifier.padding(vertical = 6.dp))
                            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = 8.dp)) {
                                if (projects.isEmpty() && !loading && error == null) item {
                                    DsEmptyState(icon = DsRoundedIcons.Cloud, title = "暂无云项目")
                                }
                                items(projects, key = { it.id }) { p ->
                                    ProjectCard(
                                        p,
                                        onNewChat = onStartChatIn?.let { start -> { start(p.id) } },
                                        onRepos = { editor = EditorTarget.Repos(p) },
                                        onRename = { renaming = p },
                                        onDelete = { deleting = p }
                                    )
                                }
                            }
                        }
                    } else {
                        ConnectionsTab(Modifier.fillMaxSize())
                    }
                }
            }
        }
    }

    when (val e = editor) {
        EditorTarget.New -> CloudProjectEditor(
            title = stringResource(R.string.agy_cloud_ui_new_cloud_project),
            initialName = "",
            initialRepos = emptyList(),
            askName = true,
            confirm = "创建",
            origin = origin,
            onSave = { name, repos ->
                AgyCloud.createProject(name, repos, origin).map { id -> editor = null; onStartChatIn?.invoke(id) }
            },
            onDismiss = { editor = null }
        )
        is EditorTarget.Repos -> CloudProjectEditor(
            title = "项目资源 · "+e.project.name,
            initialName = e.project.name,
            initialRepos = e.project.repos,
            askName = false,
            confirm = "保存",
            origin = origin,
            onSave = { _, repos -> AgyCloud.setRemoteResources(e.project.id, e.project.repos, repos, origin).map { editor = null } },
            onDismiss = { editor = null }
        )
        null -> Unit
    }

    renaming?.let { p ->
        DsInputDialog(
            title = stringResource(R.string.agy_cloud_ui_rename_project),
            initialValue = p.name,
            confirmLabel = stringResource(R.string.agy_cloud_ui_rename),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            label = stringResource(R.string.browser_screen_name), placeholder = "输入名称",
            validator = { if (it.isNotBlank()) null else "输入名称" },
            onDismiss = { renaming = null },
            onConfirm = { name -> scope.launch {
                actionError = null
                AgyCloud.rename(p.id, name).onFailure { actionError = "无法重命名：${it.message ?: "未知错误"}" }
                renaming = null
            } },
        )
    }

    deleting?.let { p ->
        DsConfirmDialog(
            title = stringResource(R.string.claude_settings_screen_delete, p.name.toString()),
            message = stringResource(R.string.agy_cloud_ui_the_cloud_project_and_its_cloud_chats),
            confirmLabel = stringResource(R.string.browser_screen_delete),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onDismiss = { deleting = null },
            onConfirm = {
                scope.launch {
                    actionError = null
                    AgyCloud.deleteProject(p.id).onFailure { actionError = "无法删除：${it.message ?: "未知错误"}" }
                    deleting = null
                }
            }
        )
    }
}

private sealed class EditorTarget {
    data object New : EditorTarget()
    data class Repos(val project: AgyCloud.CloudProject) : EditorTarget()
}

@Composable
private fun ProjectCard(
    p: AgyCloud.CloudProject,
    onNewChat: (() -> Unit)?,
    onRepos: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit
) {
    var menu by remember { mutableStateOf(false) }
    DsGroupedCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(DsRoundedIcons.Cloud, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(p.name, style = AgclioDesign.typography.rowTitle, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Box {
                    DsIconButton(icon = DsRoundedIcons.More, label = stringResource(R.string.text_selection_more), iconSize = 18.dp, onClick = { menu = true })
                    DsAnchoredPopup(expanded = menu, onDismissRequest = { menu = false }) {
                        DsActionItem(text = { Text(stringResource(R.string.agy_cloud_ui_rename)) }, onClick = { menu = false; onRename() })
                        DsActionItem(text = { Text(stringResource(R.string.browser_screen_delete)) }, destructive = true, onClick = { menu = false; onDelete() })
                    }
                }
            }
            Spacer(Modifier.height(4.dp))
            if (p.repos.isEmpty()) Text(stringResource(R.string.agy_cloud_ui_no_repos_the_agent_starts_in_an), style = AgclioDesign.typography.rowSubtitle, color = subtle())
            p.repos.forEach { r ->
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 1.dp)) {
                    if (r.is_private) Icon(DsRoundedIcons.Lock, stringResource(R.string.agy_cloud_ui_private), tint = subtle(), modifier = Modifier.size(12.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(r.display_name.ifBlank { r.resource_id }, style = AgclioDesign.typography.codeInline)
                }
            }
        }
        DsHairlineDivider()
        if (onNewChat != null) {
            AgentSettingAction(stringResource(R.string.agy_cloud_ui_new_chat_here), DsRoundedIcons.Add, onClick = onNewChat)
            DsInsetDivider()
        }
        AgentSettingAction("项目资源", DsRoundedIcons.Cloud, onClick = onRepos)
    }
}

/** Native cloud resource providers and explicitly selected attachments. */
@Composable
private fun CloudProjectEditor(
    title: String,
    initialName: String,
    initialRepos: List<RemoteResource>,
    askName: Boolean,
    confirm: String,
    origin: AgyCloud.ResourceOrigin,
    onSave: suspend (String, List<RemoteResource>) -> Result<Unit>,
    onDismiss: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val uri = LocalUriHandler.current
    var name by remember { mutableStateOf(initialName) }
    var providers by remember(origin) { mutableStateOf<List<AgyCloud.ResourceProvider>?>(null) }
    var provider by remember(origin) { mutableStateOf<AgyCloud.ResourceProvider?>(null) }
    var menu by remember { mutableStateOf(false) }
    var available by remember(origin) { mutableStateOf<List<RemoteResource>?>(null) }
    // Store selections independently of the currently displayed provider.
    var picked by remember(origin) { mutableStateOf(initialRepos.associateBy(AgyCloud::resourceKey)) }
    var saving by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    var resourceReload by remember { mutableIntStateOf(0) }
    var providerError by remember { mutableStateOf<String?>(null) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var saveError by remember { mutableStateOf<String?>(null) }
    var search by remember { mutableStateOf("") }
    OnAppResume { reload++ }

    LaunchedEffect(origin, reload) {
        providers = null
        providerError = null
        AgyCloud.resourceProviders(origin).onSuccess { list ->
            providers = list
            provider = list.firstOrNull { it.type == provider?.type } ?: list.firstOrNull()
            resourceReload++
        }.onFailure { provider = null; available = null; providerError = "无法读取原生资源提供方。" }
    }
    LaunchedEffect(origin, provider, resourceReload) {
        available = null; loadError = null
        val selected = provider ?: return@LaunchedEffect
        AgyCloud.resources(origin, selected)
            .onSuccess { available = it }
            .onFailure { loadError = "此资源来源未获确认。可在官方云端页面连接账户或选择资源后刷新。" }
    }

    val canSave = !saving && (!askName || name.isNotBlank()) && AgyCloud.resourceOrigin() == origin
    SettingsSheet(
        title = title,
        onDismiss = { if (!saving) onDismiss() },
        scrollContent = false,
        footer = {
            DsActionPair(
                secondaryLabel = stringResource(R.string.accounts_ui_cancel),
                primaryLabel = if (saving) stringResource(R.string.claude_providers_page_saving) else confirm,
                onSecondary = { if (!saving) onDismiss() },
                onPrimary = {
                    if (!canSave) return@DsActionPair
                    saving = true
                    saveError = null
                    scope.launch {
                        try {
                            onSave(name, picked.values.toList()).onFailure {
                                saveError = "无法确认项目保存，请刷新项目后核对。"
                            }
                        } finally { saving = false }
                    }
                },
                primaryEnabled = canSave,
                secondaryEnabled = !saving,
                primaryLoading = saving
            )
        }
    ) {
        if (askName) {
            DsTextField(value = name, onValueChange = { name = it }, label = stringResource(R.string.agy_cloud_ui_project_name), modifier = Modifier.fillMaxWidth(), placeholder = "例如 my-project", colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor()))
            Spacer(Modifier.height(12.dp))
        }
        Text("已选择 "+picked.size+" 项资源 · 可跨资源来源选择", style = AgclioDesign.typography.rowTitle)
        if (picked.isNotEmpty()) {
            LazyColumn(Modifier.heightIn(max = 132.dp)) {
                items(picked.values.toList(), key = { AgyCloud.resourceKey(it).let { k -> k.type+":"+k.id } }) { r ->
                    val k = AgyCloud.resourceKey(r)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        DsCheckbox(checked = true, onCheckedChange = { if (!saving) picked = picked - k })
                        Text(r.display_name.ifBlank { r.resource_id }+" · "+r.type, modifier = Modifier.weight(1f), style = AgclioDesign.typography.rowSubtitle)
                    }
                }
            }
        }
        Box(Modifier.fillMaxWidth()) {
            DsSettingsRow(title = provider?.name ?: "资源来源", showChevron = true, onClick = { if (!saving) menu = true })
            DsAnchoredChoiceMenu(
                expanded = menu,
                options = providers.orEmpty().map { p -> DsChoiceMenuOption(id = p.name, label = p.name) },
                selectedId = provider?.name,
                onSelect = { name ->
                    providers?.firstOrNull { p -> p.name == name }?.let {
                        provider = it
                        search = ""
                    }
                },
                onDismissRequest = { menu = false },
            )
        }
        if (providerError != null || loadError != null) {
            DsHintBanner(text = providerError ?: loadError.orEmpty(), tone = DsStatusTone.WARNING)
            DsButton(text = "打开官方云端页面", kind = DsButtonKind.SECONDARY, onClick = { uri.openUri(AgyCloud.WEB_URL) })
        } else if (providers == null || provider != null && available == null) {
            DsLoadingRow(label = "读取原生资源…")
        } else if (providers?.isEmpty() == true) {
            Text("Hub 未返回资源提供方。")
        }
        DsSearchField(
            value = search,
            onValueChange = { search = it },
            placeholder = "搜索当前资源",
            clearDescription = stringResource(R.string.custom_system_prompt_dialog_clear),
            modifier = Modifier.fillMaxWidth()
        )
        val shown = available.orEmpty().filter { search.isBlank() ||
            it.display_name.contains(search, true) || it.resource_id.contains(search, true) }
        if (available != null && shown.isEmpty()) Text("未返回匹配资源。", style = AgclioDesign.typography.rowSubtitle)
        LazyColumn(Modifier.heightIn(max = 230.dp)) {
            items(shown, key = { AgyCloud.resourceKey(it).let { k -> k.type+":"+k.id } }) { r ->
                val k = AgyCloud.resourceKey(r)
                val checked = k in picked
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(AgclioDesign.radii.sm)).clickable(enabled = !saving) {
                    picked = if (checked) picked - k else picked + (k to r)
                }, verticalAlignment = Alignment.CenterVertically) {
                    DsCheckbox(checked = checked, onCheckedChange = { on ->
                        if (!saving) picked = if (on) picked + (k to r) else picked - k
                    })
                    Column(Modifier.weight(1f)) {
                        Text(r.display_name.ifBlank { r.resource_id }, style = AgclioDesign.typography.rowTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(r.type + if (r.is_private) " · 私有" else "", style = AgclioDesign.typography.rowSubtitle, color = subtle())
                    }
                }
            }
        }
        saveError?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
    }
}

/** The connections the cloud agent may use (GitHub, Google Drive, Docs, …): connected on antigravity.google.com. */
@Composable
private fun ConnectionsTab(modifier: Modifier) {
    val scope = rememberCoroutineScope()
    val uri = LocalUriHandler.current
    val owner by ai.antigem.data.local.LocalServerManager.agyHubPreviewStatus.collectAsStateWithLifecycle()
    val origin = AgyCloud.resourceOrigin()
    var plugins by remember(origin, owner.accountRevision) { mutableStateOf<List<AgyCloud.CloudPlugin>?>(null) }
    var error by remember(origin) { mutableStateOf<String?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    var disconnecting by remember(origin) { mutableStateOf<Pair<AgyCloud.CloudPlugin, AgyCloud.CloudConnection>?>(null) }
    var disconnectBusy by remember(origin) { mutableStateOf(false) }
    // back from a sign-in in the browser: show the new state
    var connecting by remember { mutableStateOf(false) }
    OnAppResume { if (connecting) { connecting = false; reload++ } }
    LaunchedEffect(origin, owner.accountRevision, reload) {
        plugins = null
        error = null
        AgyCloud.plugins().onSuccess {
            if (AgyCloud.resourceOrigin() == origin) plugins = it
        }.onFailure { error = "无法读取原生云端插件连接。" }
    }
    Column(modifier) {
        if (error != null) DsHintBanner(text = error!!, tone = DsStatusTone.DANGER)
        if (plugins == null && error == null) DsLoadingRow(label = "正在读取连接…")
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = 8.dp)) {
            items(plugins.orEmpty(), key = { it.id }) { p ->
                DsGroupedCard(modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(p.name, style = AgclioDesign.typography.rowTitle)
                        if (p.description.isNotBlank()) Text(p.description, style = AgclioDesign.typography.rowSubtitle, color = subtle())
                        if (p.connections.isEmpty()) Text("未返回可确认的账户连接", style = AgclioDesign.typography.rowSubtitle, color = subtle())
                        p.connections.forEach { connection ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(connection.account.ifBlank { "账户未提供" }, style = AgclioDesign.typography.rowTitle)
                                    Text(when {
                                        connection.connected -> "已连接"
                                        connection.expired -> "授权已过期"
                                        else -> "原生状态："+connection.state
                                    }, style = AgclioDesign.typography.rowSubtitle,
                                        color = if (connection.connected) ai.antigem.theme.AppColors.success else subtle())
                                }
                                if (connection.canDisconnect) DsButton(
                                    text = stringResource(R.string.agy_cloud_ui_disconnect), kind = DsButtonKind.TEXT,
                                    contentColor = MaterialTheme.colorScheme.error, enabled = !disconnectBusy,
                                    onClick = { disconnecting = p to connection })
                            }
                        }
                        DsButton(text = if (p.connected) "管理或添加连接" else stringResource(R.string.agy_cloud_ui_connect),
                            kind = DsButtonKind.SECONDARY, enabled = !disconnectBusy, onClick = {
                                error = null
                                scope.launch {
                                    AgyCloud.connectUrl(p.id, origin).onSuccess { url ->
                                        if (AgyCloud.resourceOrigin() == origin) {
                                            runCatching { uri.openUri(url) }.onSuccess { connecting = true }
                                                .onFailure { error = "无法打开官方授权页面" }
                                        }
                                    }.onFailure { error = "授权链接未获确认，请使用官方云端页面。" }
                                }
                            })
                    }
                }
            }
            item(key = "connections_footer") {
                SettingsSectionFooter(stringResource(R.string.agy_cloud_ui_connect_opens_antigravity_s_page_for_it))
            }
        }
    }
    disconnecting?.let { (plugin, connection) ->
        DsConfirmDialog(
            title = "断开 "+plugin.name,
            message = "仅断开 "+connection.account+" 的云端插件授权。使用此账户的云端任务可能受到影响。",
            confirmLabel = stringResource(R.string.agy_cloud_ui_disconnect),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true, confirmEnabled = !disconnectBusy,
            onDismiss = { disconnecting = null },
            onConfirm = {
                disconnecting = null
                disconnectBusy = true
                scope.launch {
                    try {
                        AgyCloud.disconnectPlugin(plugin, connection)
                            .onFailure { error = "断开结果未获确认，请刷新核对。" }
                        reload++
                    } finally { disconnectBusy = false }
                }
            }
        )
    }
}

// ------------------------------------------------------------------------------------------------ in a cloud chat

/** Inline iOS-aligned notice banner for a paused cloud VM with one-click resume, loading, error state, and haptics. */
@Composable
fun CloudEnvironmentPausedBanner(
    conversationId: String, modifier: Modifier = Modifier, surfaceLabel: String? = null,
    errorMessage: String? = null, onResumed: (() -> Unit)? = null
) {
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val envStates by AgyCloud.environmentStates.collectAsStateWithLifecycle()
    val envErrors by AgyCloud.environmentErrors.collectAsStateWithLifecycle()
    val isZh = (LocalConfiguration.current.locales[0]?.language ?: Locale.getDefault().language).startsWith("zh")
    val resuming = envStates[conversationId] == AgyCloud.CloudEnvironmentState.RESUMING
    val activeError = envErrors[conversationId] ?: errorMessage
    val baseTitle = if (isZh) "环境已暂停" else "Environment paused"
    val title = surfaceLabel?.takeIf { it.isNotBlank() }?.let { "$it · $baseTitle" } ?: baseTitle
    val actionLabel = if (resuming) (if (isZh) "正在恢复…" else "Resuming…") else (if (isZh) "恢复环境" else "Resume environment")
    DsGroupedCard(
        modifier = modifier,
        containerColor = dsGroupedCardColor(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(DsRoundedIcons.Warning, null, tint = AppColors.warning, modifier = Modifier.size(18.dp))
            Text(title, style = AgclioDesign.typography.rowTitle, color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
            DsButton(text = actionLabel, kind = DsButtonKind.PRIMARY, size = DsButtonSize.COMPACT,
                leadingIcon = DsRoundedIcons.Play, loading = resuming, enabled = !resuming && conversationId.isNotBlank(), minHeight = 34.dp,
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    scope.launch {
                        AgyCloud.resumeEnvironment(conversationId)
                            .onSuccess { onResumed?.invoke() }
                            .onFailure { haptic.performHapticFeedback(HapticFeedbackType.LongPress) }
                    }
                })
        }
        DsExpandableContent(expanded = !activeError.isNullOrBlank() && !resuming) {
            Text(activeError.orEmpty(), style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.error)
        }
    }
}

/** Above the message box of a cloud chat: paused-environment notice (when paused), project, web preview, run a command. */
@Composable
fun CloudChatStrip(
    projectName: String?, onProject: () -> Unit, onPreview: () -> Unit, onRunCommand: () -> Unit,
    modifier: Modifier = Modifier, conversationId: String? = null, environmentPaused: Boolean? = null,
    onEnvironmentResumed: (() -> Unit)? = null
) {
    val envStates by AgyCloud.environmentStates.collectAsStateWithLifecycle()
    val envState = conversationId?.let { envStates[it] }
    val showPaused = environmentPaused ?: (envState == AgyCloud.CloudEnvironmentState.PAUSED || envState == AgyCloud.CloudEnvironmentState.RESUMING)
    Column(modifier.fillMaxWidth()) {
        DsExpandableContent(expanded = showPaused && !conversationId.isNullOrBlank()) {
            CloudEnvironmentPausedBanner(conversationId.orEmpty(), Modifier.padding(horizontal = 12.dp, vertical = 4.dp), onResumed = onEnvironmentResumed)
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.weight(1f).heightIn(min = 44.dp).clip(RoundedCornerShape(50)).clickable(onClick = onProject).padding(horizontal = 6.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Icon(DsRoundedIcons.Cloud, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(5.dp))
                Text(projectName ?: stringResource(R.string.agy_cloud_ui_cloud), style = AgclioDesign.typography.rowSubtitle, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            StripChip(DsRoundedIcons.Eye, "预览", onPreview)
            StripChip(DsRoundedIcons.Terminal, "运行", onRunCommand)
        }
    }
}

@Composable
private fun StripChip(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, onClick: () -> Unit) {
    DsButton(
        text = label,
        onClick = onClick,
        kind = DsButtonKind.SECONDARY,
        leadingIcon = icon,
        minHeight = 36.dp
    )
}

/**
 * Runs a command in the cloud VM. The VM has no terminal for apps (Google refuses it), so the agent runs the command
 * and shows its output in the chat.
 */
@Composable
fun CloudRunCommandDialog(onRun: (String) -> Unit, onDismiss: () -> Unit) {
    var cmd by remember { mutableStateOf("") }
    val examples = listOf("git status", "npm run build", "npm test", "ls -la")
    DsConfirmDialog(
        title = stringResource(R.string.agy_cloud_ui_run_a_command_in_the_cloud_vm),
        confirmLabel = stringResource(R.string.agy_cloud_ui_run),
        dismissLabel = stringResource(R.string.accounts_ui_cancel),
        confirmEnabled = cmd.isNotBlank(),
        onConfirm = { onRun(cmd.trim()); onDismiss() },
        onDismiss = onDismiss
    ) {
        Column {
            DsTextField(
                value = cmd,
                onValueChange = { cmd = it },
                label = stringResource(R.string.agy_cloud_ui_command),
                singleLine = false,
                maxLines = 4,
                modifier = Modifier.fillMaxWidth(),
                placeholder = "输入要执行的命令",
                colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor())
            )
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                examples.take(3).forEach { e ->
                    DsButton(text = e, onClick = { cmd = e }, kind = DsButtonKind.SECONDARY, minHeight = 36.dp)
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(stringResource(R.string.agy_cloud_ui_the_agent_runs_it_and_the_output), style = AgclioDesign.typography.rowSubtitle, color = subtle())
        }
    }
}

/** The message that asks the cloud agent to run [command] as is. */
fun cloudRunCommandPrompt(command: String): String =
    "Run this command in the terminal exactly as written (in the project's folder) and show me its full output; " +
        "if it starts a server, keep it running in the background and tell me its port.\n\n```bash\n$command\n```"
