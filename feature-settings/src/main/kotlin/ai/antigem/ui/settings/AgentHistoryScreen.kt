package ai.antigem.ui.settings

import ai.antigem.ui.designsystem.DsSectionHeader

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.theme.AntiGemDesign

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import ai.antigem.data.memory.AgentMemory
import ai.antigem.data.memory.MemoryBridgeClient
import ai.antigem.domain.model.AgentKind
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.ui.components.label
import ai.antigem.ui.components.observedPersistenceStorageScope
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsSearchField
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import androidx.compose.material.icons.outlined.History
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Longer than this, a saved chat is shown read-only (a text field that big is too slow to edit). */
private const val HISTORY_EDIT_LIMIT = 300_000

/**
 * Settings → Agents → Agent memory & history → saved chats: every chat the bridge keeps for the agents to look up
 * (the user's messages and the replies, no tool output), grouped by project. Open one to read or edit it, or remove it.
 */
@Composable
fun AgentHistoryScreen() {
    val storageScope = observedPersistenceStorageScope()
    key(storageScope) {
        AgentHistoryScopedScreen(storageScope)
    }
}

@Composable
private fun AgentHistoryScopedScreen(storageScope: String) {
    val changes by AgentMemory.changes.collectAsState()
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val scope = rememberCoroutineScope()

    var reload by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(true) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var chats by remember { mutableStateOf<List<MemoryBridgeClient.HistoryChat>>(emptyList()) }

    var filter by remember { mutableStateOf("") }
    var open by remember { mutableStateOf<MemoryBridgeClient.HistoryChat?>(null) }

    var clearTarget by remember { mutableStateOf<List<MemoryBridgeClient.HistoryChat>?>(null) }
    val confirmClear = clearTarget != null
    var clearing by remember { mutableStateOf(false) }
    var clearError by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    var archiveBusy by remember { mutableStateOf(false) }
    var archivePicking by remember { mutableStateOf(false) }
    var archiveExportText by remember { mutableStateOf<String?>(null) }
    var pendingImport by remember { mutableStateOf<android.net.Uri?>(null) }
    var archiveError by remember { mutableStateOf<String?>(null) }
    var archiveNotice by remember { mutableStateOf<String?>(null) }
    val archiveFailure = stringResource(R.string.agclio_history_archive_failed)
    val archiveDone = stringResource(R.string.agclio_history_export_complete)
    val archiveLocked = archiveBusy || archivePicking || pendingImport != null || clearing || confirmClear || open != null
    val historyReady = !loading && loadError == null && storageScope == MemoryBridgeClient.storageScope()
    val exportArchive = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        archivePicking = false
        val payload = archiveExportText
        archiveExportText = null
        if (uri != null && payload != null && storageScope == MemoryBridgeClient.storageScope()) {
            archiveBusy = true
            scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        val stream = context.contentResolver.openOutputStream(uri, "wt")
                            ?: throw java.io.IOException(archiveFailure)
                        stream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                    }
                    archiveNotice = archiveDone
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { archiveError = e.message ?: archiveFailure }
                finally { archiveBusy = false }
            }
        }
    }
    val importArchive = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        archivePicking = false
        pendingImport = uri.takeIf { storageScope == MemoryBridgeClient.storageScope() }
    }

    LaunchedEffect(changes, reload) {
        loading = true
        val r = MemoryBridgeClient.historyList(storageScope)
        ensureActive()
        r.onSuccess { chats = it; loadError = null }
            .onFailure {
                // A stale inventory is not an authoritative deletion target.
                chats = emptyList()
                clearTarget = null
                loadError = it.message ?: "连不上桥接服务。"
            }
        loading = false
    }

    val q = filter.trim()
    val shown = remember(chats, q) {
        if (q.isEmpty()) chats
        else chats.filter { c ->
            c.title.contains(q, ignoreCase = true) ||
                c.projectName.contains(q, ignoreCase = true) ||
                historyAgentLabel(c.agent).contains(q, ignoreCase = true)
        }
    }
    // One group per project folder, the group with the newest chat first; newest chat first inside a group.
    val groups = remember(shown) {
        shown.groupBy { it.project.trim() }
            .values
            .map { group -> group.sortedByDescending { it.updated } }
            .sortedByDescending { it.first().updated }
    }

    Column(Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).padding(AntiGemDesign.spacing.screenHorizontal)) {
        DsHintBanner(
            text = "旧版对话历史自动同步已停用，以下仅展示已保留的历史记录，可供查看、编辑或后续迁移。",
            tone = DsStatusTone.NEUTRAL
        )

        Spacer(Modifier.height(14.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DsButton(
                text = stringResource(R.string.agclio_history_archive_import),
                kind = DsButtonKind.OUTLINE,
                enabled = !archiveLocked && historyReady,
                modifier = Modifier.weight(1f),
                onClick = {
                    archiveError = null
                    archiveNotice = null
                    archivePicking = true
                    try { importArchive.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) }
                    catch (e: Exception) {
                        archivePicking = false
                        archiveError = e.message ?: archiveFailure
                    }
                }
            )
            DsButton(
                text = stringResource(R.string.agclio_history_archive_export),
                kind = DsButtonKind.OUTLINE,
                enabled = !archiveLocked && historyReady && chats.isNotEmpty(),
                modifier = Modifier.weight(1f),
                onClick = {
                    archiveError = null
                    archiveNotice = null
                    archiveBusy = true
                    scope.launch {
                        try {
                            archiveExportText = MemoryBridgeClient.historyExport(scope = storageScope).getOrThrow()
                            archivePicking = true
                            exportArchive.launch("agclio-history.json")
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) {
                            archiveExportText = null
                            archivePicking = false
                            archiveError = e.message ?: archiveFailure
                        } finally { archiveBusy = false }
                    }
                }
            )
        }
        if (archiveBusy) DsLoadingRow(stringResource(R.string.bridge_ui_checking))
        archiveError?.let { HistoryErrorText(it) }
        archiveNotice?.let { Text(it, style = AntiGemDesign.typography.rowSubtitle, color = muted) }
        Spacer(Modifier.height(14.dp))
        DsSearchField(
            value = filter,
            onValueChange = { filter = it },
            placeholder = stringResource(R.string.agent_history_screen_filter_by_title_project_or_agent),
            clearDescription = stringResource(R.string.custom_system_prompt_dialog_clear),
            modifier = Modifier.fillMaxWidth()
        )

        Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            val count = when {
                chats.isEmpty() -> ""
                q.isEmpty() -> "${chats.size} 条已保存对话"
                else -> "${shown.size} / ${chats.size} 条已保存对话"
            }
            Text(count, style = AntiGemDesign.typography.rowSubtitle, color = muted, modifier = Modifier.weight(1f))
        }
        if (loading) DsLoadingRow(stringResource(R.string.bridge_ui_checking))

        loadError?.let { err ->
            HistoryErrorText(err)
            DsButton(
                text = stringResource(R.string.checkpoint_restore_sheet_try_again),
                onClick = { reload++ },
                kind = DsButtonKind.TEXT,
                minHeight = 36.dp
            )
        }
        if (chats.isEmpty() && !loading && loadError == null) {
            DsEmptyState(
                icon = DsRoundedIcons.History,
                title = stringResource(R.string.agent_history_screen_no_saved_chats_yet)
            )
        }
        if (chats.isNotEmpty() && shown.isEmpty()) {
            Text(stringResource(R.string.agent_history_screen_no_saved_chat_matches, q.toString()), style = AntiGemDesign.typography.rowSubtitle, color = muted, modifier = Modifier.padding(vertical = 8.dp))
        }

        groups.forEach { group ->
            val first = group.first()
            val project = first.project.trim()
            HistoryGroupHeader(
                title = if (project.isBlank()) stringResource(R.string.settings_history_no_folder) else first.projectName.ifBlank { project },
                subtitle = project.ifBlank { null }
            )
            DsSettingsGroup(group.size) { index ->
                val c = group[index]
                HistoryRow(c, onClick = { if (!archiveLocked && historyReady) open = c })
            }
        }

        if (chats.isNotEmpty()) {
            Spacer(Modifier.height(16.dp))
            DsButton(
                text = if (clearing) stringResource(R.string.claude_settings_screen_removing) else stringResource(R.string.agent_history_screen_remove_all_saved_chats),
                onClick = { if (!archiveLocked && historyReady) { clearError = null; clearTarget = chats.toList() } },
                kind = DsButtonKind.OUTLINE,
                enabled = !archiveLocked && historyReady,
                loading = clearing,
                contentColor = MaterialTheme.colorScheme.error
            )
        }
        clearError?.let { HistoryErrorText(it) }
        Spacer(Modifier.height(24.dp))
    }

    open?.let { c ->
        HistoryViewer(chat = c, storageScope = storageScope, onClose = { open = null })
    }

    pendingImport?.let { uri ->
        DsConfirmDialog(
            title = stringResource(R.string.agclio_history_archive_import),
            message = stringResource(R.string.agclio_history_archive_confirm),
            confirmLabel = stringResource(R.string.agclio_history_archive_import),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = {
                pendingImport = null
                archiveBusy = true
                archiveError = null
                archiveNotice = null
                scope.launch {
                    try {
                        val payload = withContext(Dispatchers.IO) {
                            val stream = context.contentResolver.openInputStream(uri)
                                ?: throw java.io.IOException(archiveFailure)
                            stream.use { input ->
                                val out = java.io.ByteArrayOutputStream()
                                val buffer = ByteArray(8192)
                                while (true) {
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    if (out.size() + count > 16 * 1024 * 1024)
                                        throw java.io.IOException("History archive exceeds 16 MiB")
                                    out.write(buffer, 0, count)
                                }
                                val bytes = out.toByteArray()
                                Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()
                            }
                        }
                        val result = MemoryBridgeClient.historyImport(payload, storageScope).getOrThrow()
                        archiveNotice = context.getString(R.string.agclio_history_archive_import_result,
                            result.imported, result.unchanged)
                        AgentMemory.changed()
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) { archiveError = e.message ?: archiveFailure }
                    finally { archiveBusy = false }
                }
            },
            onDismiss = { pendingImport = null }
        )
    }

    clearTarget?.let { target ->
        val n = target.size
        DsConfirmDialog(
            title = if (n == 1) stringResource(R.string.agent_history_screen_remove_1_saved_chat) else stringResource(R.string.agent_history_screen_remove_all_saved_chats_2, n.toString()),
            message = stringResource(R.string.agent_history_screen_they_are_not_saved_again_new_chats),
            confirmLabel = stringResource(R.string.browser_screen_remove),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            confirmEnabled = historyReady && !archiveBusy && !archivePicking && pendingImport == null && open == null && !clearing && chats == target,
            onConfirm = {
                clearTarget = null
                if (!historyReady || archiveBusy || archivePicking || pendingImport != null || open != null || clearing || chats != target) return@DsConfirmDialog
                clearing = true
                clearError = null
                scope.launch {
                    MemoryBridgeClient.historyClear(storageScope, expected = target)
                        .onSuccess { AgentMemory.changed() }
                        .onFailure { clearError = it.message ?: "无法移除已保存的聊天。" }
                    clearing = false
                }
            },
            onDismiss = { clearTarget = null },
            destructive = true
        )
    }
}

@Composable
private fun HistoryGroupHeader(title: String, subtitle: String?) {
    Spacer(Modifier.height(14.dp))
    DsSectionHeader(title)
    if (!subtitle.isNullOrBlank()) {
        Text(
            subtitle, style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis
        )
    }
    Spacer(Modifier.height(8.dp))
}

@Composable
private fun HistoryErrorText(text: String) {
    DsHintBanner(text = text, tone = DsStatusTone.DANGER, modifier = Modifier.padding(vertical = AntiGemDesign.spacing.sm))
}

@Composable
private fun HistoryRow(c: MemoryBridgeClient.HistoryChat, onClick: () -> Unit) {
    val meta = listOfNotNull(
        historyAgentLabel(c.agent).takeIf { it.isNotBlank() },
        historyDay(c.updated),
        historySize(c.size)
    ).joinToString(" · ")
    DsSettingsRow(
        title = c.title.ifBlank { stringResource(R.string.agclio_chat_untitled) },
        subtitle = meta.takeIf { it.isNotBlank() },
        trailingText = if (c.edited) stringResource(R.string.agent_history_screen_edited) else null,
        showChevron = true,
        onClick = onClick
    )
}

/** Reads a saved chat and lets the user edit it (or only read it when it is very long) or remove it. */
@Composable
private fun HistoryViewer(chat: MemoryBridgeClient.HistoryChat, storageScope: String, onClose: () -> Unit) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    var info by remember { mutableStateOf(chat) }
    var loading by remember { mutableStateOf(true) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var original by remember { mutableStateOf("") }
    var text by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var confirmRemove by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var exporting by remember { mutableStateOf(false) }
    var exportPending by remember { mutableStateOf(false) }
    var exportComplete by remember { mutableStateOf(false) }
    val exportFailure = stringResource(R.string.agclio_history_export_failed)
    val busy = saving || removing || exporting || exportPending
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/markdown")) { uri ->
        exportPending = false
        if (uri != null) {
            val snapshot = original
            exporting = true
            error = null
            exportComplete = false
            scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        val stream = context.contentResolver.openOutputStream(uri, "wt")
                            ?: throw java.io.IOException(exportFailure)
                        stream.use { it.write(snapshot.toByteArray(Charsets.UTF_8)) }
                    }
                    exportComplete = true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    error = e.message ?: exportFailure
                } finally {
                    exporting = false
                }
            }
        }
    }

    LaunchedEffect(chat.chatId) {
        loading = true
        val r = MemoryBridgeClient.historyGet(chat.chatId, storageScope)
        ensureActive()
        r.onSuccess { (c, t) ->
            // The bridge sends a bare chat (only the id) when it has no details: keep the list's.
            if (c.file.isNotBlank()) info = c
            original = t
            text = t
            loadError = null
        }.onFailure { loadError = it.message ?: "无法加载聊天。" }
        loading = false
    }

    val tooLarge = original.length > HISTORY_EDIT_LIMIT
    val failed = loadError

    SettingsEditor(
        title = info.title.ifBlank { "无标题聊天" },
        onSave = {
            saving = true
            error = null
            scope.launch {
                MemoryBridgeClient.historySave(chat.chatId, text, storageScope, expected = info to original).onSuccess {
                    AgentMemory.changed()
                    onClose()
                }.onFailure {
                    error = it.message ?: "无法保存聊天。"
                    saving = false
                }
            }
        },
        onBack = { if (!busy) onClose() },
        canSave = !busy && !loading && failed == null && info.file.isNotBlank() && !tooLarge && text != original
    ) {
        Column(Modifier.fillMaxWidth()) {
            val meta = listOfNotNull(
                historyAgentLabel(info.agent).takeIf { it.isNotBlank() },
                info.project.trim().ifBlank { stringResource(R.string.settings_history_no_folder) },
                historyDay(info.started)?.let { "开始于 $it" },
                historyDay(info.updated)?.let { "更新于 $it" }
            ).joinToString("  ·  ")
            Text(meta, style = AntiGemDesign.typography.rowSubtitle, color = muted)
            Spacer(Modifier.height(10.dp))
            when {
                loading -> DsLoadingRow(label = "正在加载聊天…")
                failed != null -> HistoryErrorText(failed)
                tooLarge -> {
                    Text(stringResource(R.string.agent_history_screen_too_large_to_edit_here), style = AntiGemDesign.typography.rowSubtitle, color = muted)
                    Spacer(Modifier.height(6.dp))
                    Surface(
                        shape = RoundedCornerShape(AntiGemDesign.radii.md),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Box(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()).padding(AntiGemDesign.spacing.md)) {
                            Text(original, style = AntiGemDesign.typography.codeBlock)
                        }
                    }
                }
                else -> DsTextField(
                    value = text,
                    onValueChange = { text = it },
                    placeholder = "编辑历史记录内容…",
                    singleLine = false,
                    minLines = 10,
                    maxLines = 18,
                    modifier = Modifier.fillMaxWidth()
                )
            }
            error?.let {
                Spacer(Modifier.height(10.dp))
                DsHintBanner(text = it, tone = DsStatusTone.DANGER)
            }
            Spacer(Modifier.height(8.dp))
            DsButton(
                text = stringResource(R.string.agclio_history_export_markdown),
                onClick = {
                    val filename = info.file.substringAfterLast('/').takeIf {
                        it.endsWith(".md", ignoreCase = true) && it.none { c -> c == '\\' || c.isISOControl() }
                    } ?: "history.md"
                    exportComplete = false
                    exportPending = true
                    try { export.launch(filename) } catch (e: Exception) {
                        exportPending = false
                        error = e.message ?: exportFailure
                    }
                },
                kind = DsButtonKind.OUTLINE,
                enabled = !busy && !loading && failed == null,
                loading = exporting
            )
            if (exportComplete) {
                Text(stringResource(R.string.agclio_history_export_complete), style = AntiGemDesign.typography.rowSubtitle, color = muted)
            }
            Spacer(Modifier.height(8.dp))
            DsButton(
                text = if (removing) stringResource(R.string.claude_settings_screen_removing) else stringResource(R.string.browser_screen_remove),
                onClick = { if (!busy && !loading && failed == null && info.file.isNotBlank()) confirmRemove = true },
                kind = DsButtonKind.TEXT,
                enabled = !busy && !loading && failed == null && info.file.isNotBlank(),
                contentColor = MaterialTheme.colorScheme.error,
                minHeight = 36.dp
            )
        }
    }

    if (confirmRemove) {
        DsConfirmDialog(
            title = stringResource(R.string.agent_history_screen_remove_this_saved_chat),
            message = stringResource(R.string.agent_history_screen_the_agents_can_no_longer_look_it),
            confirmLabel = stringResource(R.string.browser_screen_remove),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            confirmEnabled = !busy && !loading && failed == null && info.file.isNotBlank(),
            onConfirm = {
                confirmRemove = false
                if (busy || loading || failed != null || info.file.isBlank()) return@DsConfirmDialog
                removing = true
                error = null
                scope.launch {
                    MemoryBridgeClient.deleteHistory(chat.chatId, storageScope, expected = info to original).onSuccess {
                        AgentMemory.changed()
                        onClose()
                    }.onFailure {
                        error = it.message ?: "无法移除聊天。"
                        removing = false
                    }
                }
            },
            onDismiss = { confirmRemove = false },
            destructive = true
        )
    }
}

/** "Claude Code" for "claude", "Antigravity" for "agy", …; the raw name for anything else. */
private fun historyAgentLabel(agent: String): String =
    AgentKind.entries.firstOrNull { it.name.equals(agent, ignoreCase = true) }?.label() ?: agent

/** "18 Nov 2026", or null when the bridge sent no time. */
private fun historyDay(ms: Long): String? =
    if (ms <= 0) null else SimpleDateFormat("yyyy年M月d日", Locale.getDefault()).format(Date(ms))

/** "840 B", "12 KB", "1.4 MB"; null when the bridge sent no size. */
private fun historySize(bytes: Long): String? = when {
    bytes <= 0 -> null
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${(bytes + 512) / 1024} KB"
    else -> String.format(Locale.getDefault(), "%.1f MB", bytes / (1024.0 * 1024.0))
}
