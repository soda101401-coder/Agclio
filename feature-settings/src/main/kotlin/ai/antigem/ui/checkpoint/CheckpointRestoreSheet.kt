package ai.antigem.ui.checkpoint

import ai.antigem.ui.designsystem.DsInsetDivider
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsDangerRow
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone

import ai.antigem.theme.AgclioDesign


import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.checkpoint.CheckpointFileChange
import ai.antigem.data.checkpoint.CheckpointPreview
import ai.antigem.data.checkpoint.CheckpointSummary
import ai.antigem.data.checkpoint.ProjectCheckpoints
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AppColors
import ai.antigem.ui.components.label
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsSheetScrollColumn
import ai.antigem.ui.designsystem.DsSheetHeader
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.settings.SettingsSectionFooter
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CoroutineScope
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import ai.antigem.ui.designsystem.DsMorphingContent

/** What a restore puts back. */
enum class RestoreMode(val title: String, val description: String, val files: Boolean, val chat: Boolean) {
    CHAT_AND_FILES("对话和文件", "对话回到此消息之前并还原文件，文字放回输入框", true, true),
    FILES("仅文件", "只还原项目文件；对话保持不变", true, false),
    CHAT("仅对话", "只回退对话并将文字放回输入框，保留当前文件", false, true)
}

private sealed interface SheetState {
    data object Loading : SheetState
    data class Failed(val message: String) : SheetState
    data class Ready(val preview: CheckpointPreview) : SheetState
    data object Working : SheetState
    data class Done(val result: CheckpointPreview, val mode: RestoreMode, val undoError: String? = null) : SheetState
    data object Undone : SheetState
}

/**
 * "Go back to before this message": loads what would change (files and warnings), lets the user pick chat / files /
 * both, restores, and offers to undo the file part right after.
 *
 * [onRestoreChat] goes back in the chat (null: no chat part, e.g. from the settings history).
 * [agentBusy]: the agent is still working in this chat (restoring is blocked until it stops).
 * [otherRunningChats]: other chats in the same project still running (warned about).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CheckpointRestoreSheet(
    projectPath: String,
    checkpoint: CheckpointSummary,
    onDismiss: () -> Unit,
    onRestoreChat: (() -> Unit)? = null,
    agentBusy: Boolean = false,
    otherRunningChats: Int = 0,
    onDelete: (() -> Unit)? = null,
    storage: String = checkpoint.storageScope ?: ProjectCheckpoints.storageScope()
) {
    val scope = rememberCoroutineScope()
    val boundStorage = remember(projectPath, checkpoint.id) { storage }
    val latestChatRestore by rememberUpdatedState(onRestoreChat)
    var state by remember(projectPath, checkpoint.id, boundStorage) { mutableStateOf<SheetState>(SheetState.Loading) }
    var selectedMode by remember(projectPath, checkpoint.id, boundStorage, onRestoreChat != null) {
        mutableStateOf(if (onRestoreChat != null) RestoreMode.CHAT_AND_FILES else RestoreMode.FILES)
    }
    val mode = if (onRestoreChat == null) RestoreMode.FILES else selectedMode
    var reload by remember(projectPath, checkpoint.id, boundStorage) { mutableIntStateOf(0) }
    var confirmDelete by remember(projectPath, checkpoint.id, boundStorage) { mutableStateOf(false) }
    var confirmRestorePreview by remember(projectPath, checkpoint.id, boundStorage) { mutableStateOf<CheckpointPreview?>(null) }
    LaunchedEffect(projectPath, checkpoint.id, boundStorage, reload) {
        state = SheetState.Loading
        val result = ProjectCheckpoints.preview(projectPath, checkpoint.id, boundStorage)
        ensureActive()
        state = result.fold(
            onSuccess = { SheetState.Ready(it) },
            onFailure = { SheetState.Failed(it.message ?: "无法比较文件") }
        )
    }
    val accent = MaterialTheme.colorScheme.primary
    DsBottomSheet(
        onDismiss = { if (state !is SheetState.Working) onDismiss() },
        skipPartiallyExpanded = true,
        dismissible = state !is SheetState.Working
    ) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 18.dp).padding(bottom = 22.dp)
        ) {
            SheetHeader(checkpoint, onRestoreChat != null)
            Spacer(Modifier.height(14.dp))
            DsSheetScrollColumn(modifier = Modifier.fillMaxWidth().weight(1f, fill = false)) {
            DsMorphingContent(
                targetState = state,
                modifier = Modifier.fillMaxWidth(),
                contentKey = { it::class },
                label = "checkpoint_restore_state"
            ) { s ->
                Column(Modifier.fillMaxWidth()) {
            when (s) {
                SheetState.Loading -> Busy("正在把项目与该检查点对比…")
                SheetState.Working -> Busy("正在还原…")
                is SheetState.Failed -> {
                    Notice(DsRoundedIcons.Error, AppColors.danger, s.message)
                    Spacer(Modifier.height(14.dp))
                    DsButton(
                        text = stringResource(R.string.chat_screen_retry),
                        onClick = { reload++ },
                        kind = DsButtonKind.PRIMARY,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                is SheetState.Ready -> {
                    val pv = s.preview
                    PreviewBody(projectPath, checkpoint, pv, mode = mode, storage = boundStorage)
                    if (agentBusy) {
                        Spacer(Modifier.height(10.dp))
                        Notice(DsRoundedIcons.Warning, AppColors.danger, "智能体还在这个对话里工作。请先停止它，再还原。")
                    } else if (otherRunningChats > 0) {
                        Spacer(Modifier.height(10.dp))
                        Notice(DsRoundedIcons.Warning, AppColors.warning,
                            "$otherRunningChats 个其他对话仍在这个项目中运行，还原后可能再次改动文件。")
                    }
                    if (onRestoreChat != null) {
                        Spacer(Modifier.height(16.dp))
                        Text(stringResource(R.string.checkpoint_restore_sheet_what_goes_back), fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.height(8.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            RestoreMode.entries.forEach { m ->
                                ai.antigem.ui.claude.PickerOption(
                                    title = m.title,
                                    description = m.description,
                                    color = accent,
                                    selected = m == mode,
                                    icon = when (m) {
                                        RestoreMode.CHAT_AND_FILES -> DsRoundedIcons.History
                                        RestoreMode.FILES -> DsRoundedIcons.FolderRestore
                                        RestoreMode.CHAT -> DsRoundedIcons.Chat
                                    },
                                    onClick = { selectedMode = m }
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(18.dp))
                    val nothingToRestore = !mode.chat && pv.files.isEmpty()
                    if (onDelete != null) {
                        DsDangerRow(
                            label = stringResource(R.string.browser_screen_delete),
                            icon = DsRoundedIcons.Delete,
                            onClick = { confirmDelete = true },
                        )
                        Spacer(Modifier.height(10.dp))
                    }
                    val restoreLabel = when (mode) {
                        RestoreMode.CHAT_AND_FILES -> stringResource(R.string.checkpoint_restore_sheet_restore_chat_files)
                        RestoreMode.FILES -> stringResource(R.string.checkpoint_restore_sheet_restore_files)
                        RestoreMode.CHAT -> stringResource(R.string.checkpoint_restore_sheet_restore_chat)
                    }
                    DsButton(
                        text = restoreLabel,
                        kind = DsButtonKind.DANGER,
                        enabled = !agentBusy && (!mode.files || otherRunningChats == 0) && !nothingToRestore,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            if (state !is SheetState.Ready || agentBusy) return@DsButton
                            val chosen = if (latestChatRestore == null) RestoreMode.FILES else mode
                            if (chosen.files && (otherRunningChats > 0 || (!chosen.chat && pv.files.isEmpty()))) return@DsButton
                            if (!ai.antigem.data.local.RustPublicServices.isPersistenceScopeCurrent(boundStorage)) {
                                state = SheetState.Failed("检查点所属环境已切换，请重新打开。")
                                return@DsButton
                            }
                            confirmRestorePreview = pv
                        }
                    )
                }
                is SheetState.Done -> DoneBody(s, projectPath, boundStorage, scope, !agentBusy && otherRunningChats == 0, onDismiss, onUndone = { state = SheetState.Undone }, onUndoing = { state = SheetState.Working },
                    onUndoFailed = { state = s.copy(undoError = it) })
                SheetState.Undone -> {
                    Notice(DsRoundedIcons.Success, AppColors.success, "已撤销还原：文件恢复到了还原前的样子。")
                    Spacer(Modifier.height(14.dp))
                    DsButton(text = stringResource(R.string.browser_screen_done), onClick = onDismiss, kind = DsButtonKind.PRIMARY, modifier = Modifier.fillMaxWidth())
                }
            }
                }
            }
            }
        }
    }

    confirmRestorePreview?.let { pv ->
        val chosen = if (latestChatRestore == null) RestoreMode.FILES else mode
        val restoreLabel = when (chosen) {
            RestoreMode.CHAT_AND_FILES -> stringResource(R.string.checkpoint_restore_sheet_restore_chat_files)
            RestoreMode.FILES -> stringResource(R.string.checkpoint_restore_sheet_restore_files)
            RestoreMode.CHAT -> stringResource(R.string.checkpoint_restore_sheet_restore_chat)
        }
        val confirmMessage = buildString {
            if (chosen.files && pv.files.isNotEmpty()) append("将覆盖 ${pv.files.size} 个项目文件。")
            else if (chosen.files) append("将项目文件恢复到该检查点。")
            if (chosen.chat) {
                if (isNotEmpty()) append(" ")
                append("对话将回退到此消息之前。")
            }
        }
        DsConfirmDialog(
            title = restoreLabel,
            message = confirmMessage,
            confirmLabel = restoreLabel,
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onDismiss = { confirmRestorePreview = null },
            onConfirm = {
                confirmRestorePreview = null
                if (state !is SheetState.Ready || agentBusy) return@DsConfirmDialog
                if (!ai.antigem.data.local.RustPublicServices.isPersistenceScopeCurrent(boundStorage)) {
                    state = SheetState.Failed("检查点所属环境已切换，请重新打开。")
                    return@DsConfirmDialog
                }
                if (!chosen.files) {
                    latestChatRestore?.invoke()
                    onDismiss()
                    return@DsConfirmDialog
                }
                state = SheetState.Working
                scope.launch {
                    ProjectCheckpoints.restore(projectPath, checkpoint.id, boundStorage).fold(
                        onSuccess = { res ->
                            val chatRestore = latestChatRestore.takeIf {
                                chosen.chat && res.errors.isEmpty() && ai.antigem.data.local.RustPublicServices.isPersistenceScopeCurrent(boundStorage)
                            }
                            chatRestore?.invoke()
                            // Partial file restore never implies successful chat rollback.
                            state = SheetState.Done(res, if (chatRestore == null) RestoreMode.FILES else chosen)
                        },
                        onFailure = { state = SheetState.Failed(it.message ?: "还原未确认完成，请刷新检查点历史确认状态。") }
                    )
                }
            }
        )
    }

    if (confirmDelete && onDelete != null) {
        DsConfirmDialog(
            title = stringResource(R.string.browser_screen_delete),
            message = "删除后无法恢复此检查点记录。",
            confirmLabel = stringResource(R.string.browser_screen_delete),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onDismiss = { confirmDelete = false },
            onConfirm = {
                confirmDelete = false
                onDelete()
            }
        )
    }
}

@Composable
private fun SheetHeader(cp: CheckpointSummary, fromChat: Boolean) {
    val agent = agentOf(cp.agent)
    val color = MaterialTheme.colorScheme.primary
    DsSheetHeader(
        title = if (cp.isPreRestore) stringResource(R.string.checkpoint_restore_sheet_undo_that_restore)
            else if (fromChat) stringResource(R.string.checkpoint_restore_sheet_go_back_to_before_this_message)
            else stringResource(R.string.checkpoint_restore_sheet_restore_this_checkpoint),
        subtitle = listOfNotNull(agent?.label(), formatCheckpointTime(cp.time)).joinToString(" · "),
        leading = {
            Box(Modifier.size(42.dp).clip(RoundedCornerShape(AgclioDesign.radii.md)).background(color.copy(alpha = 0.14f)), contentAlignment = Alignment.Center) {
                Icon(DsRoundedIcons.History, null, tint = color, modifier = Modifier.size(22.dp))
            }
        }
    )
    cp.title?.takeIf { it.isNotBlank() }?.let {
        Spacer(Modifier.height(8.dp))
        Text(
            "“$it”", fontSize = 13.sp, lineHeight = 18.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f)
        )
    }
}

@Composable
private fun Busy(text: String) {
    Box(Modifier.fillMaxWidth().padding(vertical = 26.dp), contentAlignment = Alignment.Center) {
        DsLoadingRow(label = text)
    }
}

@Composable
internal fun Notice(icon: ImageVector, color: Color, text: String) {
    DsHintBanner(text = text, icon = icon, tone = checkpointTone(color), preserveIcon = true)
}

@Composable
private fun checkpointTone(color: Color): DsStatusTone = when (color) {
    AppColors.danger -> DsStatusTone.DANGER
    AppColors.warning -> DsStatusTone.WARNING
    AppColors.success -> DsStatusTone.SUCCESS
    else -> DsStatusTone.NEUTRAL
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PreviewBody(projectPath: String, cp: CheckpointSummary, pv: CheckpointPreview, mode: RestoreMode, storage: String) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    DsMorphingContent(
        targetState = mode,
        modifier = Modifier.fillMaxWidth(),
        direction = { from, to -> to.ordinal.compareTo(from.ordinal) },
        contentKey = { it.files },
        label = "checkpoint_preview_mode"
    ) { currentMode ->
        Column(Modifier.fillMaxWidth()) {
            if (!currentMode.files) {
                Notice(DsRoundedIcons.About, AppColors.info,
                    "文件保持当前状态" + if (pv.files.isNotEmpty()) "（有 ${pv.files.size} 个与这个检查点不同）。" else "。")
            } else {
    if (pv.files.isEmpty()) {
        Notice(DsRoundedIcons.Success, AppColors.success, "文件没有变化：项目文件已经和这个时间点一致。")
    } else {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            if (pv.modified > 0) CountChip(DsRoundedIcons.Edit, AppColors.warning, "${pv.modified} 个已修改")
            if (pv.recreated > 0) CountChip(DsRoundedIcons.Add, AppColors.success, "${pv.recreated} 个将恢复")
            if (pv.deleted > 0) CountChip(DsRoundedIcons.Remove, AppColors.danger, "${pv.deleted} 个被删除")
        }
        Spacer(Modifier.height(10.dp))
        DsGroupedCard(modifier = Modifier.fillMaxWidth()) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp)
            ) {
                pv.files.forEachIndexed { i, f ->
                    if (i > 0) DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
                    key(projectPath, cp.id, storage, f.path) { FileRow(projectPath, cp.id, f, storage) }
                }
            }
        }
        SettingsSectionFooter(stringResource(R.string.checkpoint_restore_sheet_tap_a_file_to_see_exactly_what))
    }
    val shown = pv.warnings.filter { it.kind != "outside" }
    if (shown.isNotEmpty()) {
        Spacer(Modifier.height(10.dp))
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            shown.forEach { w ->
                Notice(DsRoundedIcons.Warning, if (w.kind == "other_chats" || w.kind == "mid_turn" || w.kind == "late") AppColors.warning else AppColors.info, w.text)
            }
            if (pv.laterChats.isNotEmpty()) {
                Column(Modifier.padding(start = 6.dp)) {
                    pv.laterChats.take(5).forEach { lc ->
                        val a = agentOf(lc.agent)
                        Text(
                            stringResource(R.string.checkpoint_restore_sheet_message, (a?.label() ?: "Chat").toString(), (lc.title?.takeIf { it.isNotBlank() } ?: "untitled").toString(), lc.turns.toString(), (if (lc.turns == 1) "" else "s").toString(), (formatCheckpointTime(lc.time)).toString()),
                            fontSize = 12.sp, lineHeight = 16.sp, color = muted, maxLines = 2, overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
    pv.warnings.firstOrNull { it.kind == "outside" }?.let {
        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.Top) {
            Icon(DsRoundedIcons.About, null, tint = muted, modifier = Modifier.size(14.dp).padding(top = 2.dp))
            Spacer(Modifier.width(6.dp))
            Text(it.text, fontSize = 11.5.sp, lineHeight = 15.sp, color = muted)
        }
    }
            }
        }
    }
}

@Composable
private fun CountChip(icon: ImageVector, color: Color, text: String) {
    DsStatusPill(label = text, tone = checkpointTone(color), icon = icon,
        numeric = true, preserveIcon = true)
}

@Composable
private fun FileRow(projectPath: String, checkpointId: String, f: CheckpointFileChange, storage: String) {
    var open by remember { mutableStateOf(false) }
    var diff by remember { mutableStateOf<String?>(null) }
    var diffError by remember { mutableStateOf<String?>(null) }
    val (icon, color, label) = when (f.change) {
        "deleted" -> Triple(DsRoundedIcons.Remove, AppColors.danger, "已删除")
        "recreated" -> Triple(DsRoundedIcons.Add, AppColors.success, "将恢复")
        else -> Triple(DsRoundedIcons.Edit, AppColors.warning, "已修改")
    }
    LaunchedEffect(open) {
        if (open && diff == null && !f.binary) {
            diffError = null
            val result = ProjectCheckpoints.diff(projectPath, checkpointId, f.path, storage)
            ensureActive()
            result.fold({ diff = it; diffError = null }, { diffError = it.message ?: "无法读取文件差异" })
        }
    }
    val name = f.path.substringAfterLast('/')
    val dir = f.path.substringBeforeLast('/', "")
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 44.dp).clickable { open = !open }.padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(icon, label, tint = color, modifier = Modifier.size(17.dp))
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(name, fontSize = 13.5.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (dir.isNotEmpty()) Text(dir, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.width(8.dp))
            if (f.binary) {
                Text(stringResource(R.string.checkpoint_restore_sheet_binary), fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                if (f.added > 0) Text("+${f.added}", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = AppColors.success, fontFamily = FontFamily.Monospace)
                if (f.added > 0 && f.removed > 0) Spacer(Modifier.width(5.dp))
                if (f.removed > 0) Text("−${f.removed}", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = AppColors.danger, fontFamily = FontFamily.Monospace)
            }
            Spacer(Modifier.width(6.dp))
            Icon(if (open) DsRoundedIcons.Up else DsRoundedIcons.Down, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
        }
        DsExpandableContent(expanded = open) {
            Column(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 10.dp)) {
                val diffPhase = when {
                    f.binary -> 0
                    diffError != null -> 1
                    diff == null -> 2
                    else -> 3
                }
                DsMorphingContent(
                    targetState = diffPhase,
                    modifier = Modifier.fillMaxWidth(),
                    label = "checkpoint_file_diff"
                ) { phase ->
                    when (phase) {
                        0 -> Text(stringResource(R.string.checkpoint_restore_sheet_a_binary_file_it_is_put_back), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        1 -> DsHintBanner(text = diffError.orEmpty(), tone = DsStatusTone.DANGER)
                        2 -> DsLoadingRow(stringResource(R.string.project_checkpoints_screen_loading))
                        else -> DiffBlock(diff.orEmpty())
                    }
                }
            }
        }
    }
}

@Composable
private fun DoneBody(
    s: SheetState.Done, projectPath: String, storage: String, scope: CoroutineScope, canUndo: Boolean, onDismiss: () -> Unit,
    onUndone: () -> Unit, onUndoing: () -> Unit, onUndoFailed: (String) -> Unit
) {
    val r = s.result
    val parts = listOfNotNull(
        r.modified.takeIf { it > 0 }?.let { "$it 个已还原" },
        r.recreated.takeIf { it > 0 }?.let { "$it 个已恢复" },
        r.deleted.takeIf { it > 0 }?.let { "$it 个已移除" }
    )
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        val tone = if (r.errors.isEmpty()) AppColors.success else AppColors.warning
        Box(Modifier.size(56.dp).clip(CircleShape).background(tone.copy(alpha = 0.14f)), contentAlignment = Alignment.Center) {
            Icon(if (r.errors.isEmpty()) DsRoundedIcons.Success else DsRoundedIcons.Warning, null, tint = tone, modifier = Modifier.size(32.dp))
        }
        Spacer(Modifier.height(10.dp))
        Text(if (r.errors.isEmpty()) stringResource(R.string.checkpoint_restore_sheet_files_restored) else stringResource(R.string.checkpoint_restore_sheet_files_restored_with_problems), fontSize = 16.sp, fontWeight = FontWeight.Bold)
        Text(
            if (r.errors.isNotEmpty()) "计划变更 ${r.files.size} 个文件，部分操作失败，请核对文件及撤销点。"
            else if (parts.isEmpty()) stringResource(R.string.checkpoint_restore_sheet_nothing_had_to_change) else parts.joinToString(" · "),
            fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (s.mode.chat) {
            Spacer(Modifier.height(4.dp))
            Text("已发起对话回退，实际结果以 Agent 返回为准。", fontSize = 12.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    if (r.errors.isNotEmpty()) {
        Spacer(Modifier.height(10.dp))
        Notice(DsRoundedIcons.Error, AppColors.danger, r.errors.take(8).joinToString("\n") + if (r.errors.size > 8) "\n… 还有 ${r.errors.size - 8} 条" else "")
    }
    Spacer(Modifier.height(16.dp))
    val undo = r.undoId
    s.undoError?.let {
        Notice(DsRoundedIcons.Error, AppColors.danger, "撤销未确认完成：$it\n原撤销点仍可从检查点历史中查找；请先核对项目文件。")
        Spacer(Modifier.height(10.dp))
    }
    if (undo != null) {
        if (!canUndo) Notice(DsRoundedIcons.Warning, AppColors.warning, "项目仍有任务运行，请停止后撤销。")
        DsActionPair(
            secondaryLabel = if (s.mode.chat) stringResource(R.string.checkpoint_restore_sheet_undo_files) else stringResource(R.string.checkpoint_restore_sheet_undo_restore),
            primaryLabel = stringResource(R.string.browser_screen_done),
            secondaryEnabled = canUndo,
            onSecondary = {
                if (!ai.antigem.data.local.RustPublicServices.isPersistenceScopeCurrent(storage)) {
                    onUndoFailed("检查点所属环境已切换，请重新打开。")
                    return@DsActionPair
                }
                onUndoing()
                scope.launch {
                    ProjectCheckpoints.restore(projectPath, undo, storage).fold(
                        { result -> if (result.errors.isEmpty()) onUndone() else onUndoFailed(result.errors.joinToString("\n")) },
                        { onUndoFailed(it.message ?: "无法撤销") }
                    )
                }
            },
            onPrimary = onDismiss
        )
    } else {
        DsButton(text = stringResource(R.string.browser_screen_done), onClick = onDismiss, kind = DsButtonKind.PRIMARY, modifier = Modifier.fillMaxWidth())
    }
    if (s.mode.chat && r.undoId != null) {
        Spacer(Modifier.height(6.dp))
        Text(stringResource(R.string.checkpoint_restore_sheet_undo_brings_the_files_back_the_chat), fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

internal fun agentOf(name: String?): AgentKind? =
    name?.let { n -> AgentKind.entries.firstOrNull { it.name.equals(n, ignoreCase = true) } }

/** "just now", "5 min ago", "3 h ago", else the date. */
fun formatCheckpointTime(ms: Long): String {
    if (ms <= 0) return ""
    val d = System.currentTimeMillis() - ms
    return when {
        d < 60_000 -> "刚刚"
        d < 3_600_000 -> "${d / 60_000} 分钟前"
        d < 24 * 3_600_000 -> "${d / 3_600_000} 小时前"
        else -> SimpleDateFormat("M月d日 HH:mm", Locale.getDefault()).format(Date(ms))
    }
}

fun formatBytes(b: Long): String = when {
    b >= 1L shl 30 -> String.format(Locale.US, "%.1f GB", b / (1L shl 30).toDouble())
    b >= 1L shl 20 -> String.format(Locale.US, "%.1f MB", b / (1L shl 20).toDouble())
    b >= 1L shl 10 -> String.format(Locale.US, "%d KB", b / (1L shl 10))
    else -> "$b B"
}
