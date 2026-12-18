package ai.antigem.ui.chat

import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.FileDiffEntry
import ai.antigem.domain.model.ToolCall
import ai.antigem.domain.model.ToolType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

private val DIFF_JSON = Json { ignoreUnknownKeys = true; isLenient = true }
private val EDIT_LINE_RANGE_SUFFIX = Regex("""\s*\((?:lines\s+\d+(?:-\d+)?|multi-replace)\)\s*$""", RegexOption.IGNORE_CASE)
private val INLINE_DIFF_SUMMARY_REGEX = Regex("""\(\+(\d+)/-(\d+)\s+lines?\)""", RegexOption.IGNORE_CASE)
private val PATCH_FILE_HEADER = Regex("""^\*\*\* (Add|Update|Delete) File: (.+)$""")
private val WRITE_TOOL_NAMES = setOf("write", "write_file", "write_to_file", "create_file", "create", "save_file")

private data class InputChange(val changeType: String, val added: Int, val removed: Int, val preview: String)

/**
 * Normalizes file edits from every model into the same diff entry shape. Providers with native
 * diff blocks already bypass this, while tool calls such as DSH apply_patch or Claude write/edit
 * still need a real path and +/− counts for the shared change card.
 */
internal fun editToolDiffEntries(tool: ToolCall): List<FileDiffEntry> {
    if (tool.toolType != ToolType.EDIT_FILE) return emptyList()
    val state = ExecutionState.fromLegacyStatus(tool.status)
    if (state == ExecutionState.REJECTED || state == ExecutionState.CANCELED) return emptyList()
    applyPatchText(tool)?.let(::applyPatchDiffEntries)?.takeIf { it.isNotEmpty() }?.let { return it }
    return listOfNotNull(toolEditDiffEntry(tool))
}

private fun applyPatchText(tool: ToolCall): String? {
    val raw = tool.inputRaw?.trim()?.takeIf { it.isNotEmpty() }
        ?: tool.command.trim().takeIf { it.startsWith("{") || it.startsWith("*** Begin Patch") }
        ?: return null
    if (raw.startsWith("*** Begin Patch")) return raw
    val patch = parseJsonObject(raw)?.let { obj ->
        (obj["input"] as? JsonPrimitive)?.contentOrNull ?: (obj["patch"] as? JsonPrimitive)?.contentOrNull
    } ?: return null
    return patch.takeIf { it.contains("*** Begin Patch") }
}

/** Parses apply_patch multi-file syntax, including one patch that updates several files. */
internal fun applyPatchDiffEntries(patch: String): List<FileDiffEntry> {
    val lines = patch.lines()
    val entries = mutableListOf<FileDiffEntry>()
    var index = 0
    while (index < lines.size) {
        val header = PATCH_FILE_HEADER.matchEntire(lines[index].trimEnd())
        if (header == null) {
            index++
            continue
        }
        val kind = header.groupValues[1]
        var path = header.groupValues[2].trim()
        var moved = false
        index++
        val body = mutableListOf<String>()
        while (index < lines.size) {
            val line = lines[index]
            if (PATCH_FILE_HEADER.matches(line) || line == "*** End Patch") break
            if (line.startsWith("*** Move to: ")) {
                path = line.removePrefix("*** Move to: ").trim()
                moved = true
            } else if (!line.startsWith("*** ")) {
                body += line
            }
            index++
        }
        if (path.isBlank()) continue
        val added = body.count { it.startsWith("+") }
        val removed = body.count { it.startsWith("-") }
        val known = kind != "Delete"
        entries += FileDiffEntry(
            path = path,
            changeType = when {
                kind == "Add" -> "add"
                kind == "Delete" -> "delete"
                moved -> "rename"
                else -> "modify"
            },
            addedLines = if (known) added else null,
            removedLines = if (known) removed else null,
            diffPreview = body.joinToString("\n").trimEnd()
        )
    }
    return entries
}

private fun toolEditDiffEntry(tool: ToolCall): FileDiffEntry? {
    val input = parseJsonObject(tool.inputRaw)
    val lowerName = tool.name.lowercase()
    val write = lowerName in WRITE_TOOL_NAMES
    val rawPath = tool.filePaths.firstOrNull { it.isNotBlank() }?.trim()
        ?: inputPath(input)
        ?: tool.command.replace(EDIT_LINE_RANGE_SUFFIX, "").trim().takeIf(::looksLikePlainPath)
        ?: return null
    val preview = tool.output.trimEnd()
    val unified = unifiedCounts(preview)
    val inlineSummary = if (unified == null && preview.isNotBlank()) INLINE_DIFF_SUMMARY_REGEX.find(preview) else null
    val fromInput = if (unified == null && inlineSummary == null) inputChange(input, write) else null
    val added = unified?.first ?: inlineSummary?.groupValues?.get(1)?.toIntOrNull() ?: fromInput?.added
    val removed = unified?.second ?: inlineSummary?.groupValues?.get(2)?.toIntOrNull() ?: fromInput?.removed
    return FileDiffEntry(
        path = rawPath,
        changeType = fromInput?.changeType ?: if (write) "add" else "modify",
        addedLines = added,
        removedLines = removed,
        diffPreview = when {
            unified != null -> preview
            fromInput != null -> fromInput.preview
            else -> ""
        }
    )
}

private fun inputPath(input: JsonObject?): String? = input?.let { obj ->
    listOf("file_path", "notebook_path", "path", "filePath", "file", "TargetFile", "AbsolutePath")
        .firstNotNullOfOrNull { key -> obj.str(key)?.trim()?.takeIf { it.isNotEmpty() } }
}

private fun inputChange(input: JsonObject?, write: Boolean): InputChange? {
    if (input == null) return null
    if (write) {
        val content = input.str("content") ?: input.str("CodeContent") ?: input.str("Content") ?: return null
        val lines = contentLines(content)
        return InputChange("add", lines.size, 0, lines.joinToString("\n") { "+$it" })
    }
    val edits = input["edits"] as? JsonArray
    val pairs = if (edits != null && edits.isNotEmpty()) {
        edits.mapNotNull { element ->
            val edit = element as? JsonObject ?: return@mapNotNull null
            val old = edit.str("old_string") ?: return@mapNotNull null
            val new = edit.str("new_string") ?: return@mapNotNull null
            old to new
        }
    } else {
        val old = input.str("old_string") ?: input.str("TargetContent") ?: input.str("Target")
        val new = input.str("new_string") ?: input.str("ReplacementContent") ?: input.str("Replacement")
        if (old != null || new != null) listOf(old.orEmpty() to new.orEmpty()) else emptyList()
    }
    if (pairs.isEmpty()) return null
    var added = 0
    var removed = 0
    val preview = buildString {
        for ((old, new) in pairs) {
            val oldLines = contentLines(old)
            val newLines = contentLines(new)
            removed += oldLines.size
            added += newLines.size
            oldLines.forEach { append('-').append(it).append('\n') }
            newLines.forEach { append('+').append(it).append('\n') }
        }
    }.trimEnd()
    return InputChange("modify", added, removed, preview)
}

private fun contentLines(text: String): List<String> {
    if (text.isEmpty()) return emptyList()
    return text.replace("\r\n", "\n").removeSuffix("\n").split('\n')
}

private fun unifiedCounts(text: String): Pair<Int, Int>? {
    if (text.isBlank()) return null
    var added = 0
    var removed = 0
    var found = false
    text.lineSequence().forEach { line ->
        when {
            line.startsWith("+++ ") || line.startsWith("--- ") -> Unit
            line.startsWith("+") -> { added++; found = true }
            line.startsWith("-") -> { removed++; found = true }
        }
    }
    return if (found) added to removed else null
}

private fun looksLikePlainPath(text: String): Boolean =
    text.isNotEmpty() && !text.contains('\n') && !text.startsWith("{") && !text.startsWith("[") &&
        (text.contains('/') || text.contains('.'))

private fun parseJsonObject(text: String?): JsonObject? =
    text?.trim()?.takeIf { it.startsWith("{") }?.let {
        runCatching { DIFF_JSON.parseToJsonElement(it) as? JsonObject }.getOrNull()
    }

private fun JsonObject.str(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull
