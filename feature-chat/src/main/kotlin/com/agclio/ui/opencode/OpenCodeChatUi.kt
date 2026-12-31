@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.agclio.ui.opencode

import com.agclio.core.resources.R
import android.content.res.Resources
import androidx.compose.ui.res.stringResource

import com.agclio.data.agent.opencode.OpenCodeSessionFacade
import com.agclio.data.agent.opencode.OpenCodeTranscript
import com.agclio.domain.model.AgentKind
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppColors
import com.agclio.ui.agents.ApprovalChoice
import com.agclio.ui.agents.ApprovalItem
import com.agclio.ui.designsystem.DsActionPair
import com.agclio.ui.designsystem.DsBottomSheet
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsButtonSize
import com.agclio.ui.designsystem.DsConfirmDialog
import com.agclio.ui.designsystem.DsDisclosureHeader
import com.agclio.ui.designsystem.DsEmptyState
import com.agclio.ui.designsystem.DsEmptyStateKind
import com.agclio.ui.designsystem.DsExpandableContent
import com.agclio.ui.designsystem.DsGroupedCard
import com.agclio.ui.designsystem.DsHairlineDivider
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsInsetBlock
import com.agclio.ui.designsystem.DsInsetDivider
import com.agclio.ui.designsystem.DsLoadingRow
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsSheetHeader
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.designsystem.dsSheetHeightCap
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
import com.agclio.ui.designsystem.DsSpacedColumn

/**
 * OpenCode's permission requests as approval-panel items: allow once, always allow (OpenCode remembers the pattern
 * it suggests, e.g. `git *`), or deny with an optional note for the agent.
 */
fun openCodeApprovalItems(
    res: Resources,
    pending: List<OpenCodeTranscript.Permission>,
    onReply: (OpenCodeTranscript.Permission, String, String?) -> Unit,
): List<ApprovalItem> =
    pending.map { p ->
        val (icon, title) = permissionTitle(res, p.action)
        val resourceTargets = p.resources.joinToString("\n")
        val diff = listOf("diff", "patch").firstNotNullOfOrNull { (p.metadata[it] as? JsonPrimitive)?.contentOrNull }
        ApprovalItem(
            key = p.id,
            agent = AgentKind.OPENCODE,
            icon = icon,
            title = title,
            subtitle = p.action,
            target = if (p.action == "shell") null else resourceTargets.ifBlank { null },
            preview = when {
                p.action == "shell" -> p.resources.joinToString("\n") { "$ $it" }
                !diff.isNullOrBlank() -> diff.lines().take(60).joinToString("\n")
                else -> null
            },
            primary = ApprovalChoice(res.getString(R.string.agclio_chat_approval_allow_once)) { onReply(p, "once", null) },
            directDecision = true,
            cancelFeedback = true,
            always = if (p.save.isEmpty()) listOf(ApprovalChoice(res.getString(R.string.agclio_chat_approval_always, p.action)) { onReply(p, "always", null) })
            else listOf(ApprovalChoice(res.getString(R.string.agclio_chat_approval_always, p.save.joinToString(", ")), res.getString(R.string.agclio_chat_opencode_approval_remember)) { onReply(p, "always", null) }),
            denyPlaceholder = res.getString(R.string.agclio_chat_approval_deny_hint, "OpenCode"),
            onDeny = { onReply(p, "reject", it) }
        )
    }

private fun permissionTitle(res: Resources, action: String): Pair<ImageVector, String> = when (action) {
    "shell", "bash" -> DsRoundedIcons.Terminal to res.getString(R.string.agclio_chat_approval_run_command)
    "edit" -> DsRoundedIcons.Edit to res.getString(R.string.agclio_chat_approval_edit_file)
    "write" -> DsRoundedIcons.Add to res.getString(R.string.agclio_chat_approval_create_file)
    "webfetch" -> DsRoundedIcons.Globe to res.getString(R.string.agclio_chat_approval_fetch_web)
    "websearch" -> DsRoundedIcons.Search to res.getString(R.string.agclio_chat_approval_search_web)
    "read", "list", "glob", "grep" -> DsRoundedIcons.FolderOpen to res.getString(R.string.agclio_chat_approval_read)
    "external_directory" -> DsRoundedIcons.FolderOpen to res.getString(R.string.agclio_chat_approval_external)
    "skill" -> DsRoundedIcons.Extensions to res.getString(R.string.agclio_chat_approval_skill)
    else -> DsRoundedIcons.Security to res.getString(R.string.agclio_chat_approval_allow_target, action)
}

/** A reversible boundary is already staged in OpenCode, possibly by another client.
 * This is a review of the actual staged changes, never an instruction to stage files. */
@Composable
fun OpenCodeNativeRevertPanel(
    observed: OpenCodeSessionFacade.NativeRevertState?,
    sessionId: String?,
    running: Boolean,
    onSettle: (sessionId: String, messageId: String, reviewId: String, commit: Boolean) -> Unit,
) {
    val state = observed?.takeIf { it.sessionId == sessionId } ?: return
    var review by remember(state.sessionId, state.reviewId) { mutableStateOf(false) }
    var confirmation by remember(state.sessionId, state.reviewId, running, state.unavailable, state.busy) { mutableStateOf<Boolean?>(null) }
    val enabled = !running && !state.unavailable && !state.busy
    val subtitle = when {
        state.unavailable -> stringResource(R.string.agclio_native_chat_opencode_sync_pending)
        state.files.isEmpty() -> stringResource(R.string.agclio_native_chat_opencode_revert_pending)
        else -> stringResource(R.string.agclio_native_chat_opencode_revert_files, state.files.size)
    }
    DsGroupedCard(
        modifier = Modifier.padding(
            horizontal = AgclioDesign.spacing.md,
            vertical = AgclioDesign.spacing.xs
        )
    ) {
        DsSettingsRow(
            title = stringResource(R.string.agclio_native_chat_opencode_revert_title),
            subtitle = subtitle,
            icon = DsRoundedIcons.Diff,
            trailing = {
                DsButton(
                    text = stringResource(R.string.agclio_native_chat_view),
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
                    title = stringResource(R.string.agclio_native_chat_opencode_native_revert),
                    subtitle = if (state.files.isNotEmpty()) stringResource(R.string.agclio_native_chat_opencode_file_count, state.files.size) else null
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
                ) {
                    DsHintBanner(
                        text = stringResource(R.string.agclio_native_chat_opencode_revert_detail),
                        tone = DsStatusTone.WARNING
                    )
                    if (state.files.isEmpty()) {
                        DsEmptyState(
                            icon = DsRoundedIcons.Diff,
                            title = stringResource(R.string.agclio_native_chat_opencode_revert_no_files),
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
                                        com.agclio.ui.checkpoint.DiffBlock(file.patch)
                                    }
                                }
                            }
                        }
                    }
                }
                DsActionPair(
                    secondaryLabel = stringResource(R.string.agclio_native_chat_opencode_undo_pending),
                    primaryLabel = stringResource(R.string.agclio_native_chat_opencode_confirm_revert),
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
            title = if (commit) stringResource(R.string.agclio_native_chat_opencode_confirm_native) else stringResource(R.string.agclio_native_chat_opencode_undo_native),
            confirmLabel = if (commit) stringResource(R.string.agclio_native_chat_confirm) else stringResource(R.string.agclio_native_chat_opencode_undo),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            message = if (commit) stringResource(R.string.agclio_native_chat_opencode_confirm_warning)
            else stringResource(R.string.agclio_native_chat_opencode_undo_warning),
            destructive = true,
            onDismiss = { confirmation = null },
            onConfirm = {
                confirmation = null
                review = false
                if (enabled) onSettle(state.sessionId, state.messageId, state.reviewId, commit)
            }
        )
    }
}

/** Additional native controls inside the shared context/usage surface. */
@Composable
fun OpenCodeNativeContextActions(
    sessionId: String,
    request: String?,
    running: Boolean,
    onReadContext: suspend (String) -> Result<OpenCodeSessionFacade.NativeContextSnapshot>,
    onRequestCompaction: (OpenCodeSessionFacade.NativeContextSnapshot) -> Unit,
    blocked: Boolean = false,
    compacting: Boolean = false,
) {
    var snapshot by remember(sessionId) { mutableStateOf<OpenCodeSessionFacade.NativeContextSnapshot?>(null) }
    var failed by remember(sessionId) { mutableStateOf(false) }
    var loading by remember(sessionId) { mutableStateOf(false) }
    var expanded by remember(sessionId) { mutableStateOf(false) }
    var confirmation by remember(sessionId) { mutableStateOf(false) }
    val run = running
    val busy = request != null
    LaunchedEffect(sessionId) {
        loading = true
        snapshot = null
        failed = false
        try {
            onReadContext(sessionId).fold(
                onSuccess = { snapshot = it },
                onFailure = { failed = true }
            )
        } finally {
            loading = false
        }
    }
    DsSpacedColumn(
        modifier = Modifier.fillMaxWidth(),
        verticalSpacing = AgclioDesign.spacing.sm
    ) {
        val currentSnapshot = snapshot
        com.agclio.ui.chat.ContextCompactButton(
            available = currentSnapshot?.canCompact == true,
            busy = blocked || busy || run || loading,
            compacting = compacting || request == sessionId,
            nativeApi = true,
        ) { confirmation = true }
        when {
            loading -> DsLoadingRow(label = stringResource(R.string.agclio_native_chat_opencode_context_loading))
            currentSnapshot != null -> {
                DsDisclosureHeader(
                    title = stringResource(R.string.agclio_native_chat_opencode_native_context),
                    summary = stringResource(R.string.agclio_native_chat_opencode_native_records, currentSnapshot.count),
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
                        text = stringResource(R.string.agclio_native_chat_opencode_native_context),
                        style = AgclioDesign.typography.rowTitle,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = if (failed) stringResource(R.string.agclio_native_chat_opencode_context_unavailable) else stringResource(R.string.agclio_native_chat_opencode_context_unread),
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
                        text = stringResource(R.string.agclio_native_chat_opencode_recent_records, value.entries.size),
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
        }
    }
    if (confirmation) {
        DsConfirmDialog(
            title = stringResource(R.string.agclio_native_chat_opencode_native_compact),
            message = stringResource(R.string.agclio_native_chat_opencode_compact_details),
            confirmLabel = stringResource(R.string.agclio_native_chat_compact),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onDismiss = { confirmation = false },
            onConfirm = {
                confirmation = false
                if (!blocked && !compacting && !busy && !run && !loading) snapshot?.let { onRequestCompaction(it) }
            }
        )
    }
}
