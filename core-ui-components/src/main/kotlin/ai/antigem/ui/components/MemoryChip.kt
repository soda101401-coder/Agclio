package ai.antigem.ui.components

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.core.resources.R
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsStatusTone
import kotlinx.coroutines.ensureActive
import ai.antigem.theme.AntiGemDesign
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.memory.AgentMemory
import ai.antigem.data.memory.MemoryBridgeClient
import kotlinx.coroutines.launch

/** Agent memory: the ```agclio-memory (and legacy ```antigem-memory) blocks agents write in their replies. */
object MemoryBlocks {
    const val LANG = "agclio-memory"
    const val LEGACY_LANG = "antigem-memory"

    fun isMemoryLang(lang: String): Boolean =
        lang.equals(LANG, ignoreCase = true) || lang.equals(LEGACY_LANG, ignoreCase = true)

    private val block = Regex("(?m)^[ \\t]*```(?:$LANG|$LEGACY_LANG)[^\\n]*\\n[\\s\\S]*?^[ \\t]*```[ \\t]*$\\n?")

    /** A reply without its memory blocks (what "Copy" puts on the clipboard). */
    fun strip(text: String): String =
        if (!text.contains(LANG) && !text.contains(LEGACY_LANG)) text
        else block.replace(text, "").replace(Regex("\\n{3,}"), "\n\n")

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

/**
 * An ```agclio-memory block in a reply: a full-width chip instead of the raw block, telling what the bridge did
 * with it (it gets the chat a moment after the turn). Tap to see what the agent wrote; Undo asks first (it cannot be
 * redone). [complete]: the block's closing fence arrived.
 */
@Composable
fun MemoryChipView(body: String, complete: Boolean, modifier: Modifier = Modifier) {
    val info = remember(body) { MemoryBlocks.parse(body) }
    val key = remember(body) { MemoryBridgeClient.blockKey(body) }
    val enabled by AgentMemory.enabled.collectAsState()
    val changes by AgentMemory.changes.collectAsState()
    val currentScope = observedPersistenceStorageScope()
    val storageScope = remember(key) { currentScope }
    val scopeMatches = storageScope == currentScope && MemoryBridgeClient.canUndoLegacyBlock(storageScope)
    var status by remember(key) { mutableStateOf<MemoryBridgeClient.Applied?>(null) }
    var asked by remember(key) { mutableStateOf(false) }
    var busy by remember(key) { mutableStateOf(false) }
    var error by remember(key) { mutableStateOf<String?>(null) }
    val detailed = LocalChatDisplayMode.current == ai.antigem.domain.model.ChatDisplayMode.DETAILED
    var expanded by remember(key, detailed) { mutableStateOf(detailed) }
    var confirmUndo by remember(key) { mutableStateOf(false) }
    var undoPreview by remember(key, storageScope) { mutableStateOf<MemoryBridgeClient.UndoPreview?>(null) }
    val scope = rememberCoroutineScope()

    val readError = stringResource(R.string.memory_receipt_read_error)
    LaunchedEffect(key, storageScope, complete, enabled, changes, scopeMatches, readError) {
        confirmUndo = false
        undoPreview = null
        if (!complete || !scopeMatches) return@LaunchedEffect
        status = null
        error = null
        asked = false
        // Keep the previous remote opt-in gate for historical block lookups.
        if (storageScope.startsWith("remote:") && !enabled) return@LaunchedEffect
        // The completion handler writes the block; the renderer only reads its receipt.
        val result = MemoryBridgeClient.applied(key, storageScope)
        ensureActive()
        result.onSuccess { status = it }
            .onFailure { error = it.message ?: readError }
        asked = true
    }

    val s = status
    val title = when {
        !complete -> stringResource(R.string.memory_receipt_request)
        !scopeMatches -> stringResource(R.string.memory_receipt_scope_changed)
        storageScope.startsWith("remote:") && !enabled -> stringResource(R.string.memory_receipt_not_read)
        error != null && s == null -> stringResource(R.string.memory_receipt_read_failed)
        s?.found == true && s.undone -> stringResource(R.string.memory_receipt_undone)
        s?.found == true && s.action == "error" -> stringResource(R.string.memory_receipt_save_failed, s.error.orEmpty())
        s?.found == true && s.action == "deleted" -> stringResource(R.string.memory_receipt_deleted)
        s?.found == true && s.action == "updated" -> stringResource(R.string.memory_receipt_updated)
        s?.found == true -> stringResource(R.string.memory_receipt_saved)
        asked -> stringResource(R.string.memory_receipt_no_record)
        else -> stringResource(R.string.memory_receipt_loading)
    }
    val description = s?.description?.takeIf { it.isNotBlank() } ?: info.description
    val localRecord = storageScope.startsWith("local:")
    val canUndo = complete && scopeMatches && (localRecord || enabled) &&
        s?.found == true && !s.undone && s.action in setOf("saved", "updated", "deleted")

    AgentExecutionSurface(active = !asked && complete && scopeMatches,
        modifier = modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            ai.antigem.ui.designsystem.DsDisclosureHeader(
                title = title, expanded = expanded, onToggle = { expanded = !expanded },
                summary = info.file.takeIf { it.isNotBlank() }, compact = true,
                leading = { androidx.compose.material3.Icon(DsRoundedIcons.Memory, null,
                    tint = agentThinkingForeground(), modifier = Modifier.size(16.dp)) }
            )
            error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
            DsExpandableContent(expanded = expanded) {
                Column {
                    DsHairlineDivider()
                    Column(Modifier.fillMaxWidth().padding(horizontal = AntiGemDesign.spacing.md, vertical = AntiGemDesign.spacing.sm)) {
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
                                            MemoryBridgeClient.previewUndo(key, storageScope)
                                                .onSuccess { preview ->
                                                    if (MemoryBridgeClient.canUndoLegacyBlock(storageScope)) {
                                                        undoPreview = preview
                                                        error = null
                                                        confirmUndo = true
                                                    }
                                                }
                                                .onFailure { error = it.message ?: "无法预览记忆撤销" }
                                        } finally { busy = false }
                                    }
                                } else confirmUndo = true
                            },
                            kind = DsButtonKind.TEXT,
                            leadingIcon = DsRoundedIcons.Undo,
                            enabled = !busy,
                            loading = busy,
                            minHeight = 36.dp
                        )
                    }
                        if (description.isNotBlank() && description != info.description) MemoryField("实际描述", description)
                        if (info.delete) {
                            MemoryField("请求删除", info.file.ifBlank { "（无名称）" })
                        } else {
                            MemoryField("名称", info.file)
                            MemoryField("模式", when (info.mode) {
                                "always" -> "始终：每个聊天都会完整带上"
                                "passive" -> "被动：相关时列出"
                                else -> ""
                            })
                            val savedScope = when {
                                s?.id?.startsWith("projects/") == true -> "project"
                                s?.id?.startsWith("global/") == true -> "global"
                                else -> info.scope
                            }
                            MemoryField("范围", when (savedScope) {
                                "project" -> "此项目"
                                "global" -> "所有项目"
                                else -> ""
                            })
                            MemoryField("描述", info.description)
                        }
                        if (s?.found == true && s.id.isNotBlank()) MemoryField("文件", s.id)
                        if (info.text.isNotBlank()) {
                            Spacer(Modifier.height(4.dp))
                            Surface(
                                shape = RoundedCornerShape(AntiGemDesign.radii.sm),
                                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.7f),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                SelectionContainer {
                                    Text(info.text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(AntiGemDesign.spacing.md))
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (confirmUndo && canUndo) {
        val name = info.file.ifBlank { "此记忆" }
        val what = when (s?.action) {
            "deleted" -> "记忆“$name”将恢复到原来的样子。"
            "updated" -> "记忆“$name”将恢复为之前的文本。"
            else -> "记忆“$name”已移除。"
        }
        DsConfirmDialog(
            title = stringResource(R.string.memory_chip_undo_this_memory_change),
            message = if (localRecord)
                "旧记录只保留修改前的内容。请核对当前文件及恢复内容；确认后会按以下预览恢复，可能覆盖后续编辑。"
            else "$what 此操作无法撤销：若要重新保存，请让智能体添加，或在“设置 → 智能体 → 智能体记忆与历史”中添加。",
            confirmEnabled = !busy && scopeMatches && (!localRecord || undoPreview != null),
            content = {
                undoPreview?.let { preview ->
                    Column(Modifier.heightIn(max = 340.dp).verticalScroll(rememberScrollState())) {
                        for (file in preview.changes) {
                            SelectionContainer { Text(file.id, style = MaterialTheme.typography.titleSmall) }
                            MemoryUndoContent("当前内容", file.current, "（文件不存在）")
                            MemoryUndoContent("恢复后内容", file.previous, "（删除文件）")
                            DsHairlineDivider(Modifier.padding(vertical = 8.dp))
                        }
                    }
                }
            },
            confirmLabel = stringResource(R.string.browser_screen_undo),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onConfirm = {
                if (busy || !MemoryBridgeClient.canUndoLegacyBlock(storageScope) || (localRecord && undoPreview == null)) {
                    confirmUndo = false
                    undoPreview = null
                    error = "记忆存储环境或预览已变化，请重新读取。"
                    return@DsConfirmDialog
                }
                val token = undoPreview?.token
                confirmUndo = false
                undoPreview = null
                busy = true
                scope.launch {
                    MemoryBridgeClient.undo(key, storageScope, token)
                        .onSuccess {
                            status = it
                            error = null
                            AgentMemory.changed()

                        }
                        .onFailure { error = it.message ?: "撤销失败" }
                    busy = false
                }
            },
            onDismiss = { confirmUndo = false; undoPreview = null }
        )
    }
}

/** One "label  value" line of an expanded memory chip (nothing when the value is blank). */
@Composable
private fun MemoryField(label: String, value: String) {
    if (value.isBlank()) return
    Row(Modifier.padding(bottom = 4.dp)) {
        Text("$label  ", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f))
        Text(value, fontSize = 12.sp)
    }
}

/** Stack complete content rather than squeeze it beside a label in the undo preview. */
@Composable
private fun MemoryUndoContent(label: String, content: String?, absent: String) {
    Text(label, style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(top = 8.dp))
    SelectionContainer {
        Text(content?.ifEmpty { "（空文件）" } ?: absent, style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp))
    }
}
