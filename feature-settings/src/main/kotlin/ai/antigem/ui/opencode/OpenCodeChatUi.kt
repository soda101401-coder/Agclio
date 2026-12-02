@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package ai.antigem.ui.opencode

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.theme.chatContentColors
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsConfirmDialog
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.vector.ImageVector
import ai.antigem.data.agent.opencode.OpenCodeChatBackend
import ai.antigem.data.agent.opencode.OpenCodePreferences
import ai.antigem.data.agent.opencode.OpenCodeTranscript
import ai.antigem.domain.model.AgentKind
import ai.antigem.ui.agents.ApprovalChoice
import ai.antigem.ui.agents.ApprovalItem
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * OpenCode's permission requests as approval-panel items: allow once, always allow (OpenCode remembers the pattern
 * it suggests, e.g. `git *`), or deny with an optional note for the agent.
 */
fun openCodeApprovalItems(pending: List<OpenCodeTranscript.Permission>, backend: OpenCodeChatBackend): List<ApprovalItem> =
    pending.map { p ->
        val (icon, title) = permissionTitle(p.action)
        val res = p.resources.joinToString("\n")
        val diff = listOf("diff", "patch").firstNotNullOfOrNull { (p.metadata[it] as? JsonPrimitive)?.contentOrNull }
        ApprovalItem(
            key = p.id,
            agent = AgentKind.OPENCODE,
            icon = icon,
            title = title,
            subtitle = p.action,
            target = if (p.action == "shell") null else res.ifBlank { null },
            preview = when {
                p.action == "shell" -> p.resources.joinToString("\n") { "$ $it" }
                !diff.isNullOrBlank() -> diff.lines().take(60).joinToString("\n")
                else -> null
            },
            primary = ApprovalChoice("允许") { backend.replyPermission(p.id, "once") },
            always = if (p.save.isEmpty()) listOf(ApprovalChoice("始终允许 ${p.action}") { backend.replyPermission(p.id, "always") })
            else listOf(ApprovalChoice("始终允许 " + p.save.joinToString(", "), "OpenCode 会为这个项目记住") { backend.replyPermission(p.id, "always") }),
            denyPlaceholder = "告诉 OpenCode 该怎么做（可选）",
            onDeny = { backend.replyPermission(p.id, "reject", it) }
        )
    }

private fun permissionTitle(action: String): Pair<ImageVector, String> = when (action) {
    "shell", "bash" -> DsRoundedIcons.Terminal to "要执行命令吗？"
    "edit" -> DsRoundedIcons.Edit to "要修改文件吗？"
    "write" -> DsRoundedIcons.Add to "要创建文件吗？"
    "webfetch" -> DsRoundedIcons.Globe to "要抓取网页吗？"
    "websearch" -> DsRoundedIcons.Search to "要搜索网页吗？"
    "read", "list", "glob", "grep" -> DsRoundedIcons.FolderOpen to "要读取吗？"
    "external_directory" -> DsRoundedIcons.FolderOpen to "要在项目外操作吗？"
    "skill" -> DsRoundedIcons.Extensions to "要使用技能吗？"
    else -> DsRoundedIcons.Security to "允许 $action？"
}

@Composable
fun openCodeModeLabel(mode: String): String = when (mode) {
    OpenCodePreferences.MODE_AUTO -> stringResource(R.string.agent_permission_allow_all)
    OpenCodePreferences.MODE_DEFAULT -> stringResource(R.string.agent_permission_opencode_rules)
    else -> stringResource(R.string.agent_permission_ask_first)
}

@Composable
fun openCodeModeDescription(mode: String): String = when (mode) {
    OpenCodePreferences.MODE_AUTO -> stringResource(R.string.agent_permission_commands_edits_and_web_access_run_without_asking)
    OpenCodePreferences.MODE_DEFAULT -> stringResource(R.string.agent_permission_opencode_s_own_rules_from_its_config_by_default_most_tools)
    else -> stringResource(R.string.agent_permission_ask_before_commands_file_changes_and_web_access_reading_th)
}


/** Native server inbox, separate from the app's unsent draft queue. */
@Composable
fun OpenCodeInboxPanel(backend: OpenCodeChatBackend, sessionId: String?) {
    val state by backend.nativeInbox.collectAsState()
    if (sessionId == null || state.sessionId != sessionId || state.items.isEmpty()) return
    DsGroupedCard {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
            Text("待处理消息 · ${state.items.size}" + if (state.unavailable) " · 状态待同步" else "",
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Column(Modifier.heightIn(max = 180.dp).verticalScroll(rememberScrollState())) {
                state.items.forEachIndexed { index, item ->
                    if (index > 0) DsHairlineDivider()
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).padding(vertical = 4.dp)) {
                            Text(item.text.ifBlank {
                                when (item.type) { "compaction" -> "上下文压缩"; "move" -> "工作区移动"; "synthetic" -> "后台通知"; else -> "待处理内容" }
                            }, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                            Text(when (item.delivery) { "steer" -> "下一次模型调用"; "queue" -> "当前任务结束后"; else -> "等待处理" },
                                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (item.type == "user") {
                            val enabled = !state.unavailable && state.busyId == null
                            if (item.delivery == "queue") DsButton(text = "提前发送", kind = DsButtonKind.TEXT,
                                contentColor = chatContentColors().interaction, enabled = enabled, onClick = { backend.changeNativeInbox(sessionId, item.id, "steer") })
                            DsButton(text = "取消", kind = DsButtonKind.TEXT, enabled = enabled,
                                loading = state.busyId == item.id, onClick = { backend.changeNativeInbox(sessionId, item.id, null) })
                        }
                    }
                }
            }
        }
    }
}


/** A reversible boundary is already staged in OpenCode, possibly by another client.
 * This is a review of the actual staged changes, never an instruction to stage files. */
@Composable
fun OpenCodeNativeRevertPanel(backend: OpenCodeChatBackend, sessionId: String?, running: Boolean) {
    val observed by backend.nativeRevert.collectAsState()
    val state = observed?.takeIf { it.sessionId == sessionId } ?: return
    var review by remember(state.sessionId, state.reviewId) { mutableStateOf(false) }
    var confirmation by remember(state.sessionId, state.reviewId, running, state.unavailable, state.busy) { mutableStateOf<Boolean?>(null) }
    val enabled = !running && !state.unavailable && !state.busy
    DsGroupedCard {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("OpenCode 待确认回退", style = MaterialTheme.typography.labelLarge)
                Text(if (state.unavailable) "状态待同步" else if (state.files.isEmpty()) "会话回退边界待处理"
                    else "${state.files.size} 个文件的回退变更待确认", style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            DsButton(text = "查看", kind = DsButtonKind.TEXT, onClick = { review = true })
        }
    }
    if (review) {
        DsBottomSheet(onDismiss = { review = false }) {
            Column(Modifier.fillMaxWidth().heightIn(max = 480.dp).verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("原生回退状态", style = MaterialTheme.typography.titleMedium)
                Text("文件回退可能已经应用到工作区。确认会保留回退并提交会话边界；撤销会尝试还原暂存回退前的文件。请先检查后续编辑。",
                    style = MaterialTheme.typography.bodySmall)
                state.files.forEach { file ->
                    DsHairlineDivider()
                    Text(file.path, style = MaterialTheme.typography.labelMedium)
                    Text("+${file.additions?.toString() ?: "?"}  −${file.deletions?.toString() ?: "?"}",
                        style = MaterialTheme.typography.labelSmall)
                    if (file.patch.isNotBlank()) ai.antigem.ui.checkpoint.DiffBlock(file.patch)
                }
                if (state.files.isEmpty()) Text("服务未返回文件变更记录。", style = MaterialTheme.typography.bodySmall)
                DsButton(text = "确认回退", kind = DsButtonKind.PRIMARY, enabled = enabled,
                    onClick = { confirmation = true })
                DsButton(text = "撤销暂存回退", kind = DsButtonKind.TEXT, enabled = enabled,
                    onClick = { confirmation = false })
            }
        }
    }
    confirmation?.let { commit ->
        DsConfirmDialog(
            title = if (commit) "确认原生回退" else "撤销原生回退",
            confirmLabel = if (commit) "确认" else "撤销回退",
            dismissLabel = "取消",
            message = if (commit) "提交会话回退边界，后续历史可能被移除。"
                else "将尝试恢复暂存前的文件，可能覆盖回退后的编辑。",
            destructive = true,
            onDismiss = { confirmation = null },
            onConfirm = {
                confirmation = null
                review = false
                if (enabled) backend.settleNativeRevert(state.sessionId, state.messageId, state.reviewId, commit)
            }
        )
    }
}


/** Additional native controls inside the shared context/usage surface. */
@Composable
fun OpenCodeNativeContextActions(backend: OpenCodeChatBackend, sessionId: String) {
    var snapshot by remember(sessionId) { mutableStateOf<OpenCodeChatBackend.NativeContextSnapshot?>(null) }
    var failed by remember(sessionId) { mutableStateOf(false) }
    var loading by remember(sessionId) { mutableStateOf(false) }
    var refresh by remember(sessionId) { mutableStateOf(0) }
    var expanded by remember(sessionId) { mutableStateOf(false) }
    var confirmation by remember(sessionId) { mutableStateOf(false) }
    val request by backend.nativeCompactionRequest.collectAsState()
    val run by backend.isStreaming.collectAsState()
    val busy = request != null
    androidx.compose.runtime.LaunchedEffect(sessionId, refresh) {
        loading = true
        snapshot = null
        failed = false
        try {
            backend.readNativeContext(sessionId).fold(
                onSuccess = { snapshot = it },
                onFailure = { failed = true }
            )
        } finally { loading = false }
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("原生上下文", style = MaterialTheme.typography.labelMedium)
            Text(when {
                loading -> "正在读取…"
                failed -> "当前不可读取"
                else -> snapshot?.let { "${it.count} 条原生记录" } ?: "尚未读取"
            }, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        DsButton(text = "刷新", kind = DsButtonKind.TEXT, enabled = !loading && !busy,
            onClick = { confirmation = false; refresh++ })
        if (snapshot != null) DsButton(text = if (expanded) "收起" else "查看", kind = DsButtonKind.TEXT,
            onClick = { expanded = !expanded })
    }
    snapshot?.let { value ->
        if (expanded) {
            Text("最近 ${value.entries.size} 条记录 · 不含最终模型请求的全部系统指令与工具定义",
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Column(Modifier.heightIn(max = 160.dp).verticalScroll(rememberScrollState())) {
                value.entries.forEach { entry ->
                    Text(entry.type + if (entry.preview.isBlank()) "" else " · ${entry.preview}",
                        maxLines = 3, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        if (value.canCompact) DsButton(text = "压缩上下文", kind = DsButtonKind.TEXT,
            enabled = !busy && !run && !loading, loading = request == sessionId,
            onClick = { confirmation = true })
    }
    if (confirmation) DsConfirmDialog(
        title = "压缩原生上下文",
        message = "由 OpenCode 生成会话摘要，可能消耗模型额度。不会由应用生成替代摘要。",
        confirmLabel = "压缩", dismissLabel = "取消",
        onDismiss = { confirmation = false },
        onConfirm = {
            confirmation = false
            if (!busy && !run && !loading) snapshot?.let { backend.requestNativeCompaction(it) }
        }
    )
}
