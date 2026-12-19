package ai.antigem.ui.drawer

import ai.antigem.core.resources.R
import ai.antigem.ui.chat.acpBrand
import ai.antigem.domain.model.Conversation
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.AppMotion
import ai.antigem.theme.isAppInDarkTheme
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import ai.antigem.ui.components.AcpAgentIcon
import ai.antigem.ui.components.AgentBrandLogo
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.BrandLogo
import ai.antigem.ui.components.BrandLogoTone
import ai.antigem.ui.components.BrandMarks
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.components.ConversationExportHelper
import ai.antigem.ui.components.ConversationShareHelper
import ai.antigem.ui.components.label
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsRollingText
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.dsSoftSelectedFill
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.Calendar
import java.util.Date

@Composable
private fun historyDate(timestamp: Long): String {
    val context = LocalContext.current
    val date = Date(timestamp)
    val yesterday = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
    val day = Calendar.getInstance().apply { timeInMillis = timestamp }
    return when {
        android.text.format.DateUtils.isToday(timestamp) ->
            android.text.format.DateFormat.getTimeFormat(context).format(date)
        day.get(Calendar.YEAR) == yesterday.get(Calendar.YEAR) &&
            day.get(Calendar.DAY_OF_YEAR) == yesterday.get(Calendar.DAY_OF_YEAR) ->
            android.text.format.DateUtils.getRelativeTimeSpanString(
                timestamp, System.currentTimeMillis(), android.text.format.DateUtils.DAY_IN_MILLIS
            ).toString()
        else -> android.text.format.DateUtils.formatDateTime(
            context, timestamp, android.text.format.DateUtils.FORMAT_SHOW_DATE
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ChatHistoryItemRow(
    conv: Conversation,
    isSelected: Boolean,
    activeInst: ai.antigem.data.remote.AgyActiveInstance?,
    isActivelyRunning: Boolean,
    isScheduledOrBackground: Boolean,
    depth: Int = 0,
    displayName: String = conv.title,
    showAgentLogo: Boolean = true,
    subagents: List<Conversation> = emptyList(),
    isSubagentsExpanded: Boolean = false,
    onToggleSubagents: (() -> Unit)? = null,
    onSelectConversation: (String) -> Unit,
    onForkConversation: (String) -> Unit,
    onHandoffConversation: (Conversation) -> Unit = {},
    canFork: Boolean,
    onRequestDelete: (Conversation) -> Unit,
    onTerminateInstance: (ai.antigem.data.remote.AgyActiveInstance, String) -> Unit,
    /** Pinned to the top of the list: a small pin shows next to the time. */
    isPinned: Boolean = false,
    /** Pins / unpins from the ⋮ menu; null (sub-agent rows) hides the item. */
    onTogglePin: (() -> Unit)? = null,
    claudeActions: ClaudeDrawerActions? = null,
    isNeedsYou: Boolean = conv.awaitingApproval || conv.waitingStepCount > 0,
    onInlineApprove: ((Conversation, (Boolean) -> Unit) -> Unit)? = null,
    onInlineDeny: ((Conversation, (Boolean) -> Unit) -> Unit)? = null,
    onStopConversation: ((String) -> Unit)? = null
) {
    var menuExpanded by remember(conv.id) { mutableStateOf(false) }
    var pendingMenuAction by remember(conv.id) { mutableStateOf<(() -> Unit)?>(null) }
    val isDark = isAppInDarkTheme()
    val isSubagent = depth > 0
    val guideLevels = depth.coerceAtMost(4)
    val guideColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (isDark) 0.20f else 0.16f)
    val statusDotColor = when {
        isActivelyRunning -> MaterialTheme.colorScheme.onSurface
        isScheduledOrBackground -> MaterialTheme.colorScheme.onSurfaceVariant
        else -> null
    }
    val neutralSelectedFill = MaterialTheme.colorScheme.onSurface.copy(alpha = if (isDark) 0.09f else 0.056f)
    val hasSubagentToggle = !isSubagent && subagents.isNotEmpty() && onToggleSubagents != null
    val hasRunningSubagents = conv.hasRunningSubagents || conv.hasActiveChildren
    val rowShape = RoundedCornerShape(if (isSubagent) 10.dp else AgclioDesign.radii.md)
    val historyLogoSize = AgclioDesign.iconSizes.md
    val outerModifier = if (isSubagent) {
        val subStart = (42 + (guideLevels - 1) * 10).dp
        Modifier
            .fillMaxWidth()
            .drawBehind {
                repeat(guideLevels) { level ->
                    // Align primary guide bar directly under the center of the parent's 24dp brand icon (15dp + 12dp = 27dp).
                    val offset = (27 + level * 10).dp.toPx()
                    val x = if (layoutDirection == LayoutDirection.Ltr) offset else size.width - offset
                    drawLine(
                        color = guideColor,
                        start = Offset(x, 0f),
                        end = Offset(x, size.height),
                        strokeWidth = 2.dp.toPx(),
                        cap = StrokeCap.Round,
                    )
                }
            }
            .padding(start = subStart, end = 10.dp, top = 1.dp, bottom = 2.dp)
    } else {
        Modifier.fillMaxWidth().padding(horizontal = AgclioDesign.spacing.xs)
    }

    Row(
        modifier = outerModifier
            .clip(rowShape)
            .background(
                when {
                    isSelected -> neutralSelectedFill
                    menuExpanded -> dsSoftSelectedFill()
                    else -> Color.Transparent
                }
            )
            .combinedClickable(
                onClick = { onSelectConversation(conv.id) },
                onLongClickLabel = if (conv.readOnly) null else stringResource(R.string.chat_history_drawer_options),
                onLongClick = if (conv.readOnly) null else {
                    { if (pendingMenuAction == null) menuExpanded = true }
                }
            )
            .heightIn(min = if (isSubagent) 38.dp else AgclioDesign.sizes.touchTarget)
            .padding(
                horizontal = if (isSubagent) 9.dp else 11.dp,
                vertical = if (isSubagent) 7.dp else AgclioDesign.spacing.sm,
            ),
        verticalAlignment = if (hasSubagentToggle) Alignment.Top else Alignment.CenterVertically
    ) {
        if (isSubagent) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .background(
                        color = when {
                            isActivelyRunning -> AppColors.success
                            isSelected -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f)
                            else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.42f)
                        },
                        shape = CircleShape,
                    )
            )
            Spacer(Modifier.width(8.dp))
        } else if (conv.isCloud || showAgentLogo) {
            Box(
                modifier = Modifier
                    .size(24.dp)
                    .padding(top = if (hasSubagentToggle) 1.dp else 0.dp),
                contentAlignment = Alignment.Center,
            ) {
                if (conv.isCloud) {
                    Icon(
                        DsRoundedIcons.Cloud,
                        stringResource(R.string.chat_history_drawer_cloud_chat),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(historyLogoSize),
                    )
                } else {
                    val acpId = conv.acpProvider
                    if (!acpId.isNullOrBlank() && !acpId.equals(conv.agent.name, ignoreCase = true)) {
                        val acpContext = LocalContext.current
                        val acpProviders by remember(acpContext) {
                            ai.antigem.data.agent.acp.AcpPreferences.get(acpContext).providers
                        }.collectAsState()
                        conv.acpBrand(acpProviders)?.let { brand ->
                            AcpAgentIcon(
                                registryId = brand.registryId,
                                name = brand.name,
                                iconUrl = brand.iconUrl,
                                containerSize = AgclioDesign.iconSizes.lg,
                                iconSize = historyLogoSize,
                            )
                        }
                    } else if (conv.paseo && ai.antigem.data.agent.paseo.paseoAgentKind(conv.paseoProvider) == null) {
                        Box(Modifier.semantics { contentDescription = "Paseo" }) {
                            BrandLogo(BrandMarks.PASEO, size = historyLogoSize, tone = BrandLogoTone.BrandColor)
                        }
                    } else {
                        val displayAgent = if (conv.paseo) ai.antigem.data.agent.paseo.paseoAgentKind(conv.paseoProvider) ?: conv.agent else conv.agent
                        Box(Modifier.semantics { contentDescription = displayAgent.label() }) {
                            AgentBrandLogo(displayAgent, size = historyLogoSize, tone = BrandLogoTone.BrandColor)
                        }
                    }
                }
            }
            Spacer(Modifier.width(AgclioDesign.spacing.sm))
        }

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = displayName,
                style = if (isSubagent) {
                    MaterialTheme.typography.bodySmall.copy(fontSize = 13.5.sp)
                } else {
                    MaterialTheme.typography.bodyLarge
                },
                color = when {
                    isSelected -> MaterialTheme.colorScheme.onSurface
                    isSubagent -> MaterialTheme.colorScheme.onSurfaceVariant
                    else -> MaterialTheme.colorScheme.onSurface
                },
                fontWeight = when {
                    isSelected -> if (isSubagent) FontWeight.SemiBold else FontWeight.Medium
                    conv.hasUnread || isNeedsYou -> FontWeight.Medium
                    else -> FontWeight.Normal
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            AgentViewRowSubtitle(
                conv = conv,
                isNeedsYou = isNeedsYou,
                isActivelyRunning = isActivelyRunning,
                isScheduledOrBackground = isScheduledOrBackground,
            )
            if (hasSubagentToggle) {
                val chevronRotation by animateFloatAsState(
                    targetValue = if (isSubagentsExpanded) 180f else 0f,
                    animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, AgclioDesign.reducedMotion),
                    label = "subagent_chevron_rotation",
                )
                Row(
                    modifier = Modifier
                        .padding(top = 3.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .clickable(onClick = onToggleSubagents!!)
                        .padding(top = 2.dp, bottom = 2.dp, end = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    if (hasRunningSubagents) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .background(AppColors.success, CircleShape)
                        )
                    } else {
                        Icon(
                            imageVector = DsRoundedIcons.Branch,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
                            modifier = Modifier.size(12.dp),
                        )
                    }
                    Text(
                        text = stringResource(
                            if (hasRunningSubagents) R.string.chat_history_drawer_subagents_count_active
                            else R.string.chat_history_drawer_subagents_count,
                            subagents.size,
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                    Icon(
                        imageVector = DsRoundedIcons.Down,
                        contentDescription = stringResource(
                            if (isSubagentsExpanded) R.string.chat_history_drawer_collapse_subagents
                            else R.string.chat_history_drawer_expand_subagents
                        ),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.68f),
                        modifier = Modifier
                            .size(12.dp)
                            .graphicsLayer { rotationZ = chevronRotation },
                    )
                }
            }
            if (isNeedsYou && conv.waitingStepIndex != null && (onInlineApprove != null || onInlineDeny != null)) {
                AgentViewInlineApprovalBar(
                    conv = conv,
                    onApprove = onInlineApprove,
                    onDeny = onInlineDeny,
                )
            }
        }

        // At most 2 prioritized trailing cues: (1) primary status cue, (2) concise timestamp or subagent count.
        when {
            isNeedsYou -> {
                Spacer(Modifier.width(6.dp))
                Surface(
                    shape = RoundedCornerShape(4.dp),
                    color = AppColors.warning.copy(alpha = 0.16f)
                ) {
                    Text(
                        text = stringResource(R.string.agclio_chat_shell_pending_confirmation),
                        style = MaterialTheme.typography.labelSmall,
                        color = AppColors.warning,
                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                        maxLines = 1
                    )
                }
            }
            activeInst != null -> {
                Spacer(Modifier.width(6.dp))
                Surface(
                    shape = RoundedCornerShape(4.dp),
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .clickable {
                            onTerminateInstance(activeInst, conv.title)
                        }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .background(MaterialTheme.colorScheme.onSurface, CircleShape)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = stringResource(R.string.agclio_execution_state_running),
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }
            statusDotColor != null -> {
                Spacer(Modifier.width(6.dp))
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .background(statusDotColor, CircleShape)
                )
            }
            conv.hasUnread && !isSelected -> {
                Spacer(Modifier.width(6.dp))
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .background(MaterialTheme.colorScheme.primary, CircleShape)
                )
            }
            isPinned -> {
                Spacer(Modifier.width(6.dp))
                Icon(
                    DsRoundedIcons.Pin,
                    stringResource(R.string.upgrade_201_chat_pinned),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(12.dp)
                )
            }
        }

        if (conv.updatedAt > 0L) {
            Spacer(Modifier.width(6.dp))
            Text(
                historyDate(conv.updatedAt),
                style = if (isSubagent) MaterialTheme.typography.labelSmall else MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1
            )
        } else if (subagents.isNotEmpty()) {
            Spacer(Modifier.width(6.dp))
            DsRollingText(
                text = subagents.size.toString(),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        var showRename by remember { mutableStateOf(false) }
        val isClaudeConv = conv.agent == ai.antigem.domain.model.AgentKind.CLAUDE
        // Claude Code and OpenCode chats: renamed, exported and shared through claudeActions (routed by agent)
        val isAgentConv = conv.agent != ai.antigem.domain.model.AgentKind.AGY
        val clipboardManager = LocalClipboardManager.current
        val context = LocalContext.current

        val scope = rememberCoroutineScope()
        val snackbarHostState = ai.antigem.ui.components.LocalSnackbarHostState.current
        var nativeExport by remember(conv.id) { mutableStateOf<Boolean?>(null) }
        var nativeExportBusy by remember(conv.id) { mutableStateOf(false) }
        nativeExport?.let { sanitize ->
            DsConfirmDialog(
                title = if (sanitize) stringResource(R.string.agclio_chat_shell_export_sanitized_title) else stringResource(R.string.agclio_chat_shell_export_raw_title),
                message = if (sanitize) stringResource(R.string.agclio_chat_shell_export_sanitized_message)
                    else stringResource(R.string.agclio_chat_shell_export_raw_message),
                confirmLabel = stringResource(R.string.agclio_chat_shell_export), dismissLabel = stringResource(R.string.accounts_ui_cancel),
                confirmEnabled = !nativeExportBusy,
                onDismiss = { nativeExport = null },
                onConfirm = {
                    nativeExport = null
                    if (!nativeExportBusy) {
                        nativeExportBusy = true
                        scope.launch {
                            try {
                                val loader = claudeActions?.exportOpenCode ?: error(context.getString(R.string.agclio_chat_shell_native_export_unavailable))
                                val content = loader(conv.id, sanitize).getOrThrow()
                                val name = ConversationExportHelper.saveNativeJson(context, conv.title, content, sanitize).getOrThrow()
                                AppToastHelper.showToast(context.getString(R.string.agclio_chat_shell_native_export_saved, name), ChatToastType.SUCCESS)
                            } catch (failure: Exception) {
                                if (failure is kotlinx.coroutines.CancellationException) throw failure
                                AppToastHelper.showToast(context.getString(R.string.agclio_chat_shell_native_export_failed, failure.message.orEmpty()), ChatToastType.ERROR)
                            } finally { nativeExportBusy = false }
                        }
                    }
                }
            )
        }

        if (showRename && claudeActions != null) {
            var newTitle by remember(conv.id, showRename) { mutableStateOf(conv.title) }
            DsConfirmDialog(
                title = stringResource(R.string.chat_history_drawer_rename_chat),
                confirmLabel = stringResource(R.string.claude_providers_page_save),
                dismissLabel = stringResource(R.string.accounts_ui_cancel),
                confirmEnabled = newTitle.isNotBlank(),
                onConfirm = {
                    claudeActions.rename(conv.id, newTitle)
                    showRename = false
                },
                onDismiss = { showRename = false }
            ) {
                DsTextField(
                    value = newTitle,
                    onValueChange = { newTitle = it },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }

        // a read-only chat (a Claude Code subagent) has nothing to do but open it
        if (!conv.readOnly) Box {
            // Keep a trailing anchor for the shared popup without reserving a menu button.
            Spacer(Modifier.width(1.dp).height(44.dp))

            DsAnchoredPopup(
                expanded = menuExpanded,
                onDismissRequest = { menuExpanded = false },
                maxMenuWidth = 260.dp,
                fitContent = true,
                onClosed = {
                    val action = pendingMenuAction
                    pendingMenuAction = null
                    action?.invoke()
                }
            ) {
                val dismissThen: (() -> Unit) -> () -> Unit = { action ->
                    {
                        if (menuExpanded && pendingMenuAction == null) {
                            pendingMenuAction = action
                            menuExpanded = false
                        }
                    }
                }
                val nativeOpenCode = conv.agent == ai.antigem.domain.model.AgentKind.OPENCODE &&
                    conv.acpProvider == null && !conv.paseo
                if (onTogglePin != null) {
                    DsActionItem(
                        text = { Text(if (isPinned) stringResource(R.string.upgrade_201_chat_unpin) else stringResource(R.string.upgrade_201_chat_pin_to_top)) },
                        leadingIcon = {
                            Icon(
                                imageVector = DsRoundedIcons.Pin,
                                contentDescription = null,
                                modifier = Modifier.size(DsRoundedIcons.popoverSize)
                            )
                        },
                        onClick = dismissThen {
                            onTogglePin()
                            AppToastHelper.showToast(context.getString(if (isPinned) R.string.upgrade_201_chat_chat_unpinned else R.string.upgrade_201_chat_chat_pinned), ChatToastType.SUCCESS)
                        }
                    )
                }
                if (claudeActions != null) {  // every agent: AGY renames go to the daemon annotations
                    DsActionItem(
                        text = { Text(if (conv.acpProvider != null) stringResource(R.string.agclio_chat_shell_rename_local) else stringResource(R.string.agy_cloud_ui_rename)) },
                        leadingIcon = {
                            Icon(
                                imageVector = DsRoundedIcons.Edit,
                                contentDescription = null,
                                modifier = Modifier.size(DsRoundedIcons.popoverSize)
                            )
                        },
                        onClick = dismissThen {
                            showRename = true
                        }
                    )
                }
                if (canFork) DsActionItem(
                    text = { Text(stringResource(R.string.chat_history_drawer_fork_conversation)) },
                    leadingIcon = {
                        Icon(
                            imageVector = DsRoundedIcons.Branch,
                            contentDescription = null,
                            modifier = Modifier.size(DsRoundedIcons.popoverSize)
                        )
                    },
                    onClick = dismissThen {
                        onForkConversation(conv.id)
                    }
                )
                if (!isSubagent && !ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint()) DsActionItem(
                    text = { Text(stringResource(R.string.agclio_chat_shell_switch_engine)) },
                    leadingIcon = {
                        Icon(
                            imageVector = DsRoundedIcons.History,
                            contentDescription = null,
                            modifier = Modifier.size(DsRoundedIcons.popoverSize)
                        )
                    },
                    onClick = dismissThen {
                        onHandoffConversation(conv)
                    }
                )
                if ((isActivelyRunning || conv.isRunning || activeInst != null) &&
                    (activeInst != null || onStopConversation != null)
                ) {
                    DsActionItem(
                        destructive = true,
                        text = { Text(stringResource(R.string.local_automations_stop)) },
                        leadingIcon = {
                            Icon(
                                imageVector = DsRoundedIcons.Stop,
                                contentDescription = null,
                                modifier = Modifier.size(DsRoundedIcons.popoverSize)
                            )
                        },
                        onClick = dismissThen {
                            if (activeInst != null) {
                                onTerminateInstance(activeInst, conv.title)
                            } else {
                                onStopConversation?.invoke(conv.id)
                            }
                        }
                    )
                }
                val supportsMarkUnread = conv.agent == ai.antigem.domain.model.AgentKind.DSH ||
                    (conv.agent == ai.antigem.domain.model.AgentKind.AGY && conv.acpProvider == null && !conv.paseo)
                if (supportsMarkUnread && !conv.hasUnread && !isSelected && claudeActions?.markUnread != null) {
                    DsActionItem(
                        text = { Text(stringResource(R.string.agclio_chat_shell_mark_unread)) },
                        leadingIcon = {
                            Icon(
                                imageVector = DsRoundedIcons.Notifications,
                                contentDescription = null,
                                modifier = Modifier.size(DsRoundedIcons.popoverSize)
                            )
                        },
                        onClick = dismissThen {
                            claudeActions.markUnread.invoke(conv.id)
                        }
                    )
                }
                if (isClaudeConv && claudeActions != null) {
                    DsActionItem(
                        text = { Text(stringResource(R.string.chat_history_drawer_restart_chat)) },
                        leadingIcon = {
                            Icon(
                                imageVector = DsRoundedIcons.Refresh,
                                contentDescription = null,
                                modifier = Modifier.size(DsRoundedIcons.popoverSize)
                            )
                        },
                        onClick = dismissThen {
                            claudeActions.restart(conv.id) { msg ->
                                scope.launch { AppToastHelper.showToast(msg, longDuration = true) }
                            }
                        }
                    )
                }
                if (nativeOpenCode && !isSubagent && !isSelected && !isActivelyRunning && claudeActions?.moveOpenCode != null) {
                    DsActionItem(
                        text = { Text(stringResource(R.string.agclio_chat_shell_move_workspace)) },
                        leadingIcon = {
                            Icon(
                                imageVector = DsRoundedIcons.Folder,
                                contentDescription = null,
                                modifier = Modifier.size(DsRoundedIcons.popoverSize)
                            )
                        },
                        onClick = dismissThen { claudeActions.moveOpenCode?.invoke(conv.id) }
                    )
                }
                ai.antigem.ui.designsystem.DsHairlineDivider(modifier = Modifier.padding(vertical = 2.dp))
                DsActionItem(
                    text = { Text(stringResource(R.string.share_text)) },
                    leadingIcon = {
                        Icon(
                            imageVector = DsRoundedIcons.Share,
                            contentDescription = null,
                            modifier = Modifier.size(DsRoundedIcons.popoverSize)
                        )
                    },
                    onClick = dismissThen {
                        ai.antigem.ui.components.AppToastHelper.showToast(context.getString(R.string.main_ui_preparing_agclio_share), ai.antigem.ui.components.ChatToastType.INFO)
                        scope.launch(Dispatchers.IO) {
                            ConversationShareHelper.shareConversation(
                                context = context,
                                conversationId = conv.id,
                                title = conv.title,
                                activeMessages = if (isAgentConv) claudeActions?.loadMessages?.invoke(conv.id) else null,
                                allowAgyFallback = !isAgentConv,
                                snackbarHostState = snackbarHostState
                            )
                        }
                    }
                )
                for (format in listOf(ConversationExportHelper.ExportFormat.MARKDOWN, ConversationExportHelper.ExportFormat.HTML)) {
                    val markdown = format == ConversationExportHelper.ExportFormat.MARKDOWN
                    DsActionItem(
                        text = { Text(stringResource(if (markdown) R.string.chat_history_drawer_export_markdown_md else R.string.chat_history_drawer_export_standalone_html)) },
                        leadingIcon = {
                            Icon(
                                imageVector = if (markdown) DsRoundedIcons.File else DsRoundedIcons.Code,
                                contentDescription = null,
                                modifier = Modifier.size(DsRoundedIcons.popoverSize)
                            )
                        },
                        onClick = dismissThen {
                            AppToastHelper.showToast(
                                context.getString(if (markdown) R.string.main_ui_exporting_markdown else R.string.main_ui_exporting_html),
                                ChatToastType.INFO
                            )
                            scope.launch(Dispatchers.IO) {
                                ConversationExportHelper.exportConversation(
                                    context = context,
                                    conversationId = conv.id,
                                    title = conv.title,
                                    activeMessages = if (isAgentConv) claudeActions?.loadMessages?.invoke(conv.id) else null,
                                    allowAgyFallback = !isAgentConv,
                                    format = format,
                                    snackbarHostState = snackbarHostState
                                )
                            }
                        }
                    )
                }
                if (nativeOpenCode && claudeActions?.exportOpenCode != null && !nativeExportBusy) {
                    DsActionItem(text = { Text(stringResource(R.string.agclio_chat_shell_export_sanitized)) }, onClick = dismissThen { nativeExport = true })
                    DsActionItem(text = { Text(stringResource(R.string.agclio_chat_shell_export_raw)) }, onClick = dismissThen { nativeExport = false })
                }
                ai.antigem.ui.designsystem.DsHairlineDivider(modifier = Modifier.padding(vertical = 2.dp))
                DsActionItem(
                    text = { Text(stringResource(R.string.chat_history_drawer_copy_conversation_id)) },
                    leadingIcon = {
                        Icon(
                            imageVector = DsRoundedIcons.Copy,
                            contentDescription = null,
                            modifier = Modifier.size(DsRoundedIcons.popoverSize)
                        )
                    },
                    onClick = dismissThen {
                        clipboardManager.setText(AnnotatedString(conv.id))
                        AppToastHelper.showToast(context.getString(R.string.main_ui_conversation_id_copied), ChatToastType.SUCCESS)
                    }
                )
                if (claudeActions != null) {
                    DsActionItem(
                        text = { Text(if (conv.archived) stringResource(R.string.chat_history_drawer_unarchive) else stringResource(R.string.chat_history_drawer_archive)) },
                        leadingIcon = {
                            Icon(
                                imageVector = if (conv.archived) DsRoundedIcons.Unarchive else DsRoundedIcons.Archive,
                                contentDescription = null,
                                modifier = Modifier.size(DsRoundedIcons.popoverSize)
                            )
                        },
                        onClick = dismissThen {
                            val previousArchived = conv.archived
                            val targetArchived = !previousArchived
                            claudeActions.archive(conv.id, targetArchived)
                            AppToastHelper.showNotice(
                                message = context.getString(
                                    if (targetArchived) R.string.main_ui_chat_archived
                                    else R.string.main_ui_chat_unarchived
                                ),
                                type = ChatToastType.SUCCESS,
                                actionLabel = context.getString(R.string.browser_screen_undo),
                                onAction = { claudeActions.archive(conv.id, previousArchived) },
                                dedupeKey = "chat_archive_${conv.id}"
                            )
                        }
                    )
                }
                DsActionItem(
                    destructive = true,
                    text = {
                        Text(
                            stringResource(R.string.chat_history_drawer_delete_conversation_2)
                        )
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = DsRoundedIcons.Delete,
                            contentDescription = null,
                            modifier = Modifier.size(DsRoundedIcons.popoverSize)
                        )
                    },
                    onClick = dismissThen {
                        onRequestDelete(conv)
                    }
                )
            }
        }
    }
}
