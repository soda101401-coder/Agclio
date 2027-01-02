package com.agclio.ui.cloud

import com.agclio.theme.rememberDsPopupTriggerState
import com.agclio.ui.designsystem.dsPopupMenuTrigger
import com.agclio.ui.designsystem.DsLoadingRow
import com.agclio.ui.designsystem.LocalPageHeaderHeight
import com.agclio.ui.designsystem.DsSpacedColumn
import com.agclio.ui.designsystem.DsTopBar
import com.agclio.ui.designsystem.DsPageFrame
import com.agclio.ui.designsystem.DsIconKind
import com.agclio.ui.designsystem.DsInsetDivider
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.settings.SettingsDesign
import com.agclio.ui.settings.SettingsSection
import com.agclio.ui.settings.AgentSettingAction
import com.agclio.ui.designsystem.DsEmptyState
import com.agclio.ui.designsystem.DsSettingsGroup
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.dsGroupedCanvasColor
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppColors
import com.agclio.ui.designsystem.dsGroupedCardColor
import com.agclio.ui.components.WorkspacePickerRow
import androidx.compose.foundation.lazy.itemsIndexed
import com.agclio.core.resources.R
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
import com.agclio.ui.designsystem.DsActionItem
import com.agclio.ui.designsystem.DsAnchoredPopup
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsGroupedCard
import com.agclio.ui.designsystem.DsConfirmDialog
import com.agclio.ui.designsystem.DsIconButton
import com.agclio.ui.designsystem.DsInputDialog
import com.agclio.ui.designsystem.DsSwitch
import com.agclio.ui.designsystem.DsTextField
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
import com.agclio.ui.designsystem.DsFullScreenDialog
import androidx.compose.runtime.rememberUpdatedState
import com.agclio.ui.designsystem.rememberDsFocusOverlayState
import com.agclio.data.agent.agy.AgyCloud
import kotlinx.coroutines.launch
import com.agclio.ui.designsystem.DsSegmentedContent
import com.agclio.ui.designsystem.DsButtonSize
import com.agclio.ui.designsystem.DsExpandableContent
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalHapticFeedback
import java.util.Locale
import com.agclio.ui.designsystem.DsAdaptiveSlidingSelector
import com.agclio.ui.designsystem.DsSegmentOption

private val subtleAlpha = 0.6f

@Composable
internal fun subtle() = MaterialTheme.colorScheme.onSurface.copy(alpha = subtleAlpha)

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
 * Settings → Antigravity → Cloud agents: thin Rust V2 card backed by [com.agclio.data.session.RustBridgeControlStore]
 * (`/api/v2/agy/cloud/projects`). Replaces the retired `AgyCloudSettingsCard`.
 */
@Composable
fun RustAgyCloudSettingsCard(modifier: Modifier = Modifier) {
    val enabled by com.agclio.data.session.RustBridgeControlStore.agyCloudEnabled.collectAsStateWithLifecycle()
    val projects by com.agclio.data.session.RustBridgeControlStore.agyCloudProjects.collectAsStateWithLifecycle()
    val loading by com.agclio.data.session.RustBridgeControlStore.agyCloudLoading.collectAsStateWithLifecycle()
    val cloudError by com.agclio.data.session.RustBridgeControlStore.agyCloudError.collectAsStateWithLifecycle()
    /** The projects dialog on screen: its tab (0 projects, 1 connections), or null. */
    var dialogTab by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(enabled) {
        if (enabled) {
            com.agclio.data.session.RustBridgeControlStore.refreshAgyCloudProjects(prepare = true)
        }
    }
    dialogTab?.let { CloudProjectsDialog(initialTab = it, onStartChatIn = null, onDismiss = { dialogTab = null }) }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.lg)) {
        SettingsSection(footer = stringResource(R.string.agclio_agent_cloud_scope)) {
            DsSettingsGroup(1) {
                DsSettingsRow(
                    title = stringResource(R.string.agy_cloud_ui_cloud_agents),
                    icon = DsRoundedIcons.Cloud,
                    trailing = { DsSwitch(enabled, AgyCloud::setEnabled) },
                )
            }
        }
        if (enabled) {
            DsSettingsGroup(2, dividerStartIndent = 54.dp) { index ->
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

// ------------------------------------------------------------------------------------------------ project chooser section

/**
 * The cloud part of the project chooser: the account's Antigravity cloud projects (chats run in Google's VM with the
 * project's repos), a new one, and managing them.
 */
@Composable
private fun repoSummaryV2(p: com.agclio.data.session.AgyCloudProjectV2): String {
    val raw = p.repositoryUrl?.trim()?.takeIf { it.isNotEmpty() }
        ?: return stringResource(R.string.agy_cloud_ui_no_repos)
    return raw.removePrefix("https://github.com/").removeSuffix(".git").ifBlank { raw }
}

fun LazyListScope.cloudProjectsSection(
    projects: List<com.agclio.data.session.AgyCloudProjectV2>,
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
    val projectRows by com.agclio.data.session.RustBridgeControlStore.agyCloudProjects.collectAsStateWithLifecycle()
    val loading by AgyCloud.loading.collectAsStateWithLifecycle()
    val error by AgyCloud.error.collectAsStateWithLifecycle()
    val owner by com.agclio.data.local.LocalServerManager.agyHubPreviewStatus.collectAsStateWithLifecycle()
    val origin = AgyCloud.projectOrigin()
    val projects = AgyCloud.projectRows(projectRows)
    var tab by remember { mutableIntStateOf(initialTab) }
    var editor by remember(origin, owner.accountRevision) { mutableStateOf<EditorTarget?>(if (startWithCreate) EditorTarget.New else null) }
    val createId = remember(editor) { java.util.UUID.randomUUID().toString() }
    var renaming by remember { mutableStateOf<AgyCloud.CloudProject?>(null) }
    var deleting by remember { mutableStateOf<AgyCloud.CloudProject?>(null) }
    /** A rename or delete that failed (shown here: the app's toasts are drawn under this dialog). */
    var actionError by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { AgyCloud.refreshProjects() }

    val background = dsGroupedCanvasColor()
    val focusMotion = rememberDsFocusOverlayState()
    val latestDismiss by rememberUpdatedState(onDismiss)
    val dismissWithMotion = { focusMotion.dismiss { latestDismiss() } }
    DsFullScreenDialog(
        onDismissRequest = { latestDismiss() },
        systemBarSurfaceColor = background,
        focusOverlayMotion = focusMotion,
    ) {
        DsPageFrame(
            focusOverlayMotion = focusMotion,
            overlayHeader = true,
            containerColor = background,
            header = {
                DsTopBar(
                    title = stringResource(R.string.agy_cloud_ui_cloud_agents),
                    navigationIcon = DsIconKind.Close.vector,
                    navigationDescription = stringResource(R.string.accounts_ui_close),
                    onNavigateBack = dismissWithMotion,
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
                        actionLabel = stringResource(R.string.accounts_ui_close), onAction = { actionError = null })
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
                                kind = DsButtonKind.SECONDARY,
                                leadingIcon = DsRoundedIcons.Add
                            )
                            if (error != null) DsHintBanner(text = error!!, tone = DsStatusTone.DANGER, modifier = Modifier.padding(vertical = 6.dp))
                            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = 8.dp)) {
                                if (projects.isEmpty() && loading && error == null) item {
                                    DsLoadingRow(label = stringResource(R.string.open_code_custom_provider_fetching))
                                }
                                if (projects.isEmpty() && !loading && error == null) item {
                                    DsEmptyState(icon = DsRoundedIcons.Cloud, title = stringResource(R.string.agy_cloud_empty_projects))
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
            confirm = stringResource(R.string.agy_cloud_create),
            origin = origin,
            onSave = { name, repos ->
                AgyCloud.createProject(name, repos, origin, createId).map { id -> editor = null; onStartChatIn?.invoke(id) }
            },
            onDismiss = { editor = null }
        )
        is EditorTarget.Repos -> CloudProjectEditor(
            title = stringResource(R.string.agy_cloud_project_resources_named, e.project.name),
            initialName = e.project.name,
            initialRepos = e.project.repos,
            askName = false,
            confirm = stringResource(R.string.agy_cloud_save),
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
                AgyCloud.rename(p.id, name, p.owner).onFailure { actionError = "无法重命名：${it.message ?: "未知错误"}" }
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
                    AgyCloud.deleteProject(p.id, p.owner).onFailure { actionError = "无法删除：${it.message ?: "未知错误"}" }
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
                    val popupTrigger = rememberDsPopupTriggerState()
                    var afterClose by remember { mutableStateOf<(() -> Unit)?>(null) }
                    DsIconButton(icon = DsRoundedIcons.More, label = stringResource(R.string.text_selection_more),
                        iconSize = 18.dp, onClick = { afterClose = null; menu = true },
                        modifier = Modifier.dsPopupMenuTrigger(expanded = menu, trigger = popupTrigger, onOpen = { afterClose = null; menu = true }))
                    DsAnchoredPopup(expanded = menu, onDismissRequest = { menu = false }, trigger = popupTrigger,
                        onClosed = { val action = afterClose; afterClose = null; action?.invoke() }) {
                        DsActionItem(text = { Text(stringResource(R.string.agy_cloud_ui_rename)) }, onClick = { afterClose = onRename; menu = false })
                        DsActionItem(text = { Text(stringResource(R.string.browser_screen_delete)) }, destructive = true, onClick = { afterClose = onDelete; menu = false })
                    }
                }
            }
            Spacer(Modifier.height(4.dp))
            if (p.repos.isEmpty()) Text(stringResource(R.string.agy_cloud_ui_no_repos_the_agent_starts_in_an), style = AgclioDesign.typography.rowSubtitle, color = subtle())
            p.repos.forEach { r ->
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 1.dp)) {
                    if (r.isPrivate) Icon(DsRoundedIcons.Lock, stringResource(R.string.agy_cloud_ui_private), tint = subtle(), modifier = Modifier.size(12.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(r.displayName.ifBlank { r.resourceId }, style = AgclioDesign.typography.codeInline)
                }
            }
        }
        DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
        if (onNewChat != null) {
            AgentSettingAction(stringResource(R.string.agy_cloud_ui_new_chat_here), DsRoundedIcons.Add, onClick = onNewChat)
            DsInsetDivider()
        }
        AgentSettingAction(stringResource(R.string.agy_cloud_project_resources), DsRoundedIcons.Cloud, onClick = onRepos)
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
    ) {
        DsSpacedColumn(verticalSpacing = 6.dp) {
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
                colors = com.agclio.ui.designsystem.dsTextFieldColors(com.agclio.ui.designsystem.dsGroupedCardColor())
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
