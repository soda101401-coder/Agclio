@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package ai.antigem.ui.opencode

import ai.antigem.data.agent.opencode.OpenCodeChatBackend
import ai.antigem.data.agent.opencode.OpenCodeTranscript
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.agents.ApprovalChoice
import ai.antigem.ui.agents.ApprovalItem
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsDisclosureHeader
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsEmptyStateKind
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsInsetBlock
import ai.antigem.ui.designsystem.DsInsetDivider
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSheetHeader
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.dsSheetHeightCap
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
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

/** A reversible boundary is already staged in OpenCode, possibly by another client.
 * This is a review of the actual staged changes, never an instruction to stage files. */
@Composable
fun OpenCodeNativeRevertPanel(backend: OpenCodeChatBackend, sessionId: String?, running: Boolean) {
    val observed by backend.nativeRevert.collectAsState()
    val state = observed?.takeIf { it.sessionId == sessionId } ?: return
    var review by remember(state.sessionId, state.reviewId) { mutableStateOf(false) }
    var confirmation by remember(state.sessionId, state.reviewId, running, state.unavailable, state.busy) { mutableStateOf<Boolean?>(null) }
    val enabled = !running && !state.unavailable && !state.busy
    val subtitle = when {
        state.unavailable -> "状态待同步"
        state.files.isEmpty() -> "会话回退边界待处理"
        else -> "${state.files.size} 个文件的回退变更待确认"
    }
    DsGroupedCard(
        modifier = Modifier.padding(
            horizontal = AgclioDesign.spacing.md,
            vertical = AgclioDesign.spacing.xs
        )
    ) {
        DsSettingsRow(
            title = "OpenCode 待确认回退",
            subtitle = subtitle,
            icon = DsRoundedIcons.Diff,
            trailing = {
                DsButton(
                    text = "查看",
                    kind = DsButtonKind.SECONDARY,
                    size = DsButtonSize.COMPACT,
                    onClick = { review = true }
                )
            },
            onClick = { review = true }
        )
    }
    if (review) {
        DsBottomSheet(onDismiss = { review = false }, skipPartiallyExpanded = true) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .dsSheetHeightCap(0.84f)
                    .padding(horizontal = AgclioDesign.spacing.lg)
                    .padding(bottom = AgclioDesign.spacing.lg),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
            ) {
                DsSheetHeader(
                    title = "原生回退状态",
                    subtitle = if (state.files.isNotEmpty()) "${state.files.size} 个文件" else null
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
                ) {
                    DsHintBanner(
                        text = "文件回退可能已经应用到工作区。确认会保留回退并提交会话边界；撤销会尝试还原暂存回退前的文件。请先检查后续编辑。",
                        tone = DsStatusTone.WARNING
                    )
                    if (state.files.isEmpty()) {
                        DsEmptyState(
                            icon = DsRoundedIcons.Diff,
                            title = "服务未返回文件变更记录",
                            kind = DsEmptyStateKind.INLINE
                        )
                    } else {
                        DsGroupedCard {
                            state.files.forEachIndexed { index, file ->
                                if (index > 0) DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(AgclioDesign.spacing.lg),
                                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
                                ) {
                                    Text(
                                        text = file.path,
                                        style = AgclioDesign.typography.rowTitle,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = "+${file.additions?.toString() ?: "?"}",
                                            style = AgclioDesign.typography.monoBadge,
                                            color = AppColors.success
                                        )
                                        Text(
                                            text = "−${file.deletions?.toString() ?: "?"}",
                                            style = AgclioDesign.typography.monoBadge,
                                            color = AppColors.danger
                                        )
                                    }
                                    if (file.patch.isNotBlank()) {
                                        Spacer(Modifier.height(AgclioDesign.spacing.xs))
                                        ai.antigem.ui.checkpoint.DiffBlock(file.patch)
                                    }
                                }
                            }
                        }
                    }
                }
                DsActionPair(
                    secondaryLabel = "撤销暂存回退",
                    primaryLabel = "确认回退",
                    secondaryEnabled = enabled,
                    primaryEnabled = enabled,
                    onSecondary = { confirmation = false },
                    onPrimary = { confirmation = true }
                )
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
    var expanded by remember(sessionId) { mutableStateOf(false) }
    var confirmation by remember(sessionId) { mutableStateOf(false) }
    val request by backend.nativeCompactionRequest.collectAsState()
    val run by backend.isStreaming.collectAsState()
    val busy = request != null
    LaunchedEffect(sessionId) {
        loading = true
        snapshot = null
        failed = false
        try {
            backend.readNativeContext(sessionId).fold(
                onSuccess = { snapshot = it },
                onFailure = { failed = true }
            )
        } finally {
            loading = false
        }
    }
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
    ) {
        val currentSnapshot = snapshot
        when {
            loading -> DsLoadingRow(label = "正在读取原生上下文…")
            currentSnapshot != null -> {
                DsDisclosureHeader(
                    title = "原生上下文",
                    summary = "${currentSnapshot.count} 条原生记录",
                    expanded = expanded,
                    onToggle = { expanded = !expanded }
                )
            }
            else -> {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = AgclioDesign.spacing.sm, vertical = AgclioDesign.spacing.xs),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "原生上下文",
                        style = AgclioDesign.typography.rowTitle,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = if (failed) "当前不可读取" else "尚未读取",
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
        currentSnapshot?.let { value ->
            DsExpandableContent(expanded = expanded) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
                ) {
                    Text(
                        text = "最近 ${value.entries.size} 条记录 · 不含最终模型请求的全部系统指令与工具定义",
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (value.entries.isNotEmpty()) {
                        DsInsetBlock(
                            modifier = Modifier.fillMaxWidth(),
                            radius = AgclioDesign.radii.md
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 180.dp)
                                    .verticalScroll(rememberScrollState())
                            ) {
                                value.entries.forEachIndexed { index, entry ->
                                    if (index > 0) DsHairlineDivider()
                                    Text(
                                        text = entry.type + if (entry.preview.isBlank()) "" else " · ${entry.preview}",
                                        maxLines = 3,
                                        overflow = TextOverflow.Ellipsis,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(
                                                horizontal = AgclioDesign.spacing.md,
                                                vertical = AgclioDesign.spacing.sm
                                            )
                                    )
                                }
                            }
                        }
                    }
                }
            }
            if (value.canCompact) {
                DsButton(
                    text = "压缩上下文",
                    kind = DsButtonKind.SECONDARY,
                    size = DsButtonSize.COMPACT,
                    enabled = !busy && !run && !loading,
                    loading = request == sessionId,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { confirmation = true }
                )
            }
        }
    }
    if (confirmation) {
        DsConfirmDialog(
            title = "压缩原生上下文",
            message = "由 OpenCode 生成会话摘要，可能消耗模型额度。不会由应用生成替代摘要。",
            confirmLabel = "压缩",
            dismissLabel = "取消",
            onDismiss = { confirmation = false },
            onConfirm = {
                confirmation = false
                if (!busy && !run && !loading) snapshot?.let { backend.requestNativeCompaction(it) }
            }
        )
    }
}
