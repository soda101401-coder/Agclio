package ai.antigem.ui.drawer

import ai.antigem.core.resources.R
import ai.antigem.domain.model.Conversation
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsIconKind
import ai.antigem.ui.designsystem.DsModalDialog
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSearchField
import android.util.Log
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties

@Composable
internal fun ChatHistoryDrawerDialogs(
    workspaceDetails: Triple<String, String, String?>?,
    onDismissWorkspaceDetails: () -> Unit,
    onOpenProjectInstructions: ((String) -> Unit)?,
    instanceToTerminate: Pair<ai.antigem.data.remote.AgyActiveInstance, String>?,
    onTerminateInstance: (String) -> Unit,
    onDismissTerminateInstance: () -> Unit,
    showExitConfirmDialog: Boolean,
    onDismissExit: () -> Unit,
    conversationToDelete: Conversation?,
    onDeleteConversation: (String) -> Unit,
    onDismissDeleteConversation: () -> Unit
) {
    val context = LocalContext.current
    val workspaceClipboard = LocalClipboardManager.current
    val copyPathLabel = stringResource(R.string.project_context_copy_path)
    val projectInstructionsLabel = stringResource(R.string.project_context_title)

    workspaceDetails?.let { (name, description, localPath) ->
        val canOpenInstructions = localPath != null && onOpenProjectInstructions != null
        DsConfirmDialog(
            title = name,
            message = description,
            confirmLabel = if (canOpenInstructions) projectInstructionsLabel else copyPathLabel,
            dismissLabel = stringResource(android.R.string.cancel),
            onConfirm = {
                onDismissWorkspaceDetails()
                if (canOpenInstructions) {
                    onOpenProjectInstructions?.invoke(localPath!!)
                } else {
                    workspaceClipboard.setText(AnnotatedString(description))
                }
            },
            onDismiss = onDismissWorkspaceDetails,
            content = if (canOpenInstructions) {
                {
                    DsButton(
                        text = copyPathLabel,
                        kind = DsButtonKind.SECONDARY,
                        leadingIcon = DsRoundedIcons.Copy,
                        onClick = {
                            workspaceClipboard.setText(AnnotatedString(description))
                            onDismissWorkspaceDetails()
                        },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            } else null
        )
    }

    if (instanceToTerminate != null) {
        val (inst, title) = instanceToTerminate
        DsConfirmDialog(
            title = stringResource(R.string.chat_history_drawer_active_cli_process),
            confirmLabel = stringResource(R.string.chat_history_drawer_terminate_free_ram),
            dismissLabel = stringResource(R.string.chat_history_drawer_keep_running),
            onConfirm = {
                onTerminateInstance(inst.conversationId)
                onDismissTerminateInstance()
            },
            onDismiss = onDismissTerminateInstance,
            message = stringResource(R.string.chat_history_drawer_a_live_antigravity_cli_process_is_running),
            destructive = true
        ) {
            Surface(
                shape = RoundedCornerShape(AgclioDesign.radii.sm),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(10.dp)) {
                    Text(stringResource(R.string.chat_history_drawer_chat, title.toString()), fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    Text(stringResource(R.string.chat_history_drawer_model, inst.model.toString()), fontSize = 12.sp)
                    Text(stringResource(R.string.chat_history_drawer_uptime_s, inst.uptimeSeconds.toString()), fontSize = 12.sp)
                    if (inst.pid > 0) {
                        Text(stringResource(R.string.connection_status_badge_pid, inst.pid.toString()), fontSize = 12.sp)
                    }
                }
            }
            Text(
                text = stringResource(R.string.chat_history_drawer_terminate_this_instance_to_immediately_free_ram),
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }

    if (showExitConfirmDialog) {
        DsConfirmDialog(
            title = stringResource(R.string.chat_history_drawer_exit_agclio),
            confirmLabel = stringResource(R.string.chat_history_drawer_exit_app),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = {
                onDismissExit()
                try {
                    ai.antigem.data.remote.DataUiBridge.stopForegroundService?.invoke(context)
                } catch (e: Exception) {
                    Log.e("ChatHistoryDrawer", "Error stopping service", e)
                    try {
                        ai.antigem.data.local.LocalServerManager.forceKillAll()
                    } catch (_: Exception) {
                    }
                    try {
                        ai.antigem.data.local.LocalTerminalManager.closeAll()
                    } catch (_: Exception) {
                    }
                    (context as? android.app.Activity)?.finishAffinity()
                    android.os.Process.killProcess(android.os.Process.myPid())
                    kotlin.system.exitProcess(0)
                }
                try {
                    (context as? android.app.Activity)?.finishAffinity()
                } catch (e: Exception) {
                    Log.e("ChatHistoryDrawer", "Error finishing activity", e)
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
                ai.antigem.data.preferences.PinnedChats.setPinned(id, false)
                onDeleteConversation(id)
            },
            onDismiss = onDismissDeleteConversation,
            message = stringResource(
                R.string.chat_history_drawer_are_you_sure_you_want_to_delete,
                (targetConv.title.ifBlank { stringResource(R.string.main_ui_this_conversation) }).toString()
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
    val shape = RoundedCornerShape(8.dp)
    Surface(
        shape = shape,
        color = if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.15f)
            else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
        border = BorderStroke(1.dp, if (selected) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.2f)),
        modifier = Modifier.clip(shape)
            .semantics { this.selected = selected }
            .clickable(role = Role.Button, onClick = onClick),
        content = content
    )
}

@Composable
fun SearchChatsDialog(
    conversations: List<Conversation>,
    currentConversationId: String?,
    onSelectConversation: (String) -> Unit,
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
                val name = java.io.File(clean).name.ifBlank { fallbackWorkspaceName }
                if (!list.contains(name)) list.add(name)
            }
        }
        list
    }

    val results = remember(conversations, query, selectedTimeFilter, selectedWorkspaceFilter) {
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
                    val name = java.io.File(clean).name.ifBlank { fallbackWorkspaceName }
                    name.equals(selectedWorkspaceFilter, ignoreCase = true)
                }
            }

            val matchesQuery = if (query.isBlank()) true else {
                conv.title.contains(query, ignoreCase = true) ||
                        (conv.subagentRole?.contains(query, ignoreCase = true) == true) ||
                        (conv.summary?.contains(query, ignoreCase = true) == true) ||
                        conv.modelId.contains(query, ignoreCase = true)
            }

            matchesTime && matchesWorkspace && matchesQuery
        }
    }

    DsModalDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .imePadding()
                .fillMaxWidth(0.92f)
                .fillMaxHeight(0.82f),
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 6.dp,
            shadowElevation = 12.dp,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(18.dp)
            ) {
                // Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(34.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(MaterialTheme.colorScheme.surfaceVariant),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = DsRoundedIcons.Search,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        Column {
                            Text(
                                text = stringResource(R.string.chat_history_drawer_search_conversations),
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = stringResource(R.string.chat_history_drawer_total_chats_indexed, conversations.size.toString()),
                                fontSize = 11.5.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                            )
                        }
                    }

                    DsIconButton(
                        icon = DsRoundedIcons.Close,
                        label = stringResource(R.string.accounts_ui_close),
                        onClick = onDismiss,
                        modifier = Modifier.size(32.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                        iconSize = 18.dp
                    )
                }

                Spacer(modifier = Modifier.height(14.dp))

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

                Spacer(modifier = Modifier.height(6.dp))

                // Results list
                if (results.isEmpty()) {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        DsEmptyState(
                            icon = DsIconKind.Chat.vector,
                            title = stringResource(R.string.chat_history_drawer_no_conversations_found),
                            subtitle = if (query.isNotBlank()) stringResource(R.string.chat_history_drawer_no_chats_match_try_different_keywords_or, query.toString()) else stringResource(R.string.chat_history_drawer_no_chats_in_this_category)
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        items(results, key = { it.id }) { conv ->
                            val isSelected = conv.id == currentConversationId
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = if (isSelected) MaterialTheme.colorScheme.primary.copy(alpha = 0.1f) else MaterialTheme.colorScheme.surfaceVariant.copy(
                                    alpha = 0.35f
                                ),
                                border = BorderStroke(
                                    1.dp,
                                    if (isSelected) MaterialTheme.colorScheme.primary.copy(alpha = 0.4f) else MaterialTheme.colorScheme.outlineVariant.copy(
                                        alpha = 0.15f
                                    )
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable {
                                        onSelectConversation(conv.id)
                                        onDismiss()
                                    }
                            ) {
                                Column(modifier = Modifier.padding(12.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = conv.title,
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

                                    val convSummary = conv.summary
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
                                            val name = java.io.File(clean).name.ifBlank { fallbackWorkspaceName }
                                            Surface(
                                                modifier = Modifier.weight(1f, fill = false),
                                                shape = RoundedCornerShape(4.dp),
                                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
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
                                            Surface(
                                                modifier = Modifier.weight(1f, fill = false),
                                                shape = RoundedCornerShape(4.dp),
                                                color = MaterialTheme.colorScheme.surfaceVariant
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
}
