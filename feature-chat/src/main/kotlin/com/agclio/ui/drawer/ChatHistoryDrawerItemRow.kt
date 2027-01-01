package com.agclio.ui.drawer

import com.agclio.ui.chat.conversationDisplayTitle

import com.agclio.core.resources.R
import com.agclio.ui.chat.acpBrand
import com.agclio.domain.model.Conversation
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppColors
import com.agclio.theme.chatContentColors
import com.agclio.theme.isAppInDarkTheme
import com.agclio.ui.components.AcpAgentIcon
import com.agclio.ui.components.AgentBrandLogo
import com.agclio.ui.components.AppToastHelper
import com.agclio.ui.components.BrandLogo
import com.agclio.ui.components.BrandLogoTone
import com.agclio.ui.components.BrandMarks
import com.agclio.ui.components.ChatToastType
import com.agclio.ui.components.ConversationExportHelper
import com.agclio.ui.components.ConversationShareHelper
import com.agclio.ui.components.label
import com.agclio.ui.designsystem.DsActionItem
import com.agclio.ui.designsystem.DsActivityIndicator
import com.agclio.ui.designsystem.DsAnchoredPopup
import com.agclio.ui.designsystem.DsConfirmDialog
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsInputDialog
import com.agclio.ui.designsystem.dsPressHighlightFill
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.Date

@Composable
internal fun historyDate(timestamp: Long): String {
    val context = LocalContext.current
    return remember(timestamp, context) {
        val date = Date(timestamp)
        if (android.text.format.DateUtils.isToday(timestamp)) {
            android.text.format.DateFormat.getTimeFormat(context).format(date)
        } else {
            android.text.format.DateUtils.formatDateTime(
                context,
                timestamp,
                android.text.format.DateUtils.FORMAT_SHOW_DATE or
                    android.text.format.DateUtils.FORMAT_NUMERIC_DATE or
                    android.text.format.DateUtils.FORMAT_SHOW_TIME,
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ChatHistoryItemRow(
    conv: Conversation,
    isSelected: Boolean,
    isActivelyRunning: Boolean,
    isScheduledOrBackground: Boolean,
    showAgentLogo: Boolean = true,
    showHistoryTime: Boolean,
    subagentCount: Int,
    isSubagent: Boolean = false,
    onOpenSubagents: () -> Unit,
    onSelectConversation: (Conversation) -> Unit,
    onForkConversation: (String) -> Unit,
    onHandoffConversation: (Conversation) -> Unit = {},
    canFork: Boolean,
    canRename: Boolean = true,
    canArchive: Boolean = true,
    canDelete: Boolean = true,
    onRequestDelete: (Conversation) -> Unit,
    /** Pinned to the top of the list: a small pin shows next to the time. */
    isPinned: Boolean = false,
    /** Pins / unpins from the ⋮ menu; null (sub-agent rows) hides the item. */
    onTogglePin: (() -> Unit)? = null,
    claudeActions: ClaudeDrawerActions? = null,
    isNeedsYou: Boolean = conv.awaitingApproval || conv.waitingStepCount > 0,
    onInlineApprove: ((Conversation, (Boolean) -> Unit) -> Unit)? = null,
    onInlineDeny: ((Conversation, (Boolean) -> Unit) -> Unit)? = null,
    prepareStopConversation: ((Conversation) -> (() -> Unit)?)? = null
) {
    val displayTitle = conversationDisplayTitle(conv)
    var menuExpanded by remember(conv.id) { mutableStateOf(false) }
    var menuMounted by remember(conv.id) { mutableStateOf(false) }
    var pendingMenuAction by remember(conv.id) { mutableStateOf<(() -> Unit)?>(null) }
    val isDark = isAppInDarkTheme()
    val activityColor = chatContentColors().activity
    val neutralSelectedFill = MaterialTheme.colorScheme.onSurface.copy(alpha = if (isDark) 0.09f else 0.056f)
    val rowShape = RoundedCornerShape(AgclioDesign.radii.md)
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = AgclioDesign.spacing.xs)
            .clip(rowShape)
            .background(
                when {
                    isSelected -> neutralSelectedFill
                    menuExpanded -> dsPressHighlightFill()
                    else -> Color.Transparent
                }
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier.weight(1f)
                .heightIn(min = AgclioDesign.sizes.touchTarget)
                .combinedClickable(
                    onClick = { onSelectConversation(conv) },
                    onLongClickLabel = if (conv.readOnly) null else stringResource(R.string.chat_history_drawer_options),
                    onLongClick = if (conv.readOnly) null else {
                        {
                            if (pendingMenuAction == null) {
                                menuMounted = true
                                menuExpanded = true
                            }
                        }
                    }
                )
                .padding(horizontal = 11.dp, vertical = AgclioDesign.spacing.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (conv.isCloud || showAgentLogo) {
                Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
                    HistoryConversationLogo(conv)
                }
                Spacer(Modifier.width(AgclioDesign.spacing.sm))
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = displayTitle,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    fontWeight = if (isSelected || conv.hasUnread || isNeedsYou) FontWeight.Medium else FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                AgentViewRowSubtitle(
                    conv = conv,
                    isNeedsYou = isNeedsYou,
                    isActivelyRunning = isActivelyRunning,
                    isScheduledOrBackground = isScheduledOrBackground,
                )
                if (isNeedsYou && conv.waitingStepIndex != null && (onInlineApprove != null || onInlineDeny != null)) {
                    AgentViewInlineApprovalBar(
                        conv = conv,
                        onApprove = onInlineApprove,
                        onDeny = onInlineDeny,
                    )
                }
            }

            // Existing primary status cue; time and child access are independent.
            when {
                isNeedsYou -> {
                    Spacer(Modifier.width(6.dp))
                    val needsYouShape = RoundedCornerShape(AgclioDesign.radii.xs)
                    Box(
                        modifier = Modifier
                            .clip(needsYouShape)
                            .background(AppColors.warning.copy(alpha = 0.16f), needsYouShape)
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
                isActivelyRunning -> {
                    Spacer(Modifier.width(8.dp))
                    DsActivityIndicator(
                        diameter = 16.dp,
                        color = activityColor,
                        delayMillis = 0,
                    )
                }
                isScheduledOrBackground -> {
                    Spacer(Modifier.width(6.dp))
                    Icon(
                        imageVector = DsRoundedIcons.History,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(13.dp),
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

            if (showHistoryTime && conv.updatedAt > 0L) {
                Spacer(Modifier.width(6.dp))
                Text(
                    historyDate(conv.updatedAt),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.widthIn(max = 116.dp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (subagentCount > 0) {
            HistorySubagentCountButton(subagentCount, onOpenSubagents)
        }

        var showRename by remember { mutableStateOf(false) }
        val isClaudeConv = conv.agent == com.agclio.domain.model.AgentKind.CLAUDE
        // Claude Code and OpenCode chats: renamed, exported and shared through claudeActions (routed by agent)
        val isAgentConv = conv.agent != com.agclio.domain.model.AgentKind.AGY
        val clipboardManager = LocalClipboardManager.current
        val context = LocalContext.current

        val scope = rememberCoroutineScope()
        val snackbarHostState = com.agclio.ui.components.LocalSnackbarHostState.current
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
                                val name = ConversationExportHelper.saveNativeJson(context, displayTitle, content, sanitize).getOrThrow()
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
            val initialTitle = remember(conv.id) { conv.title }
            val titleRequired = stringResource(R.string.chat_history_drawer_title_required)
            DsInputDialog(
                title = stringResource(R.string.chat_history_drawer_rename_chat),
                initialValue = initialTitle,
                showFieldLabel = false,
                confirmLabel = stringResource(R.string.claude_providers_page_save),
                dismissLabel = stringResource(R.string.accounts_ui_cancel),
                validator = { value -> titleRequired.takeIf { value.isBlank() } },
                onConfirm = { newTitle ->
                    claudeActions.rename(conv.id, newTitle)
                    showRename = false
                },
                onDismiss = { showRename = false },
            )
        }

        // a read-only chat (a Claude Code subagent) has nothing to do but open it
        if (!conv.readOnly && menuMounted) Box {
            // Keep a trailing anchor for the shared popup without reserving a menu button.
            Spacer(Modifier.width(1.dp).height(44.dp))

            DsAnchoredPopup(
                expanded = menuExpanded,
                onDismissRequest = { menuExpanded = false },
                maxMenuWidth = 260.dp,
                fitContent = true,
                onClosed = {
                    menuMounted = false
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
                val nativeOpenCode = conv.agent == com.agclio.domain.model.AgentKind.OPENCODE &&
                    conv.acpProvider == null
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
                if (claudeActions != null && canRename) {  // every agent: AGY renames go to the daemon annotations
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
                if (!isSubagent && !com.agclio.data.preferences.AuthPreferences.isRemoteEndpoint()) DsActionItem(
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
                val supportsMarkUnread = conv.agent == com.agclio.domain.model.AgentKind.DSH ||
                    (conv.agent == com.agclio.domain.model.AgentKind.AGY && conv.acpProvider == null)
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
                com.agclio.ui.designsystem.DsHairlineDivider(modifier = Modifier.padding(vertical = 2.dp))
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
                        com.agclio.ui.components.AppToastHelper.showToast(context.getString(R.string.main_ui_preparing_agclio_share), com.agclio.ui.components.ChatToastType.INFO)
                        scope.launch(Dispatchers.IO) {
                            ConversationShareHelper.shareConversation(
                                context = context,
                                conversationId = conv.id,
                                title = displayTitle,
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
                                    title = displayTitle,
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
                com.agclio.ui.designsystem.DsHairlineDivider(modifier = Modifier.padding(vertical = 2.dp))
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
                if (claudeActions != null && canArchive) {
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
                if (canDelete) DsActionItem(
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

@Composable
internal fun HistoryConversationLogo(conv: Conversation) {
    val historyLogoSize = AgclioDesign.iconSizes.md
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
                com.agclio.data.agent.acp.AcpPreferences.get(acpContext).providers
            }.collectAsStateWithLifecycle()
            conv.acpBrand(acpProviders)?.let { brand ->
                AcpAgentIcon(
                    registryId = brand.registryId,
                    name = brand.name,
                    iconUrl = brand.iconUrl,
                    containerSize = AgclioDesign.iconSizes.lg,
                    iconSize = historyLogoSize,
                )
            }
        } else {
            val displayAgent = conv.agent
            Box(Modifier.semantics { contentDescription = displayAgent.label() }) {
                AgentBrandLogo(displayAgent, size = historyLogoSize, tone = BrandLogoTone.BrandColor)
            }
        }
    }
}
