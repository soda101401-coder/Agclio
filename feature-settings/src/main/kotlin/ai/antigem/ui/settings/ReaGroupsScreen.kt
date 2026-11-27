package ai.antigem.ui.settings

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.core.resources.R
import ai.antigem.data.rea.ReaManager
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.QuotaGreen
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsCheckbox
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsDisclosureHeader
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsPresetChip
import ai.antigem.ui.designsystem.DsSearchField
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.dsSoftSelectedFill
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Settings → REA → Tool groups: the groups of REA tools that REA MCP servers show. Built-in groups come with the
 * setup files; every group can be changed, and the user can create their own. New REA tools land in "no group".
 */
@Composable
fun ReaGroupsScreen(cardBg: Color, cardBorder: BorderStroke, onOpenRea: () -> Unit) {
    val context = LocalContext.current
    LaunchedEffect(Unit) {
        ReaManager.init(context)
        ReaManager.refresh()
    }
    val state by ReaManager.state.collectAsState()
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    var dialog by remember { mutableStateOf<GroupDialog?>(null) }
    BackHandler(enabled = editing != null) { editing = null }

    val group = state.groups.firstOrNull { it.id == editing }
    // The open group was deleted (or reset away): back to the list
    LaunchedEffect(group == null, state.ready) { if (editing != null && group == null && state.ready) editing = null }

    if (group != null) {
        GroupEditor(group, state, cardBg, cardBorder, onBack = { editing = null }, onEditInfo = { dialog = GroupDialog.Edit(group) })
    } else {
        GroupList(state, cardBg, cardBorder, onOpen = { editing = it }, onDialog = { dialog = it }, onOpenRea = onOpenRea)
    }

    when (val d = dialog) {
        null -> Unit
        is GroupDialog.Create -> GroupInfoDialog("新建工具组", "", "", onDismiss = { dialog = null }) { name, description ->
            editing = ReaManager.createGroup(name, description)
            dialog = null
        }
        is GroupDialog.Edit -> GroupInfoDialog("编辑分组", d.group.name, d.group.description, onDismiss = { dialog = null }) { name, description ->
            ReaManager.updateGroup(d.group.id, name, description)
            dialog = null
        }
        is GroupDialog.Delete -> ConfirmDialog(
            "删除 ${d.group.name}？",
            if (d.group.builtin) "使用该分组的 REA 服务器将不再显示其中的工具。可以用「重置全部分组」把它恢复。"
            else "使用该分组的 REA 服务器将不再显示其中的工具。",
            "删除", onDismiss = { dialog = null }
        ) { ReaManager.deleteGroup(d.group.id); dialog = null }
        is GroupDialog.Reset -> ConfirmDialog(
            "重置 ${d.group.name}？", "它的名称、描述和工具都会恢复默认值。", "重置", onDismiss = { dialog = null }
        ) { ReaManager.resetGroup(d.group.id); dialog = null }
        GroupDialog.ResetAll -> ConfirmDialog(
            "重置全部分组？", "所有内置分组都会恢复默认值，你自建的分组会被删除。", "全部重置", onDismiss = { dialog = null }
        ) { ReaManager.resetAllGroups(); dialog = null }
    }
}

private sealed interface GroupDialog {
    data object Create : GroupDialog
    data object ResetAll : GroupDialog
    data class Edit(val group: ReaManager.Group) : GroupDialog
    data class Delete(val group: ReaManager.Group) : GroupDialog
    data class Reset(val group: ReaManager.Group) : GroupDialog
}

@Composable
private fun GroupList(
    state: ReaManager.State,
    cardBg: Color,
    @Suppress("UNUSED_PARAMETER") cardBorder: BorderStroke,
    onOpen: (String) -> Unit,
    onDialog: (GroupDialog) -> Unit,
    onOpenRea: () -> Unit
) {
    var showUngrouped by rememberSaveable { mutableStateOf(false) }
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            DsGroupedCard(containerColor = cardBg) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Outlined.Category, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(22.dp))
                        Spacer(Modifier.width(10.dp))
                        Text(stringResource(R.string.rea_groups_screen_tool_groups), fontSize = 15.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    }
                    Hint(stringResource(R.string.rea_groups_screen_each_rea_mcp_server_lets_the_agent))
                    Text(
                        state.toolsServer?.let { "${state.allToolNames.size} 个工具，来自 $it" } ?: stringResource(R.string.rea_groups_screen_install_rea_to_see_every_tool_with),
                        fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        DsButton(
                            text = stringResource(R.string.rea_groups_screen_new_group),
                            enabled = state.groups.isNotEmpty() || state.filesReady,
                            leadingIcon = DsRoundedIcons.Add,
                            onClick = { onDialog(GroupDialog.Create) }
                        )
                        DsButton(
                            text = stringResource(R.string.rea_groups_screen_refresh_tools),
                            enabled = !state.busy && state.usable,
                            kind = DsButtonKind.OUTLINE,
                            onClick = ReaManager::refreshTools
                        )
                    }
                    if (state.task == "tools") DsLoadingRow(stringResource(R.string.rea_groups_screen_refresh_tools))
                }
            }
        }
        if (state.groups.isEmpty()) {
            item {
                DsGroupedCard(containerColor = cardBg) {
                    DsEmptyState(
                        icon = Icons.Outlined.Category,
                        title = stringResource(R.string.rea_groups_screen_no_groups_yet),
                        subtitle = stringResource(R.string.rea_groups_screen_the_built_in_groups_come_with_rea),
                        actionLabel = stringResource(R.string.rea_groups_screen_open_rea_setup),
                        onAction = onOpenRea
                    )
                }
            }
        }
        items(state.groups, key = { it.id }) { g -> GroupCard(g, state, cardBg, onOpen = { onOpen(g.id) }, onDialog = onDialog) }
        if (state.ungrouped.isNotEmpty()) {
            item {
                DsGroupedCard(containerColor = cardBg) {
                    Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        DsDisclosureHeader(
                            title = stringResource(R.string.rea_groups_screen_in_no_group, state.ungrouped.size.toString()),
                            expanded = showUngrouped,
                            onToggle = { showUngrouped = !showUngrouped }
                        )
                        Box(Modifier.padding(horizontal = 8.dp, vertical = 2.dp)) {
                            Hint(stringResource(R.string.rea_groups_screen_only_servers_that_show_all_tools_offer))
                        }
                    }
                }
            }
            if (showUngrouped) items(state.ungrouped, key = { "u:$it" }) { name -> UngroupedRow(name, state) }
        }
        if (state.defaultGroups.isNotEmpty()) {
            item {
                DsButton(
                    text = stringResource(R.string.rea_groups_screen_reset_all_groups_to_the_defaults),
                    kind = DsButtonKind.TEXT,
                    contentColor = MaterialTheme.colorScheme.error,
                    onClick = { onDialog(GroupDialog.ResetAll) }
                )
            }
        }
    }
}

@Composable
private fun GroupCard(
    g: ReaManager.Group,
    state: ReaManager.State,
    cardBg: Color,
    onOpen: () -> Unit,
    onDialog: (GroupDialog) -> Unit
) {
    var menu by remember { mutableStateOf(false) }
    val tokens = state.tokensFor(listOf(g.id))
    val unknown = if (state.tools.isNotEmpty()) g.tools.count { it !in state.toolsByName } else 0
    DsGroupedCard(containerColor = cardBg, modifier = Modifier.clickable(onClick = onOpen)) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, top = 12.dp, bottom = 12.dp, end = 4.dp), verticalAlignment = Alignment.Top) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(g.name, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                    if (g.builtin) Pill(stringResource(R.string.custom_slash_commands_screen_built_in), MaterialTheme.colorScheme.primary)
                    else Pill(stringResource(R.string.rea_groups_screen_yours), QuotaGreen)
                }
                Text(
                    "${g.tools.size} 个工具" + (tokens?.let { " · ≈${formatTokens(it)} token" } ?: "") + " · id ${g.id}",
                    fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (g.description.isNotBlank()) Text(g.description, fontSize = 12.sp, maxLines = 3, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.78f))
                if (unknown > 0) Text(stringResource(R.string.rea_groups_screen_tools_this_rea_version_doesn_t_have, unknown.toString()), fontSize = 11.5.sp, color = Amber)
            }
            Box {
                DsIconButton(
                    icon = DsRoundedIcons.More,
                    label = stringResource(R.string.text_selection_more),
                    onClick = { menu = true }
                )
                DsAnchoredPopup(expanded = menu, onDismissRequest = { menu = false }) {
                    DsActionItem(text = { Text(stringResource(R.string.rea_groups_screen_edit_tools)) }, onClick = { menu = false; onOpen() })
                    DsActionItem(text = { Text(stringResource(R.string.rea_groups_screen_rename_describe)) }, onClick = { menu = false; onDialog(GroupDialog.Edit(g)) })
                    if (g.builtin && state.defaultGroups.any { it.id == g.id }) {
                        DsActionItem(text = { Text(stringResource(R.string.rea_groups_screen_reset_to_default)) }, onClick = { menu = false; onDialog(GroupDialog.Reset(g)) })
                    }
                    DsActionItem(text = { Text(stringResource(R.string.browser_screen_delete)) }, destructive = true, onClick = { menu = false; onDialog(GroupDialog.Delete(g)) })
                }
            }
        }
    }
}

@Composable
private fun UngroupedRow(name: String, state: ReaManager.State) {
    var menu by remember { mutableStateOf(false) }
    val tool = state.toolsByName[name]
    Surface(shape = RoundedCornerShape(AntiGemDesign.radii.sm), color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.03f)) {
        Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                Text(name, fontSize = 12.5.sp, fontFamily = FontFamily.Monospace)
                tool?.description?.takeIf { it.isNotBlank() }?.let { Text(it, fontSize = 11.5.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            Box {
                DsButton(
                    text = stringResource(R.string.rea_groups_screen_add_to),
                    enabled = state.groups.isNotEmpty(),
                    kind = DsButtonKind.TEXT,
                    minHeight = 34.dp,
                    onClick = { menu = true }
                )
                DsAnchoredPopup(expanded = menu, onDismissRequest = { menu = false }) {
                    state.groups.forEach { g ->
                        DsActionItem(text = { Text(g.name) }, onClick = { menu = false; ReaManager.toggleTool(g.id, name) })
                    }
                }
            }
        }
    }
}

private enum class ToolFilter(val label: String) { ALL("全部"), IN("组内"), OUT("不在组内"), NONE("未分组") }

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GroupEditor(
    group: ReaManager.Group,
    state: ReaManager.State,
    cardBg: Color,
    @Suppress("UNUSED_PARAMETER") cardBorder: BorderStroke,
    onBack: () -> Unit,
    onEditInfo: () -> Unit
) {
    var query by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf(ToolFilter.ALL) }
    val inGroup = group.tools.toSet()
    val ungrouped = state.ungrouped.toSet()
    val byName = state.toolsByName
    val shown = state.allToolNames.filter { name ->
        val matches = query.isBlank() || name.contains(query.trim(), ignoreCase = true) ||
            byName[name]?.let { it.title.contains(query.trim(), true) || it.description.contains(query.trim(), true) } == true
        matches && when (filter) {
            ToolFilter.ALL -> true
            ToolFilter.IN -> name in inGroup
            ToolFilter.OUT -> name !in inGroup
            ToolFilter.NONE -> name in ungrouped
        }
    }
    val tokens = state.tokensFor(listOf(group.id))

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            DsGroupedCard(containerColor = cardBg) {
                Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        DsIconButton(
                            icon = DsRoundedIcons.Back,
                            label = stringResource(R.string.rea_groups_screen_back_to_groups),
                            onClick = onBack
                        )
                        Column(Modifier.weight(1f)) {
                            Text(group.name, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                            Text(
                                "${group.tools.size} 个工具" + (tokens?.let { " · ≈${formatTokens(it)} token" } ?: "") + " · id ${group.id}",
                                fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        DsIconButton(
                            icon = DsRoundedIcons.Edit,
                            label = stringResource(R.string.agy_cloud_ui_rename),
                            onClick = onEditInfo
                        )
                    }
                    if (group.description.isNotBlank()) Hint(group.description)
                    DsSearchField(
                        value = query,
                        onValueChange = { query = it },
                        placeholder = stringResource(R.string.rea_groups_screen_search_tools),
                        clearDescription = stringResource(R.string.custom_system_prompt_dialog_clear),
                        modifier = Modifier.fillMaxWidth()
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        ToolFilter.entries.forEach { f ->
                            DsPresetChip(
                                label = when (f) {
                                    ToolFilter.ALL -> stringResource(R.string.rea_groups_screen_all, state.allToolNames.size.toString())
                                    ToolFilter.IN -> stringResource(R.string.rea_groups_screen_in_group, inGroup.size.toString())
                                    ToolFilter.OUT -> stringResource(R.string.rea_groups_screen_not_in_group)
                                    ToolFilter.NONE -> stringResource(R.string.rea_groups_screen_in_no_group_2, ungrouped.size.toString())
                                },
                                selected = filter == f,
                                onClick = { filter = f }
                            )
                        }
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        DsButton(
                            text = stringResource(R.string.rea_groups_screen_add_shown, (shown.count { it !in inGroup }).toString()),
                            enabled = shown.any { it !in inGroup },
                            kind = DsButtonKind.OUTLINE,
                            minHeight = 36.dp,
                            onClick = { ReaManager.setGroupTools(group.id, group.tools + shown) }
                        )
                        DsButton(
                            text = stringResource(R.string.rea_groups_screen_remove_shown, (shown.count { it in inGroup }).toString()),
                            enabled = shown.any { it in inGroup },
                            kind = DsButtonKind.OUTLINE,
                            minHeight = 36.dp,
                            onClick = { ReaManager.setGroupTools(group.id, group.tools - shown.toSet()) }
                        )
                    }
                    if (state.tools.isEmpty()) Hint(stringResource(R.string.rea_groups_screen_install_rea_and_refresh_tools_to_see))
                }
            }
        }
        if (shown.isEmpty()) item { Hint(stringResource(R.string.rea_groups_screen_no_tools_match)) }
        items(shown, key = { it }) { name ->
            ToolRow(name, name in inGroup, byName[name], state.groups.filter { it.id != group.id && name in it.tools }.map { it.name }) {
                ReaManager.toggleTool(group.id, name)
            }
        }
    }
}

@Composable
private fun ToolRow(name: String, checked: Boolean, tool: ReaManager.Tool?, alsoIn: List<String>, onToggle: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(AntiGemDesign.radii.sm),
        color = if (checked) dsSoftSelectedFill() else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.03f),
        modifier = Modifier.fillMaxWidth().clickable(onClick = onToggle)
    ) {
        Row(Modifier.padding(end = 12.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.Top) {
            DsCheckbox(checked = checked, onCheckedChange = { onToggle() })
            Column(Modifier.weight(1f).padding(top = 10.dp, bottom = 6.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(name, fontSize = 12.5.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Medium)
                if (tool == null) {
                    Text(stringResource(R.string.rea_groups_screen_not_in_the_installed_rea_s_tool), fontSize = 11.sp, color = Amber)
                } else if (tool.description.isNotBlank()) {
                    Text(tool.description, fontSize = 11.5.sp, maxLines = 3, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                val meta = listOfNotNull(
                    tool?.takeIf { it.changes }?.let { "✎ 会改动内容" },
                    tool?.required?.takeIf { it.isNotEmpty() }?.let { "需要 ${it.joinToString(", ")}" },
                    tool?.bytes?.takeIf { it > 0 }?.let { "≈${formatTokens(it / 4)} token" },
                    alsoIn.takeIf { it.isNotEmpty() }?.let { "也在 ${it.joinToString(", ")} 中" }
                )
                if (meta.isNotEmpty()) Text(meta.joinToString(" · "), fontSize = 10.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun GroupInfoDialog(title: String, name0: String, description0: String, onDismiss: () -> Unit, onSave: (String, String) -> Unit) {
    var name by remember { mutableStateOf(name0) }
    var description by remember { mutableStateOf(description0) }
    DsConfirmDialog(
        title = title,
        confirmLabel = stringResource(R.string.claude_providers_page_save),
        dismissLabel = stringResource(R.string.accounts_ui_cancel),
        confirmEnabled = name.isNotBlank(),
        onConfirm = { onSave(name, description) },
        onDismiss = onDismiss
    ) {
        DsTextField(value = name, onValueChange = { name = it.take(60) }, singleLine = true, label = stringResource(R.string.browser_screen_name), modifier = Modifier.fillMaxWidth())
        DsTextField(value = description, onValueChange = { description = it.take(300) }, label = stringResource(R.string.rea_groups_screen_what_it_is_for_optional), singleLine = false, minLines = 2, modifier = Modifier.fillMaxWidth())
    }
}

@Composable
private fun ConfirmDialog(title: String, text: String, action: String, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    DsConfirmDialog(
        title = title,
        message = text,
        confirmLabel = action,
        dismissLabel = stringResource(R.string.accounts_ui_cancel),
        destructive = true,
        onConfirm = onConfirm,
        onDismiss = onDismiss
    )
}
