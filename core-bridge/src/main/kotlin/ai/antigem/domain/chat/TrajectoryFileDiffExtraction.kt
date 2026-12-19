package ai.antigem.domain.chat

import ai.antigem.domain.model.FileDiffEntry
import ai.antigem.domain.model.ToolCall
import ai.antigem.domain.model.ToolType
import exa.language_server_pb.FileChangeType
import exa.language_server_pb.ReplacementChunk
import exa.language_server_pb.Step
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

private val HUB_ARGS_JSON = Json { ignoreUnknownKeys = true; isLenient = true }
private val HUB_WRITE_TOOL_NAMES = setOf("write_to_file", "write_file", "create_file")

private fun parseHubArgsJson(raw: String?): JsonObject? {
    val trimmed = raw?.trim().orEmpty()
    if (!trimmed.startsWith("{")) return null
    return runCatching { HUB_ARGS_JSON.parseToJsonElement(trimmed) as? JsonObject }.getOrNull()
}

private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

internal fun hubJsonArg(argumentsJson: String?, vararg keys: String): String? {
    val obj = parseHubArgsJson(argumentsJson) ?: return null
    return keys.firstNotNullOfOrNull { key -> obj.str(key)?.takeIf { it.isNotBlank() } }
}

internal fun formatHubReplacementChunks(chunks: List<ReplacementChunk>?): String? {
    if (chunks.isNullOrEmpty()) return null
    val formatted = chunks.mapNotNull { chunk ->
        val target = chunk.target_content
        val replacement = chunk.replacement_content
        if (target.isEmpty() && replacement.isEmpty()) return@mapNotNull null
        buildString {
            if (chunk.start_line > 0 || chunk.end_line > 0) {
                append("--- L${chunk.start_line}-${chunk.end_line}\n+++ Replacement\n")
            }
            if (target.isNotEmpty()) target.lineSequence().forEach { append('-').append(it).append('\n') }
            if (replacement.isNotEmpty()) replacement.lineSequence().forEach { append('+').append(it).append('\n') }
        }.trimEnd()
    }
    return formatted.takeIf { it.isNotEmpty() }?.joinToString("\n\n")
}

internal fun formatHubArgumentsJsonDiff(argumentsJson: String?, isWrite: Boolean): String? {
    val obj = parseHubArgsJson(argumentsJson) ?: return null
    if (isWrite) {
        val content = obj.str("CodeContent") ?: obj.str("Content") ?: obj.str("content") ?: return null
        if (content.isEmpty()) return null
        return content.removeSuffix("\n").lineSequence().joinToString("\n") { "+$it" }
    }
    val chunks = obj["ReplacementChunks"] as? JsonArray
    if (chunks != null && chunks.isNotEmpty()) {
        val parts = chunks.mapNotNull { element ->
            val chunk = element as? JsonObject ?: return@mapNotNull null
            val target = chunk.str("TargetContent") ?: chunk.str("old_string") ?: ""
            val replacement = chunk.str("ReplacementContent") ?: chunk.str("new_string") ?: ""
            if (target.isEmpty() && replacement.isEmpty()) return@mapNotNull null
            buildString {
                if (target.isNotEmpty()) target.removeSuffix("\n").lineSequence().forEach { append('-').append(it).append('\n') }
                if (replacement.isNotEmpty()) replacement.removeSuffix("\n").lineSequence().forEach { append('+').append(it).append('\n') }
            }.trimEnd()
        }
        if (parts.isNotEmpty()) return parts.joinToString("\n\n")
    }
    val target = obj.str("TargetContent") ?: obj.str("Target") ?: obj.str("old_string")
    val replacement = obj.str("ReplacementContent") ?: obj.str("Replacement") ?: obj.str("new_string")
    if (target == null && replacement == null) return null
    return buildString {
        if (!target.isNullOrEmpty()) target.removeSuffix("\n").lineSequence().forEach { append('-').append(it).append('\n') }
        if (!replacement.isNullOrEmpty()) replacement.removeSuffix("\n").lineSequence().forEach { append('+').append(it).append('\n') }
    }.trimEnd().takeIf { it.isNotBlank() }
}

private fun countHubDiffLines(diffText: String): Pair<Int, Int>? {
    if (diffText.isBlank()) return null
    var added = 0
    var removed = 0
    for (line in diffText.lineSequence()) {
        when {
            line.startsWith("+++ ") || line.startsWith("--- ") || line.startsWith("@@") -> Unit
            line.startsWith("+") -> added++
            line.startsWith("-") -> removed++
        }
    }
    return if (added > 0 || removed > 0) added to removed else null
}

/**
 * Projects native AGY Hub file-edit steps (`code_action`, `write_to_file`, `file_change`)
 * directly into [FileDiffEntry] using authoritative proto fields (`diff_stats`, `unified_diff`,
 * `replacement_infos`, `write_to_file.code_content`, and `tool_call.arguments_json`).
 */
internal fun extractHubFileDiffEntry(
    step: Step,
    toolCall: ToolCall,
    argsMap: Map<String, String>,
    argumentsJson: String?,
): FileDiffEntry? {
    if (toolCall.toolType != ToolType.EDIT_FILE) return null
    if (toolCall.status == "REJECTED" || toolCall.status == "CANCELED" || toolCall.status == "TERMINATED") return null

    val codeAct = step.code_action
    val writeF = step.write_to_file
    val fileChange = step.file_change
    val lowerName = toolCall.name.lowercase()
    val isWrite = lowerName in HUB_WRITE_TOOL_NAMES || writeF != null || codeAct?.action_spec?.create_file != null

    val rawPath = listOfNotNull(
        toolCall.filePaths.firstOrNull { it.isNotBlank() },
        writeF?.target_file_uri,
        fileChange?.absolute_path_uri,
        codeAct?.action_result?.edit?.absolute_uri,
        codeAct?.action_result?.edit?.absolute_path_migrate_me_to_uri,
        codeAct?.action_spec?.command?.file_?.absolute_uri,
        codeAct?.action_spec?.create_file?.path?.absolute_uri,
        codeAct?.action_spec?.delete_file?.path?.absolute_uri,
        codeAct?.action_spec?.sed?.path?.absolute_uri,
        argsMap["TargetFile"],
        argsMap["Path"],
        argsMap["path"],
        hubJsonArg(argumentsJson, "TargetFile", "Path", "path", "AbsolutePath", "file_path"),
    ).firstOrNull { it.isNotBlank() }?.removePrefix("file://")?.trim().orEmpty()
    if (rawPath.isBlank()) return null

    val changeType = when {
        codeAct?.action_spec?.delete_file != null ||
            fileChange?.file_change_type == FileChangeType.FILE_CHANGE_TYPE_DELETE -> "delete"
        writeF?.file_created == true ||
            codeAct?.action_spec?.create_file != null ||
            fileChange?.file_change_type == FileChangeType.FILE_CHANGE_TYPE_CREATE ||
            lowerName in HUB_WRITE_TOOL_NAMES -> "add"
        else -> "modify"
    }

    val writeCodeLines = writeF?.code_content.orEmpty()
    val diffPreview = listOfNotNull(
        formatUnifiedDiffLines(codeAct?.action_result?.edit?.diff?.unified_diff?.lines),
        formatUnifiedDiffLines(writeF?.diff?.unified_diff?.lines),
        formatUnifiedDiffLines(fileChange?.diff?.unified_diff?.lines),
        formatHubReplacementChunks(codeAct?.replacement_infos?.mapNotNull { it.original_chunk }),
        formatHubReplacementChunks(fileChange?.replacement_chunks),
        writeCodeLines.takeIf { it.isNotEmpty() }?.joinToString("\n") { "+$it" },
        toolCall.output.takeIf { countHubDiffLines(it) != null },
        formatHubArgumentsJsonDiff(argumentsJson, isWrite = isWrite),
    ).firstOrNull { it.isNotBlank() }.orEmpty()

    val protoStats = codeAct?.diff_stats
    val parsedCounts = countHubDiffLines(diffPreview)
    val (addedLines, removedLines) = when {
        protoStats != null && (protoStats.additions > 0 || protoStats.deletions > 0) ->
            protoStats.additions to protoStats.deletions
        parsedCounts != null -> parsedCounts
        writeCodeLines.isNotEmpty() -> writeCodeLines.size to 0
        protoStats != null -> protoStats.additions to protoStats.deletions
        else -> null to null
    }

    return FileDiffEntry(
        path = rawPath,
        changeType = changeType,
        addedLines = addedLines,
        removedLines = removedLines,
        diffPreview = diffPreview,
    )
}
