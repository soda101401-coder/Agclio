package com.agclio.ui.drawer

import androidx.compose.foundation.border
import com.agclio.ui.chat.conversationDisplayTitle
import com.agclio.data.session.displayConversationTitle

import com.agclio.ui.designsystem.DsChoiceSurfaceKind

import com.agclio.ui.designsystem.DsChoiceSurface

import com.agclio.core.resources.R
import com.agclio.domain.model.Conversation
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsConfirmDialog
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsLoadingRow
import com.agclio.data.session.toProviderId
import com.agclio.ui.designsystem.DsEmptyState
import com.agclio.ui.designsystem.DsFullScreenDialog
import androidx.compose.runtime.rememberUpdatedState
import com.agclio.ui.designsystem.rememberDsFocusOverlayState
import com.agclio.ui.designsystem.DsIconKind
import com.agclio.ui.designsystem.DsPageFrame
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSearchField
import com.agclio.ui.designsystem.DsTopBar
import com.agclio.ui.designsystem.LocalPageFooterHeight
import com.agclio.ui.designsystem.LocalPageHeaderHeight
import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun ChatHistoryDrawerDialogs(
    showExitConfirmDialog: Boolean,
    onDismissExit: () -> Unit,
    conversationToDelete: Conversation?,
    onDeleteConversation: (String) -> Unit,
    onDismissDeleteConversation: () -> Unit
) {
    val context = LocalContext.current
    if (showExitConfirmDialog) {
        DsConfirmDialog(
            title = stringResource(R.string.chat_history_drawer_exit_agclio),
            confirmLabel = stringResource(R.string.chat_history_drawer_exit_app),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = {
                onDismissExit()
                try {
                    val exit = checkNotNull(com.agclio.data.remote.DataUiBridge.stopForegroundService)
                    exit(context)
                } catch (e: Exception) {
                    Log.e("ChatHistoryDrawer", "Error requesting application exit", e)
                    com.agclio.ui.components.AppToastHelper.showToast(
                        context.getString(R.string.notification_terminal_exit_unconfirmed),
                        com.agclio.ui.components.ChatToastType.ERROR,
                    )
                }
            },
            onDismiss = { onDismissExit() },
            message = stringResource(R.string.chat_history_drawer_do_you_want_to_exit_the_app),
            destructive = true
        )
    }

    if (conversationToDelete != null) {
        val targetConv = conversationToDelete
        DsConfirmDialog(
            title = stringResource(R.string.chat_history_drawer_delete_conversation),
            confirmLabel = stringResource(R.string.browser_screen_delete),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = {
                val id = targetConv.id
                onDismissDeleteConversation()
                onDeleteConversation(id)
            },
            onDismiss = onDismissDeleteConversation,
            message = stringResource(
                R.string.chat_history_drawer_are_you_sure_you_want_to_delete,
                conversationDisplayTitle(targetConv)
            ),
            destructive = true
        )
    }
}

@Composable
private fun formatRelativeTime(timestampMillis: Long): String {
    if (timestampMillis <= 0L) return ""
    val now = System.currentTimeMillis()
    val diff = (now - timestampMillis).coerceAtLeast(0L)
    val minutes = diff / 60_000L
    val hours = diff / 3_600_000L
    val days = diff / 86_400_000L
    val months = days / 30L
    val years = days / 365L

    return when {
        minutes < 1 -> stringResource(R.string.main_ui_now)
        hours < 1 -> stringResource(R.string.main_ui_m, minutes)
        days < 1 -> stringResource(R.string.main_ui_h, hours)
        days < 30 -> stringResource(R.string.main_ui_d, days)
        days < 365 -> stringResource(R.string.main_ui_mo, months.coerceAtLeast(1))
        else -> stringResource(R.string.main_ui_y, years.coerceAtLeast(1))
    }
}

/** Local search filter treatment: preserve the compact history-search appearance. */
@Composable
private fun HistorySearchFilterSurface(
    selected: Boolean,
    onClick: () -> Unit,
    content: @Composable () -> Unit
) {
    val shape = RoundedCornerShape(AgclioDesign.radii.sm)
    Box(
        modifier = Modifier
            .clip(shape)
            .background(
                if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.15f)
                else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
                shape,
            )
            .border(
                1.dp,
                if (selected) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.2f),
                shape,
            )
            .semantics { this.selected = selected }
            .clickable(role = Role.Button, onClick = onClick),
    ) {
        content()
    }
}

@Composable
internal fun SearchChatsDialog(
    historyOwner: HistoryDrawerOwner,
    conversations: List<Conversation>,
    currentConversationId: String?,
    onSelectConversation: (Conversation, String?, String) -> Unit,
    onDismiss: () -> Unit,
    initialQuery: String = ""
) {
    var query by remember(initialQuery) { mutableStateOf(initialQuery) }
    var selectedTimeFilter by remember { mutableStateOf("All") }
    var selectedWorkspaceFilter by remember { mutableStateOf("All") }

    val fallbackWorkspaceName = stringResource(R.string.main_ui_workspace)
    val workspaces = remember(conversations) {
        val list = mutableListOf("All")
        conversations.forEach { conv ->
            if (conv.workspaceUri.isNotBlank()) {
                val clean = conv.workspaceUri.removePrefix("file://").trimEnd('/')
                val name = clean.substringAfterLast('/').ifBlank { fallbackWorkspaceName }
                if (!list.contains(name)) list.add(name)
            }
        }
        list
    }

    val newChatTitle = stringResource(R.string.main_ui_new_chat_title)
    val unknownTitle = stringResource(R.string.main_ui_conversation_title)
    val filtered = remember(conversations, selectedTimeFilter, selectedWorkspaceFilter) {
        val now = System.currentTimeMillis()
        conversations.filter { conv ->
            val matchesTime = when (selectedTimeFilter) {
                "Today" -> (now - conv.updatedAt) < 24 * 3600_000L
                "Past 7d" -> (now - conv.updatedAt) < 7 * 24 * 3600_000L
                "Past 30d" -> (now - conv.updatedAt) < 30L * 24 * 3600_000L
                else -> true
            }

            val matchesWorkspace = when (selectedWorkspaceFilter) {
                "All" -> true
                else -> {
                    val clean = conv.workspaceUri.removePrefix("file://").trimEnd('/')
                    val name = clean.substringAfterLast('/').ifBlank { fallbackWorkspaceName }
                    name.equals(selectedWorkspaceFilter, ignoreCase = true)
                }
            }

            matchesTime && matchesWorkspace
        }
    }
    val search = rememberHistoryMessageSearch(historyOwner, query, filtered)
    val searchState = search.state
    val searchProfile = searchState.scope.substringAfterLast(':')
    val results = remember(filtered, query, searchState, newChatTitle, unknownTitle) {
        val needle = query.trim()
        filtered.filter { conv ->
            needle.isBlank() ||
                conv.displayConversationTitle(newChatTitle, unknownTitle).contains(needle, ignoreCase = true) ||
                (conv.subagentRole?.contains(needle, ignoreCase = true) == true) ||
                (historySearchPublicSummary(conv.summary)?.contains(needle, ignoreCase = true) == true) ||
                conv.modelId.contains(needle, ignoreCase = true) ||
                searchState.hit(searchProfile, conv) != null
        }
    }

    val focusMotion = rememberDsFocusOverlayState()
    val latestDismiss by rememberUpdatedState(onDismiss)
    val dismissWithMotion = { focusMotion.dismiss { latestDismiss() } }

    DsFullScreenDialog(
        onDismissRequest = { latestDismiss() },
        focusOverlayMotion = focusMotion,
    ) {
        DsPageFrame(
            focusOverlayMotion = focusMotion,
            overlayHeader = true,
            header = {
                Column(modifier = Modifier.fillMaxWidth()) {
                    DsTopBar(
                        title = stringResource(R.string.chat_history_drawer_search_conversations),
                        navigationIcon = DsRoundedIcons.Close,
                        navigationDescription = stringResource(R.string.accounts_ui_close),
                        onNavigateBack = dismissWithMotion,
                        applyEdgeMaterial = false
                    )
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 16.dp, bottom = 8.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.chat_history_drawer_total_chats_indexed, conversations.size.toString()),
                            fontSize = 11.5.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                        )
                        Spacer(modifier = Modifier.height(8.dp))

                        // Search input bar
                        DsSearchField(
                            value = query,
                            onValueChange = { query = it },
                            placeholder = stringResource(R.string.chat_history_drawer_search_by_title_topic_or_model),
                            clearDescription = stringResource(R.string.custom_system_prompt_dialog_clear),
                            modifier = Modifier.fillMaxWidth()
                        )

                        Spacer(modifier = Modifier.height(10.dp))

                        // Filter chips (Time & Workspace)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            // Time filters
                            listOf("All", "Today", "Past 7d", "Past 30d").forEach { timeLabel ->
                                val isSelected = selectedTimeFilter == timeLabel
                                HistorySearchFilterSurface(selected = isSelected, onClick = { selectedTimeFilter = timeLabel }) {
                                    Text(
                                        text = stringResource(when (timeLabel) {
                                            "Today" -> R.string.main_ui_today
                                            "Past 7d" -> R.string.main_ui_past_7d
                                            "Past 30d" -> R.string.main_ui_past_30d
                                            else -> R.string.skills_and_plugins_sub_screen_all
                                        }),
                                        fontSize = 11.5.sp,
                                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                        color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(
                                            alpha = 0.8f
                                        ),
                                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp)
                                    )
                                }
                            }

                            if (workspaces.size > 1) {
                                Spacer(modifier = Modifier.width(4.dp))
                                Box(
                                    modifier = Modifier.size(width = 1.dp, height = 16.dp)
                                        .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.2f))
                                )
                                Spacer(modifier = Modifier.width(4.dp))

                                workspaces.forEach { wsName ->
                                    val isSelected = selectedWorkspaceFilter == wsName
                                    HistorySearchFilterSurface(selected = isSelected, onClick = { selectedWorkspaceFilter = wsName }) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                                        ) {
                                            if (wsName != "All") {
                                                Icon(
                                                    imageVector = DsRoundedIcons.Folder,
                                                    contentDescription = null,
                                                    tint = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(
                                                        alpha = 0.6f
                                                    ),
                                                    modifier = Modifier.size(12.dp)
                                                )
                                            }
                                            Text(
                                                text = if (wsName == "All") stringResource(R.string.skills_and_plugins_sub_screen_all) else wsName,
                                                fontSize = 11.5.sp,
                                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                                color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(
                                                    alpha = 0.8f
                                                )
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(10.dp))

                        // Results count
                        Text(
                            text = stringResource(R.string.chat_history_drawer_match, results.size.toString(), (if (results.size != 1) "es" else "").toString()),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                        )
                        if (query.isNotBlank()) {
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                                val status = when {
                                    !searchState.supported -> stringResource(R.string.chat_history_body_search_unavailable)
                                    searchState.failed -> stringResource(R.string.chat_history_body_search_failed, searchState.checked, searchState.total)
                                    else -> stringResource(R.string.chat_history_body_search_progress, searchState.checked, searchState.total, searchState.incomplete)
                                }
                                Text(status, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.weight(1f))
                                if (searchState.running || searchState.stopped || searchState.failed) {
                                    DsButton(
                                        text = stringResource(if (searchState.running) R.string.chat_history_body_search_stop else R.string.chat_history_body_search_more),
                                        kind = DsButtonKind.TEXT,
                                        onClick = if (searchState.running) search.onStop else search.onResume,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        ) {
            val headerHeight = LocalPageHeaderHeight.current
            val footerHeight = LocalPageFooterHeight.current
            // Results list
            if (results.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(top = headerHeight, bottom = footerHeight, start = 16.dp, end = 16.dp),
                    contentAlignment = Alignment.Center
                ) {
                    if (query.isNotBlank() && searchState.running) {
                        DsLoadingRow(label = stringResource(R.string.chat_history_body_search_loading))
                    } else {
                        DsEmptyState(
                            icon = DsIconKind.Chat.vector,
                            title = stringResource(R.string.chat_history_drawer_no_conversations_found),
                            subtitle = if (query.isNotBlank() && !searchState.complete)
                                stringResource(R.string.chat_history_body_search_no_confirmed_match)
                            else if (query.isNotBlank()) stringResource(R.string.chat_history_drawer_no_chats_match_try_different_keywords_or, query)
                            else stringResource(R.string.chat_history_drawer_no_chats_in_this_category)
                        )
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        start = 16.dp,
                        end = 16.dp,
                        top = headerHeight + 6.dp,
                        bottom = footerHeight + 16.dp
                    ),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                        items(results, key = { "${it.toProviderId().wire}:${it.id}" }) { conv ->
                            val bodyHit = searchState.hit(searchProfile, conv)
                            val isSelected = conv.id == currentConversationId
                            DsChoiceSurface(
                                selected = isSelected,
                                onClick = {
                                    onSelectConversation(conv, bodyHit?.messageId, searchState.scope)
                                    onDismiss()
                                },
                                kind = DsChoiceSurfaceKind.PICKER,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(modifier = Modifier.padding(12.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = conversationDisplayTitle(conv),
                                            fontSize = 13.5.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f)
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        val rel = formatRelativeTime(conv.updatedAt)
                                        if (rel.isNotBlank()) {
                                            Text(
                                                text = rel,
                                                fontSize = 11.sp,
                                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f)
                                            )
                                        }
                                    }

                                    val convSummary = bodyHit?.snippet ?: historySearchPublicSummary(conv.summary)
                                    if (!convSummary.isNullOrBlank()) {
                                        Spacer(modifier = Modifier.height(4.dp))
                                        Text(
                                            text = convSummary,
                                            fontSize = 11.5.sp,
                                            lineHeight = 15.sp,
                                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }

                                    Spacer(modifier = Modifier.height(6.dp))

                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        if (conv.workspaceUri.isNotBlank()) {
                                            val clean = conv.workspaceUri.removePrefix("file://").trimEnd('/')
                                            val name = clean.substringAfterLast('/').ifBlank { fallbackWorkspaceName }
                                            val wsBadgeShape = RoundedCornerShape(AgclioDesign.radii.xs)
                                            Box(
                                                modifier = Modifier
                                                    .weight(1f, fill = false)
                                                    .clip(wsBadgeShape)
                                                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f), wsBadgeShape)
                                            ) {
                                                Row(
                                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(3.dp)
                                                ) {
                                                    Icon(
                                                        imageVector = DsRoundedIcons.Folder,
                                                        contentDescription = null,
                                                        modifier = Modifier.size(11.dp),
                                                        tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                                                    )
                                                    Text(
                                                        text = name,
                                                        fontSize = 10.5.sp,
                                                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis
                                                    )
                                                }
                                            }
                                        }

                                        if (conv.modelId.isNotBlank()) {
                                            val modelBadgeShape = RoundedCornerShape(AgclioDesign.radii.xs)
                                            Box(
                                                modifier = Modifier
                                                    .weight(1f, fill = false)
                                                    .clip(modelBadgeShape)
                                                    .background(MaterialTheme.colorScheme.surfaceVariant, modelBadgeShape)
                                            ) {
                                                Text(
                                                    text = conv.modelId.substringAfterLast('/'),
                                                    fontSize = 10.sp,
                                                    fontWeight = FontWeight.Medium,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
                                                )
                                            }
                                        }

                                        if (conv.stepCount > 0) {
                                            Text(
                                                text = stringResource(R.string.chat_history_drawer_turns, conv.stepCount.toString()),
                                                fontSize = 10.5.sp,
                                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f),
                                                maxLines = 1
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
