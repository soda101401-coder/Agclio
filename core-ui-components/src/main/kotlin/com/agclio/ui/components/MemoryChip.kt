package com.agclio.ui.components

import com.agclio.core.resources.R
import com.agclio.data.memory.AgentMemory
import com.agclio.data.memory.MemoryBridgeClient
import com.agclio.theme.AgclioDesign
import com.agclio.theme.chatContentColors
import com.agclio.ui.designsystem.DsBottomSheet
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsHairlineDivider
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSheetScrollColumn
import com.agclio.ui.designsystem.dsSheetHeightCap
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/** Agent memory: the ```agclio-memory (and legacy ```antigem-memory) blocks agents write in their replies. */
object MemoryBlocks {
    const val LANG = "agclio-memory"
    const val LEGACY_LANG = "antigem-memory"

    fun isMemoryLang(lang: String): Boolean =
        lang.equals(LANG, ignoreCase = true) || lang.equals(LEGACY_LANG, ignoreCase = true)

    private val block = Regex("(?m)^[ \\t]*```(?:$LANG|$LEGACY_LANG)[^\\n]*\\n[\\s\\S]*?^[ \\t]*```[ \\t]*$\\n?")
    private val excessNewlines = Regex("\\n{3,}")

    /** A reply without its memory blocks (what "Copy" puts on the clipboard). */
    fun strip(text: String): String =
        if (!text.contains(LANG) && !text.contains(LEGACY_LANG)) text
        else block.replace(text, "").replace(excessNewlines, "\n\n")

    data class Info(
        val file: String,
        val description: String,
        val delete: Boolean,
        /** always | passive | "" (not given) */
        val mode: String = "",
        /** global | project | "" (not given) */
        val scope: String = "",
        /** The memory's text (after "---"). */
        val text: String = ""
    )

    private val knownKeys = setOf("file", "name", "mode", "scope", "description", "delete")

    /** What the block asks for, read the way the bridge reads it ("key: value" lines, then "---", then the text). */
    fun parse(body: String): Info {
        var file = ""
        var description = ""
        var delete = false
        var mode = ""
        var scope = ""
        val lines = body.replace("\r", "").trim().lines()
        var textFrom = lines.size
        for ((i, raw) in lines.withIndex()) {
            val line = raw.trim()
            if (line == "---") { textFrom = i + 1; break }
            if (line.isEmpty()) continue
            val k = line.substringBefore(':', "").trim().lowercase()
            if (k !in knownKeys) { textFrom = i; break }
            val v = line.substringAfter(':', "").trim()
            when (k) {
                "file", "name" -> file = v
                "description" -> description = v
                "delete" -> delete = v.equals("true", true) || v.equals("yes", true)
                "mode" -> mode = when (v.lowercase()) {
                    "always", "pinned", "default", "always-on" -> "always"
                    "passive", "on-demand", "on demand", "relevant" -> "passive"
                    else -> ""
                }
                "scope" -> scope = when (v.lowercase()) {
                    "global", "all", "all projects", "user", "everywhere" -> "global"
                    "project", "this project", "local" -> "project"
                    else -> ""
                }
            }
        }
        val text = if (textFrom < lines.size) lines.drop(textFrom).joinToString("\n").trim() else ""
        return Info(file.removeSuffix(".md"), description, delete, mode, scope, text)
    }
}

private fun compactMemorySummary(description: String, text: String, file: String): String? {
    val raw = description.trim().ifBlank {
        text.lineSequence()
            .map { it.trim().trimStart('#', '-', '*', '>', ' ').trim() }
            .firstOrNull { it.isNotEmpty() }
            .orEmpty()
    }.ifBlank { file.trim() }
    if (raw.isEmpty()) return null
    val oneLine = raw.replace(Regex("\\s+"), " ").trim()
    return if (oneLine.length > 18) oneLine.take(18).trimEnd() + "…" else oneLine
}

/**
 * An ```agclio-memory block in a reply: a 38dp single-row inline status capsule with a concise
 * summary. Tap to reveal the borderless L0 summary body and scope/undo footer; Undo opens an L3
 * bottom sheet to review current vs. restored content before confirming.
 */
@Composable
fun MemoryChipView(body: String, complete: Boolean, modifier: Modifier = Modifier) {
    val info = remember(body) { MemoryBlocks.parse(body) }
    val key = remember(body) { MemoryBridgeClient.blockKey(body) }
    val enabled by AgentMemory.enabled.collectAsStateWithLifecycle()
    val changes by AgentMemory.changes.collectAsStateWithLifecycle()
    val memoryNamespace = LocalMemoryNamespace.current
    val currentScope = observedPersistenceStorageScope()
    val storageScope = remember(key) { currentScope }
    val scopeMatches = storageScope == currentScope && MemoryBridgeClient.canUndoLegacyBlock(storageScope)
    var status by remember(key, storageScope, memoryNamespace) { mutableStateOf<MemoryBridgeClient.Applied?>(null) }
    var asked by remember(key, storageScope, memoryNamespace) { mutableStateOf(false) }
    var inventoryRevision by remember(storageScope, memoryNamespace) { mutableIntStateOf(0) }
    LaunchedEffect(storageScope, memoryNamespace, scopeMatches, complete) {
        if (scopeMatches && complete) com.agclio.data.memory.MemoryInventoryObservation.observe(storageScope, memoryNamespace).collect {
            inventoryRevision++
        }
    }
    var busy by remember(key) { mutableStateOf(false) }
    var error by remember(key) { mutableStateOf<String?>(null) }
    val detailed = LocalChatDisplayMode.current == com.agclio.domain.model.ChatDisplayMode.DETAILED
    var expanded by remember(key, detailed) { mutableStateOf(detailed) }
    var confirmUndo by remember(key) { mutableStateOf(false) }
    var undoPreview by remember(key, storageScope) { mutableStateOf<MemoryBridgeClient.UndoPreview?>(null) }
    val scope = rememberCoroutineScope()

    val readError = stringResource(R.string.memory_receipt_read_error)
    LaunchedEffect(key, storageScope, memoryNamespace, complete, enabled, changes, inventoryRevision, scopeMatches, readError) {
        confirmUndo = false
        undoPreview = null
        if (!complete || !scopeMatches) return@LaunchedEffect
        // Keep the verified receipt visible while the same owner's read refreshes.
        // Do not turn every native write notification into a loading flash.
        // Keep the previous remote opt-in gate for historical block lookups.
        if (storageScope.startsWith("remote:") && !enabled) return@LaunchedEffect
        // The completion handler writes the block; the renderer only reads its receipt.
        val result = MemoryBridgeClient.applied(key, storageScope, memoryNamespace)
        ensureActive()
        result.onSuccess { status = it; error = null }
            .onFailure { status = null; error = it.message ?: readError }
        asked = true
    }

    val s = status
    val isSaveError = error != null || (s?.found == true && s.action == "error")
    val isSavedSuccess = s?.found == true && !s.undone && s.action in setOf("saved", "updated")
    val title = when {
        !complete -> stringResource(R.string.memory_receipt_request)
        !scopeMatches -> stringResource(R.string.memory_receipt_scope_changed)
        storageScope.startsWith("remote:") && !enabled -> stringResource(R.string.memory_receipt_not_read)
        error != null && s == null -> stringResource(R.string.memory_receipt_read_failed)
        s?.found == true && s.undone -> stringResource(R.string.memory_receipt_undone)
        s?.found == true && s.action == "error" -> stringResource(R.string.memory_receipt_not_saved)
        s?.found == true && s.action == "deleted" -> stringResource(R.string.memory_receipt_deleted)
        s?.found == true && s.action == "updated" -> stringResource(R.string.memory_receipt_updated)
        s?.found == true -> stringResource(R.string.memory_receipt_saved)
        asked -> stringResource(R.string.memory_receipt_no_record)
        else -> stringResource(R.string.memory_receipt_loading)
    }
    val description = s?.description?.takeIf { it.isNotBlank() } ?: info.description
    val briefSummary = remember(description, info.text, info.file) {
        compactMemorySummary(description, info.text, info.file)
    }
    val localRecord = MemoryBridgeClient.isLocalStorageScope(storageScope)
    val canUndo = complete && scopeMatches && (localRecord || enabled) &&
        s?.found == true && !s.undone && s.action in setOf("saved", "updated", "deleted")

    val contentColors = chatContentColors()
    val iconTint = when {
        isSaveError -> contentColors.error
        isSavedSuccess -> contentColors.success
        else -> agentThinkingForeground()
    }
    val savedScope = when {
        s?.id?.startsWith("projects/") == true -> "project"
        s?.id?.startsWith("global/") == true -> "global"
        else -> info.scope
    }
    val projectScopeLabel = stringResource(R.string.memory_scope_project)
    val globalScopeLabel = stringResource(R.string.memory_scope_global)
    val alwaysModeSuffix = stringResource(R.string.memory_mode_always_suffix)
    val defaultMemoryName = stringResource(R.string.memory_default_name)
    val previewUndoFailedMsg = stringResource(R.string.memory_undo_preview_failed)
    val scopeChangedErrorMsg = stringResource(R.string.memory_undo_scope_changed_error)
    val undoFailedMsg = stringResource(R.string.memory_undo_failed)
    val scopeLabel = buildString {
        append(
            when (savedScope) {
                "project" -> projectScopeLabel
                else -> globalScopeLabel
            }
        )
        if (!info.delete && info.mode == "always") append(alwaysModeSuffix)
    }
    val errorDetail = error ?: s?.error?.takeIf { s.found && s.action == "error" && it.isNotBlank() }
    val bodyPreview = when {
        info.delete -> stringResource(R.string.memory_delete_request_preview, info.file.ifBlank { defaultMemoryName })
        info.text.isNotBlank() -> info.text
        description.isNotBlank() -> description
        else -> ""
    }

    ChatInlineStatusCard(
        icon = DsRoundedIcons.Memory,
        title = title,
        summary = briefSummary,
        iconTint = iconTint,
        active = !asked && complete && scopeMatches,
        expanded = expanded,
        onToggle = { expanded = !expanded },
        modifier = modifier,
        expandedContent = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.sm),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
            ) {
                if (!errorDetail.isNullOrBlank()) {
                    Text(
                        text = errorDetail,
                        style = MaterialTheme.typography.bodySmall,
                        color = contentColors.error,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (bodyPreview.isNotBlank()) {
                    SelectionContainer {
                        Text(
                            text = bodyPreview,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 5,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = scopeLabel,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.weight(1f))
                    if (busy || canUndo) {
                        DsButton(
                            text = stringResource(R.string.browser_screen_undo),
                            onClick = {
                                if (busy || !MemoryBridgeClient.canUndoLegacyBlock(storageScope)) return@DsButton
                                undoPreview = null
                                if (localRecord) {
                                    busy = true
                                    scope.launch {
                                        try {
                                            MemoryBridgeClient.previewUndo(key, storageScope, memoryNamespace)
                                                .onSuccess { preview ->
                                                    if (MemoryBridgeClient.canUndoLegacyBlock(storageScope)) {
                                                        undoPreview = preview
                                                        error = null
                                                        confirmUndo = true
                                                    }
                                                }
                                                .onFailure { error = it.message ?: previewUndoFailedMsg }
                                        } finally { busy = false }
                                    }
                                } else {
                                    confirmUndo = true
                                }
                            },
                            kind = DsButtonKind.TEXT,
                            leadingIcon = DsRoundedIcons.Undo,
                            enabled = !busy,
                            loading = busy,
                            minHeight = 36.dp,
                        )
                    }
                }
            }
        },
    )

    if (confirmUndo && canUndo) {
        val name = info.file.ifBlank { defaultMemoryName }
        val what = when (s?.action) {
            "deleted" -> stringResource(R.string.memory_undo_desc_deleted, name)
            "updated" -> stringResource(R.string.memory_undo_desc_updated, name)
            else -> stringResource(R.string.memory_undo_desc_saved, name)
        }
        val confirmEnabled = !busy && scopeMatches && (!localRecord || undoPreview != null)
        DsBottomSheet(
            onDismiss = { confirmUndo = false; undoPreview = null },
            title = stringResource(R.string.memory_chip_undo_this_memory_change),
            footer = {
                Column(Modifier.fillMaxWidth()) {
                    DsHairlineDivider()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.sm),
                        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm, Alignment.End),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        DsButton(
                            text = stringResource(R.string.accounts_ui_cancel),
                            onClick = { confirmUndo = false; undoPreview = null },
                            kind = DsButtonKind.SECONDARY,
                        )
                        DsButton(
                            text = stringResource(R.string.browser_screen_undo),
                            onClick = {
                                if (busy || !MemoryBridgeClient.canUndoLegacyBlock(storageScope) || (localRecord && undoPreview == null)) {
                                    confirmUndo = false
                                    undoPreview = null
                                    error = scopeChangedErrorMsg
                                    return@DsButton
                                }
                                val token = undoPreview?.token
                                confirmUndo = false
                                undoPreview = null
                                busy = true
                                scope.launch {
                                    MemoryBridgeClient.undo(key, storageScope, token, memoryNamespace)
                                        .onSuccess {
                                            status = it
                                            error = null
                                            AgentMemory.changed()
                                        }
                                        .onFailure { error = it.message ?: undoFailedMsg }
                                    busy = false
                                }
                            },
                            kind = DsButtonKind.DANGER,
                            enabled = confirmEnabled,
                        )
                    }
                }
            },
        ) {
            DsSheetScrollColumn(
                modifier = Modifier.dsSheetHeightCap(0.65f),
                contentPadding = PaddingValues(
                    horizontal = AgclioDesign.spacing.md,
                    vertical = AgclioDesign.spacing.sm,
                ),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
            ) {
                Text(
                    text = if (localRecord) {
                        stringResource(R.string.memory_undo_local_notice)
                    } else {
                        stringResource(R.string.memory_undo_remote_notice, what)
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                undoPreview?.let { preview ->
                    for (file in preview.changes) {
                        SelectionContainer {
                            Text(file.id, style = MaterialTheme.typography.titleSmall)
                        }
                        MemoryUndoContent(
                            stringResource(R.string.memory_undo_current_content),
                            file.current,
                            stringResource(R.string.memory_undo_file_missing),
                        )
                        MemoryUndoContent(
                            stringResource(R.string.memory_undo_restored_content),
                            file.previous,
                            stringResource(R.string.memory_undo_file_deleted),
                        )
                        DsHairlineDivider(Modifier.padding(vertical = 4.dp))
                    }
                }
            }
        }
    }
}

/** Stack complete content rather than squeeze it beside a label in the undo preview. */
@Composable
private fun MemoryUndoContent(label: String, content: String?, absent: String) {
    Text(
        text = label,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 6.dp),
    )
    SelectionContainer {
        Text(
            text = content?.ifEmpty { stringResource(R.string.memory_undo_file_empty) } ?: absent,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        )
    }
}
