package ai.antigem.domain.chat

import ai.antigem.domain.model.ToolCall
import ai.antigem.domain.model.ToolType
import ai.antigem.domain.model.TurnBlock
import exa.language_server_pb.AgentMode
import exa.language_server_pb.BrowserPageMetadata
import exa.language_server_pb.ClickType
import exa.language_server_pb.CortexStepType
import exa.language_server_pb.EditNotebookOperation
import exa.language_server_pb.ExecutionStatusEnum
import exa.language_server_pb.FileChangeType
import exa.language_server_pb.ScrollDirection
import exa.language_server_pb.Step
import exa.language_server_pb.UnifiedDiffLine
import exa.language_server_pb.UnifiedDiffLineType
import org.json.JSONArray
import org.json.JSONObject

internal data class ExtraStepExtraction(
    val toolType: ToolType,
    val command: String,
    val output: String = "",
    val exitCode: Int? = null,
    val filePaths: List<String> = emptyList(),
    val actionTitle: String? = null
)

internal fun formatUnifiedDiffLines(lines: List<UnifiedDiffLine>?): String? {
    if (lines.isNullOrEmpty()) return null
    return lines.joinToString("\n") { line ->
        val text = line.text
        when (line.type) {
            UnifiedDiffLineType.UNIFIED_DIFF_LINE_TYPE_INSERT -> if (text.startsWith("+")) text else "+$text"
            UnifiedDiffLineType.UNIFIED_DIFF_LINE_TYPE_DELETE -> if (text.startsWith("-")) text else "-$text"
            UnifiedDiffLineType.UNIFIED_DIFF_LINE_TYPE_UNCHANGED ->
                if (text.startsWith(" ") || text.startsWith("@@") || text.startsWith("+++") || text.startsWith("---")) text else " $text"
            else -> text
        }
    }
}

private fun cleanUriPath(uri: String?): String = uri?.removePrefix("file://")?.trim().orEmpty()
private fun shortFileName(path: String): String = path.substringAfterLast('/').ifBlank { path }

private fun pageTargetLabel(meta: BrowserPageMetadata?, pageId: String): String {
    val title = meta?.page_title?.trim().orEmpty()
    val url = meta?.url?.trim().orEmpty()
    return when {
        title.isNotBlank() && url.isNotBlank() -> "$title ($url)"
        url.isNotBlank() -> url
        title.isNotBlank() -> title
        pageId.isNotBlank() -> "page $pageId"
        else -> ""
    }
}

private fun parseStringListArg(raw: String?): List<String> {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.isBlank()) return emptyList()
    if (trimmed.startsWith("[")) {
        runCatching {
            val arr = JSONArray(trimmed)
            return (0 until arr.length()).mapNotNull { arr.optString(it).trim().takeIf(String::isNotBlank) }
        }
    }
    return trimmed.split(',', '\n').map { it.trim().trim('"', '\'') }.filter(String::isNotBlank)
}

internal fun formatNotifyUserMarkdown(message: String, paths: List<String>, blockedOnUser: Boolean): String = buildString {
    if (message.isNotBlank()) append(message.trim())
    if (paths.isNotEmpty()) {
        if (isNotEmpty()) append("\n\n")
        append(if (blockedOnUser) "**Files to review (awaiting your review):**\n" else "**Files to review:**\n")
        paths.forEach { path -> append("- `").append(path).append("`\n") }
    } else if (blockedOnUser && isEmpty()) {
        append("Awaiting your input.")
    }
}.trim()

/**
 * Handles high-level AGY steps that map to dedicated TurnBlocks:
 * - `task_boundary` -> [TurnBlock.SystemNotice]
 * - `notify_user` -> [TurnBlock.Text]
 */
internal fun extractExtraStepBlock(
    step: Step,
    stepIndex: Int,
    isStreaming: Boolean,
    blocks: MutableList<TurnBlock>
): Boolean {
    val argsMap = step.generic?.args ?: emptyMap()
    if (step.type == CortexStepType.CORTEX_STEP_TYPE_TASK_BOUNDARY || step.task_boundary != null) {
        val tb = step.task_boundary
        val modeLabel = when (tb?.mode) {
            AgentMode.AGENT_MODE_PLANNING -> "PLANNING"
            AgentMode.AGENT_MODE_EXECUTION -> "EXECUTION"
            AgentMode.AGENT_MODE_VERIFICATION -> "VERIFICATION"
            else -> argsMap["Mode"]?.trim()?.uppercase()?.takeIf { it.isNotBlank() && it != "UNSPECIFIED" }.orEmpty()
        }
        val taskName = tb?.task_name?.takeIf { it.isNotBlank() } ?: argsMap["TaskName"]?.takeIf { it.isNotBlank() }.orEmpty()
        val taskStatus = tb?.task_status?.takeIf { it.isNotBlank() } ?: argsMap["TaskStatus"]?.takeIf { it.isNotBlank() }.orEmpty()
        val taskSummary = tb?.task_summary?.takeIf { it.isNotBlank() }
            ?: tb?.task_summary_with_citations?.takeIf { it.isNotBlank() }
            ?: tb?.delta_summary?.takeIf { it.isNotBlank() }
            ?: argsMap["TaskSummary"]?.takeIf { it.isNotBlank() } ?: ""
        val title = when {
            modeLabel.isNotBlank() && taskName.isNotBlank() -> "[$modeLabel] $taskName"
            taskName.isNotBlank() -> taskName
            modeLabel.isNotBlank() -> "[$modeLabel] Task"
            else -> "Task Boundary"
        }
        val content = listOfNotNull(
            taskStatus.takeIf(String::isNotBlank)?.let { "Status: $it" },
            taskSummary.takeIf(String::isNotBlank)
        ).joinToString("\n\n").ifBlank { title }
        blocks.add(TurnBlock.SystemNotice(stepIndex = stepIndex, title = title, content = content))
        return true
    }

    if (step.type == CortexStepType.CORTEX_STEP_TYPE_NOTIFY_USER || step.notify_user != null) {
        val nu = step.notify_user
        val message = nu?.notification_content?.takeIf { it.isNotBlank() }
            ?: argsMap["Message"]?.takeIf { it.isNotBlank() }
            ?: argsMap["message"]?.takeIf { it.isNotBlank() } ?: ""
        val paths = buildList {
            nu?.review_absolute_uris?.forEach { add(cleanUriPath(it)) }
            parseStringListArg(argsMap["PathsToReview"] ?: argsMap["paths_to_review"]).forEach { add(cleanUriPath(it)) }
            nu?.diffs_uri?.takeIf { it.isNotBlank() }?.let { add(cleanUriPath(it)) }
        }.filter(String::isNotBlank).distinct()
        val blockedOnUser = nu?.is_blocking == true ||
            argsMap["BlockedOnUser"]?.equals("true", ignoreCase = true) == true ||
            argsMap["blocked_on_user"]?.equals("true", ignoreCase = true) == true
        val markdown = formatNotifyUserMarkdown(message, paths, blockedOnUser)
        if (markdown.isNotBlank()) {
            blocks.add(TurnBlock.Text(stepIndex = stepIndex, markdown = markdown, isStreaming = isStreaming))
        }
        return true
    }
    return false
}

internal fun resolveExtraStepRawName(step: Step): String? = when (step.type) {
    CortexStepType.CORTEX_STEP_TYPE_TASK_BOUNDARY -> "task_boundary"
    CortexStepType.CORTEX_STEP_TYPE_NOTIFY_USER -> "notify_user"
    CortexStepType.CORTEX_STEP_TYPE_SHELL_EXEC -> "shell_exec"
    CortexStepType.CORTEX_STEP_TYPE_COMMAND_STATUS -> "command_status"
    CortexStepType.CORTEX_STEP_TYPE_SEND_COMMAND_INPUT -> "send_command_input"
    CortexStepType.CORTEX_STEP_TYPE_READ_TERMINAL -> "read_terminal"
    CortexStepType.CORTEX_STEP_TYPE_TOOL_SEARCH -> "tool_search"
    CortexStepType.CORTEX_STEP_TYPE_VIEW_CODE_ITEM -> "view_code_item"
    CortexStepType.CORTEX_STEP_TYPE_VIEW_FILE_OUTLINE -> "view_file_outline"
    CortexStepType.CORTEX_STEP_TYPE_FIND_ALL_REFERENCES -> "find_all_references"
    CortexStepType.CORTEX_STEP_TYPE_CODE_SEARCH -> "code_search"
    CortexStepType.CORTEX_STEP_TYPE_FILE_CHANGE -> "file_change"
    CortexStepType.CORTEX_STEP_TYPE_MOVE -> "move"
    CortexStepType.CORTEX_STEP_TYPE_DELETE_DIRECTORY -> "delete_directory"
    CortexStepType.CORTEX_STEP_TYPE_WRITE_BLOB -> "write_blob"
    CortexStepType.CORTEX_STEP_TYPE_READ_NOTEBOOK -> "read_notebook"
    CortexStepType.CORTEX_STEP_TYPE_EDIT_NOTEBOOK -> "edit_notebook"
    CortexStepType.CORTEX_STEP_TYPE_EXECUTE_NOTEBOOK -> "execute_notebook"
    CortexStepType.CORTEX_STEP_TYPE_OPEN_BROWSER_URL -> "open_browser_url"
    CortexStepType.CORTEX_STEP_TYPE_READ_BROWSER_PAGE -> "read_browser_page"
    CortexStepType.CORTEX_STEP_TYPE_EXECUTE_BROWSER_JAVASCRIPT -> "execute_browser_javascript"
    CortexStepType.CORTEX_STEP_TYPE_CAPTURE_BROWSER_SCREENSHOT -> "capture_browser_screenshot"
    CortexStepType.CORTEX_STEP_TYPE_CLICK_BROWSER_PIXEL -> "click_browser_pixel"
    CortexStepType.CORTEX_STEP_TYPE_BROWSER_INPUT -> "browser_input"
    CortexStepType.CORTEX_STEP_TYPE_BROWSER_CLICK_ELEMENT -> "browser_click_element"
    CortexStepType.CORTEX_STEP_TYPE_BROWSER_SCROLL -> "browser_scroll"
    CortexStepType.CORTEX_STEP_TYPE_BROWSER_GET_DOM -> "browser_get_dom"
    CortexStepType.CORTEX_STEP_TYPE_LIST_BROWSER_PAGES -> "list_browser_pages"
    CortexStepType.CORTEX_STEP_TYPE_CAPTURE_BROWSER_CONSOLE_LOGS -> "capture_browser_console_logs"
    CortexStepType.CORTEX_STEP_TYPE_BROWSER_REFRESH_PAGE -> "browser_refresh_page"
    else -> when {
        step.task_boundary != null -> "task_boundary"
        step.notify_user != null -> "notify_user"
        step.shell_exec != null -> "shell_exec"
        step.command_status != null -> "command_status"
        step.send_command_input != null -> "send_command_input"
        step.read_terminal != null -> "read_terminal"
        step.tool_search != null -> "tool_search"
        step.view_code_item != null -> "view_code_item"
        step.view_file_outline != null -> "view_file_outline"
        step.find_all_references != null -> "find_all_references"
        step.code_search != null -> "code_search"
        step.file_change != null -> "file_change"
        step.move != null -> "move"
        step.delete_directory != null -> "delete_directory"
        step.write_blob != null -> "write_blob"
        step.read_notebook != null -> "read_notebook"
        step.edit_notebook != null -> "edit_notebook"
        step.execute_notebook != null -> "execute_notebook"
        step.open_browser_url != null -> "open_browser_url"
        step.read_browser_page != null -> "read_browser_page"
        step.execute_browser_javascript != null -> "execute_browser_javascript"
        step.capture_browser_screenshot != null -> "capture_browser_screenshot"
        step.click_browser_pixel != null -> "click_browser_pixel"
        step.browser_input != null -> "browser_input"
        step.browser_click_element != null -> "browser_click_element"
        step.browser_scroll != null -> "browser_scroll"
        step.browser_get_dom != null -> "browser_get_dom"
        step.list_browser_pages != null -> "list_browser_pages"
        step.capture_browser_console_logs != null -> "capture_browser_console_logs"
        step.browser_refresh_page != null -> "browser_refresh_page"
        else -> null
    }
}

internal fun resolveExtraStepToolType(rawName: String): ToolType? = when (rawName) {
    "task_boundary", "notify_user" -> ToolType.SYSTEM_NOTIFICATION
    "shell_exec", "command_status", "send_command_input", "read_terminal", "execute_notebook" -> ToolType.BASH
    "view_code_item", "view_file_outline", "read_notebook" -> ToolType.VIEW_FILE
    "find_all_references", "code_search" -> ToolType.GREP_SEARCH
    "tool_search" -> ToolType.FIND
    "file_change", "move", "delete_directory", "write_blob", "edit_notebook" -> ToolType.EDIT_FILE
    "open_browser_url", "read_browser_page", "capture_browser_screenshot",
    "browser_get_dom", "list_browser_pages", "browser_refresh_page" -> ToolType.READ_URL
    "execute_browser_javascript", "click_browser_pixel", "browser_input",
    "browser_click_element", "browser_scroll", "capture_browser_console_logs" -> ToolType.UNKNOWN
    else -> null
}

internal fun extractExtraStepPayload(
    step: Step,
    rawName: String,
    argsMap: Map<String, String>
): ExtraStepExtraction? {
    val summary = step.metadata?.tool_summary?.takeIf { it.isNotBlank() }.orEmpty()
    val action = step.metadata?.tool_action?.takeIf { it.isNotBlank() }.orEmpty()
    return when (rawName) {
        "task_boundary" -> {
            val tb = step.task_boundary
            val mode = when (tb?.mode) {
                AgentMode.AGENT_MODE_PLANNING -> "PLANNING"
                AgentMode.AGENT_MODE_EXECUTION -> "EXECUTION"
                AgentMode.AGENT_MODE_VERIFICATION -> "VERIFICATION"
                else -> argsMap["Mode"].orEmpty()
            }
            val name = tb?.task_name?.ifBlank { argsMap["TaskName"].orEmpty() }.orEmpty()
            val cmd = listOfNotNull(mode.takeIf(String::isNotBlank)?.let { "[$it]" }, name.takeIf(String::isNotBlank))
                .joinToString(" ").ifBlank { summary.ifBlank { "Task Boundary" } }
            val out = listOfNotNull(
                tb?.task_status?.takeIf(String::isNotBlank)?.let { "Status: $it" },
                tb?.task_summary?.takeIf(String::isNotBlank) ?: tb?.delta_summary?.takeIf(String::isNotBlank)
            ).joinToString("\n\n")
            ExtraStepExtraction(ToolType.SYSTEM_NOTIFICATION, cmd, out, actionTitle = "Task Boundary")
        }
        "notify_user" -> {
            val nu = step.notify_user
            val msg = nu?.notification_content?.takeIf { it.isNotBlank() } ?: argsMap["Message"].orEmpty()
            val paths = nu?.review_absolute_uris.orEmpty().map(::cleanUriPath).filter(String::isNotBlank)
            ExtraStepExtraction(
                ToolType.SYSTEM_NOTIFICATION,
                if (nu?.is_blocking == true) "Notify User (Review Requested)" else "Notify User",
                formatNotifyUserMarkdown(msg, paths, nu?.is_blocking == true),
                filePaths = paths,
                actionTitle = "Notify User"
            )
        }
        "shell_exec" -> {
            val se = step.shell_exec
            val cmd = se?.command?.takeIf { it.isNotBlank() } ?: argsMap["Command"] ?: summary.ifBlank { "shell_exec" }
            val out = listOfNotNull(
                se?.output?.takeIf(String::isNotBlank),
                se?.error_message?.takeIf { it.isNotBlank() && !se.output.contains(it) }
            ).joinToString("\n")
            val code = se?.let { if (it.exit_code != 0 || it.output.isNotBlank() || it.error_message.isNotBlank()) it.exit_code else null }
            ExtraStepExtraction(ToolType.BASH, cmd, out, exitCode = code)
        }
        "command_status" -> {
            val cs = step.command_status
            val idTag = cs?.command_id?.take(12).orEmpty()
            val cmd = if (idTag.isNotBlank()) "Command status ($idTag)" else summary.ifBlank { "command_status" }
            val out = cs?.combined?.takeIf(String::isNotBlank)
                ?: cs?.delta?.takeIf(String::isNotBlank)
                ?: listOfNotNull(cs?.stdout?.takeIf(String::isNotBlank), cs?.stderr?.takeIf(String::isNotBlank))
                    .joinToString("\n")
                    .ifBlank { cs?.status?.name?.removePrefix("CORTEX_STEP_STATUS_")?.lowercase()?.replace('_', ' ').orEmpty() }
            val code = cs?.let { if (it.exit_code != 0 || it.combined.isNotBlank() || it.stdout.isNotBlank() || it.stderr.isNotBlank()) it.exit_code else null }
            ExtraStepExtraction(ToolType.BASH, cmd, out, exitCode = code, actionTitle = "Command Status")
        }
        "send_command_input" -> {
            val sci = step.send_command_input
            val idTag = sci?.command_id?.take(12).orEmpty()
            val cmd = when {
                sci?.terminate == true -> if (idTag.isNotBlank()) "Terminate command ($idTag)" else "Terminate command"
                sci?.input?.isNotBlank() == true -> "Send input: ${sci.input.trim().take(80)}"
                idTag.isNotBlank() -> "Send input ($idTag)"
                else -> summary.ifBlank { "send_command_input" }
            }
            val out = sci?.output?.full?.takeIf(String::isNotBlank)
                ?: sci?.output?.truncated?.takeIf(String::isNotBlank)
                ?: if (sci?.terminate == true) "Terminated" else if (sci?.running == true) "Running" else ""
            val code = sci?.let { if (!it.running && (it.exit_code != 0 || out.isNotBlank())) it.exit_code else null }
            ExtraStepExtraction(ToolType.BASH, cmd, out, exitCode = code, actionTitle = "Send Command Input")
        }
        "read_terminal" -> {
            val rt = step.read_terminal
            val cmd = rt?.name?.takeIf(String::isNotBlank)
                ?: rt?.process_id?.takeIf(String::isNotBlank)?.let { "Terminal $it" }
                ?: summary.ifBlank { "Read terminal" }
            ExtraStepExtraction(ToolType.BASH, cmd, rt?.contents.orEmpty(), actionTitle = "Read Terminal")
        }
        "tool_search" -> {
            val names = step.tool_search?.function_names.orEmpty().filter(String::isNotBlank)
            ExtraStepExtraction(ToolType.FIND, names.joinToString(", ").ifBlank { summary.ifBlank { "tool_search" } }, names.joinToString("\n"), actionTitle = "Tool Search")
        }
        "view_code_item" -> {
            val vci = step.view_code_item
            val path = cleanUriPath(vci?.absolute_uri).ifBlank { cleanUriPath(argsMap["File"] ?: argsMap["AbsolutePath"]) }
            val fileName = shortFileName(path)
            val nodes = vci?.node_paths.orEmpty().filter(String::isNotBlank)
            val cmd = when {
                fileName.isNotBlank() && nodes.isNotEmpty() -> "$fileName (${nodes.joinToString(", ")})"
                fileName.isNotBlank() -> fileName
                nodes.isNotEmpty() -> nodes.joinToString(", ")
                else -> summary.ifBlank { "view_code_item" }
            }
            val out = vci?.ccis.orEmpty().joinToString("\n\n") { cci ->
                val header = "${cci.node_name.ifBlank { shortFileName(cleanUriPath(cci.absolute_uri)) }} (L${cci.start_line}-${cci.end_line})"
                val snippet = cci.snippet_by_type.values.firstOrNull()?.snippet?.takeIf(String::isNotBlank).orEmpty()
                if (snippet.isNotBlank()) "$header\n$snippet" else header
            }.ifBlank { nodes.joinToString("\n") }
            ExtraStepExtraction(ToolType.VIEW_FILE, cmd, out, filePaths = listOfNotNull(path.takeIf(String::isNotBlank)), actionTitle = "View Code Item")
        }
        "view_file_outline" -> {
            val vfo = step.view_file_outline
            val path = cleanUriPath(vfo?.absolute_path_uri).ifBlank { cleanUriPath(argsMap["AbsolutePath"]) }
            val fileName = shortFileName(path)
            val cmd = if (fileName.isNotBlank()) "Outline: $fileName" else summary.ifBlank { "view_file_outline" }
            val out = vfo?.contents?.takeIf(String::isNotBlank)
                ?: vfo?.raw_content?.takeIf(String::isNotBlank)
                ?: vfo?.outline_items?.takeIf { it.isNotEmpty() }?.joinToString("\n")
                ?: vfo?.ccis?.takeIf { it.isNotEmpty() }?.joinToString("\n") { "${it.node_name} (L${it.start_line}-${it.end_line})" }
                ?: vfo?.let { if (it.num_lines > 0 || it.total_cci_count > 0) "${it.num_lines} lines, ${it.total_cci_count} symbols" else "" } ?: ""
            ExtraStepExtraction(ToolType.VIEW_FILE, cmd, out, filePaths = listOfNotNull(path.takeIf(String::isNotBlank)), actionTitle = "View File Outline")
        }
        "find_all_references" -> {
            val far = step.find_all_references
            val path = cleanUriPath(far?.absolute_uri)
            val fileName = shortFileName(path)
            val sym = far?.symbol.orEmpty()
            val cmd = when {
                sym.isNotBlank() && fileName.isNotBlank() -> "$sym in $fileName:${far?.line ?: 0}"
                sym.isNotBlank() -> sym
                fileName.isNotBlank() -> fileName
                else -> summary.ifBlank { "find_all_references" }
            }
            val out = far?.references.orEmpty().joinToString("\n") { ref ->
                val refPath = cleanUriPath(ref.uri)
                val row = ref.range?.start_position?.row?.let { it + 1 }
                val loc = if (row != null) "$refPath:$row" else refPath
                val snip = ref.snippet.trim()
                if (snip.isNotBlank()) "$loc: $snip" else loc
            }
            ExtraStepExtraction(ToolType.GREP_SEARCH, cmd, out, filePaths = listOfNotNull(path.takeIf(String::isNotBlank)), actionTitle = "Find All References")
        }
        "code_search" -> {
            val cs = step.code_search
            val query = cs?.query?.takeIf(String::isNotBlank) ?: argsMap["Query"] ?: argsMap["query"] ?: ""
            val out = cs?.results.orEmpty().joinToString("\n") { res ->
                val p = res.path.ifBlank { res.depot_path }
                if (res.matches.isNotEmpty()) res.matches.joinToString("\n") { m -> "$p:${m.line_number}: ${m.snippet.trim()}" } else p
            }
            ExtraStepExtraction(ToolType.GREP_SEARCH, query.ifBlank { summary.ifBlank { "code_search" } }, out, actionTitle = "Code Search")
        }
        "file_change" -> {
            val fc = step.file_change
            val path = cleanUriPath(fc?.absolute_path_uri).ifBlank { cleanUriPath(argsMap["TargetFile"] ?: argsMap["Path"]) }
            val fileName = shortFileName(path)
            val prefix = when (fc?.file_change_type) {
                FileChangeType.FILE_CHANGE_TYPE_CREATE -> "Create "
                FileChangeType.FILE_CHANGE_TYPE_DELETE -> "Delete "
                else -> ""
            }
            val diff = formatUnifiedDiffLines(fc?.diff?.unified_diff?.lines)
            val chunksOut = fc?.replacement_chunks.orEmpty().joinToString("\n\n") { chunk ->
                buildString {
                    append("--- L${chunk.start_line}-${chunk.end_line}\n")
                    if (chunk.target_content.isNotEmpty()) chunk.target_content.lineSequence().forEach { append('-').append(it).append('\n') }
                    if (chunk.replacement_content.isNotEmpty()) chunk.replacement_content.lineSequence().forEach { append('+').append(it).append('\n') }
                }.trimEnd()
            }
            val out = diff?.takeIf(String::isNotBlank) ?: chunksOut.takeIf(String::isNotBlank) ?: fc?.instruction.orEmpty()
            ExtraStepExtraction(ToolType.EDIT_FILE, if (fileName.isNotBlank()) "$prefix$fileName" else summary.ifBlank { "file_change" }, out, filePaths = listOfNotNull(path.takeIf(String::isNotBlank)))
        }
        "move" -> {
            val src = cleanUriPath(step.move?.src_absolute_path_uri)
            val dst = cleanUriPath(step.move?.dst_absolute_path_uri)
            val cmd = if (src.isNotBlank() && dst.isNotBlank()) "Move ${shortFileName(src)} → ${shortFileName(dst)}" else summary.ifBlank { "move" }
            ExtraStepExtraction(ToolType.EDIT_FILE, cmd, if (src.isNotBlank() || dst.isNotBlank()) "$src\n→ $dst" else "", filePaths = listOf(src, dst).filter(String::isNotBlank), actionTitle = "Move File")
        }
        "delete_directory" -> {
            val dd = step.delete_directory
            val dir = cleanUriPath(dd?.directory_path_uri)
            val name = shortFileName(dir)
            val cmd = if (name.isNotBlank()) "Delete $name${if (dd?.force == true) " (force)" else ""}" else summary.ifBlank { "delete_directory" }
            ExtraStepExtraction(ToolType.EDIT_FILE, cmd, dir, filePaths = listOfNotNull(dir.takeIf(String::isNotBlank)), actionTitle = "Delete Directory")
        }
        "write_blob" -> {
            val wb = step.write_blob
            val path = cleanUriPath(wb?.target_path)
            val cmd = shortFileName(path).ifBlank { wb?.blob_id?.takeIf(String::isNotBlank) ?: summary.ifBlank { "write_blob" } }
            val out = when {
                wb?.error_message?.isNotBlank() == true -> "Error: ${wb.error_message}"
                (wb?.bytes_written ?: 0L) > 0L -> "Wrote ${wb?.bytes_written} bytes to $path"
                else -> path
            }
            ExtraStepExtraction(ToolType.EDIT_FILE, cmd, out, filePaths = listOfNotNull(path.takeIf(String::isNotBlank)), actionTitle = "Write Blob")
        }
        "read_notebook" -> {
            val rn = step.read_notebook
            val path = cleanUriPath(rn?.args?.absolute_path_uri)
            val name = shortFileName(path)
            val cells = rn?.args?.cell_indices.orEmpty()
            val cmd = if (name.isNotBlank()) "$name${if (cells.isNotEmpty()) " (cells ${cells.joinToString(",")})" else ""}" else summary.ifBlank { "read_notebook" }
            val out = rn?.reply?.flattened_content?.takeIf(String::isNotBlank) ?: rn?.reply?.read_cell_count?.takeIf { it > 0 }?.let { "Read $it cells" }.orEmpty()
            ExtraStepExtraction(ToolType.VIEW_FILE, cmd, out, filePaths = listOfNotNull(path.takeIf(String::isNotBlank)), actionTitle = "Read Notebook")
        }
        "edit_notebook" -> {
            val en = step.edit_notebook
            val path = cleanUriPath(en?.args?.absolute_path_uri)
            val name = shortFileName(path)
            val opLabel = when (en?.args?.operation) {
                EditNotebookOperation.EDIT_NOTEBOOK_OPERATION_INSERT_AFTER -> "Insert after"
                EditNotebookOperation.EDIT_NOTEBOOK_OPERATION_INSERT_BEFORE -> "Insert before"
                EditNotebookOperation.EDIT_NOTEBOOK_OPERATION_REPLACE_CELLS -> "Replace cells"
                EditNotebookOperation.EDIT_NOTEBOOK_OPERATION_DELETE_CELLS -> "Delete cells"
                EditNotebookOperation.EDIT_NOTEBOOK_OPERATION_OVERWRITE_NOTEBOOK -> "Overwrite"
                else -> "Edit"
            }
            val out = en?.reply?.modified_cells.orEmpty().joinToString("\n\n") { cell ->
                val header = "Cell #${cell.index} (${cell.kind.ifBlank { "code" }})"
                if (cell.content.isNotBlank()) "$header\n${cell.content}" else header
            }.ifBlank { en?.reply?.total_cell_count?.takeIf { it > 0 }?.let { "Total cells: $it" }.orEmpty() }
            ExtraStepExtraction(ToolType.EDIT_FILE, if (name.isNotBlank()) "$opLabel: $name" else summary.ifBlank { "edit_notebook" }, out, filePaths = listOfNotNull(path.takeIf(String::isNotBlank)), actionTitle = "Edit Notebook")
        }
        "execute_notebook" -> {
            val xn = step.execute_notebook
            val path = cleanUriPath(xn?.args?.absolute_path_uri)
            val name = shortFileName(path)
            val cells = xn?.args?.cell_indices.orEmpty()
            val cmd = if (name.isNotBlank()) "Run $name${if (cells.isNotEmpty()) " (cells ${cells.joinToString(",")})" else ""}" else summary.ifBlank { "execute_notebook" }
            val cellOut = xn?.reply?.cell_outputs.orEmpty().mapNotNull { co ->
                val body = listOfNotNull(co.output_text.takeIf(String::isNotBlank), co.error_trace.takeIf(String::isNotBlank)).joinToString("\n")
                if (body.isNotBlank()) "[Cell #${co.cell_index}]\n$body" else null
            }.joinToString("\n\n")
            val out = listOfNotNull(cellOut.takeIf(String::isNotBlank), xn?.reply?.error_trace?.takeIf { it.isNotBlank() && !cellOut.contains(it) })
                .joinToString("\n\n").ifBlank { xn?.reply?.executed_cells_count?.takeIf { it > 0 }?.let { "Executed $it cells" }.orEmpty() }
            val code = when (xn?.reply?.status) {
                ExecutionStatusEnum.EXECUTION_STATUS_SUCCESS -> 0
                ExecutionStatusEnum.EXECUTION_STATUS_FAILURE -> 1
                else -> null
            }
            ExtraStepExtraction(ToolType.BASH, cmd, out, exitCode = code, filePaths = listOfNotNull(path.takeIf(String::isNotBlank)), actionTitle = "Execute Notebook")
        }
        else -> extractBrowserStepPayload(step, rawName, summary, action)
    }
}

private fun extractBrowserStepPayload(
    step: Step,
    rawName: String,
    summary: String,
    action: String
): ExtraStepExtraction? = when (rawName) {
    "open_browser_url" -> {
        val b = step.open_browser_url
        val target = b?.url?.takeIf(String::isNotBlank) ?: pageTargetLabel(b?.page_metadata, b?.page_id.orEmpty())
        val out = b?.web_document?.text?.takeIf(String::isNotBlank) ?: b?.web_document?.summary?.takeIf(String::isNotBlank) ?: b?.browser_state_diff?.takeIf(String::isNotBlank) ?: b?.page_metadata?.page_title.orEmpty()
        ExtraStepExtraction(ToolType.READ_URL, target.ifBlank { summary.ifBlank { "Open URL" } }, out, actionTitle = "Open Browser URL")
    }
    "read_browser_page" -> {
        val b = step.read_browser_page
        val target = pageTargetLabel(b?.page_metadata, b?.page_id.orEmpty()).ifBlank { b?.web_document?.url.orEmpty() }
        val out = b?.web_document?.text?.takeIf(String::isNotBlank) ?: b?.web_document?.summary.orEmpty()
        ExtraStepExtraction(ToolType.READ_URL, target.ifBlank { summary.ifBlank { "Read Browser Page" } }, out, actionTitle = "Read Browser Page")
    }
    "execute_browser_javascript" -> {
        val b = step.execute_browser_javascript
        val target = b?.javascript_description?.takeIf(String::isNotBlank) ?: b?.title?.takeIf(String::isNotBlank) ?: b?.javascript_source?.trim()?.take(100)?.takeIf(String::isNotBlank) ?: pageTargetLabel(b?.page_metadata, b?.page_id.orEmpty())
        val out = b?.javascript_result?.takeIf(String::isNotBlank) ?: b?.browser_state_diff.orEmpty()
        ExtraStepExtraction(ToolType.UNKNOWN, target.ifBlank { summary.ifBlank { "Run Browser JS" } }, out, actionTitle = "Run Browser JS")
    }
    "capture_browser_screenshot" -> {
        val b = step.capture_browser_screenshot
        val target = b?.screenshot_name?.takeIf(String::isNotBlank) ?: pageTargetLabel(b?.page_metadata, b?.page_id.orEmpty())
        val mediaB64 = b?.media_screenshot?.inline_data?.takeIf { it.size > 0 }?.base64().orEmpty()
        val imgB64 = b?.screenshot?.base64_data.orEmpty()
        val mediaUri = b?.media_screenshot?.uri.orEmpty()
        val imgUri = b?.screenshot?.uri.orEmpty()
        val out = when {
            mediaB64.isNotBlank() -> "data:${b?.media_screenshot?.mime_type?.ifBlank { "image/png" } ?: "image/png"};base64,$mediaB64"
            imgB64.isNotBlank() -> "data:${b?.screenshot?.mime_type?.ifBlank { "image/png" } ?: "image/png"};base64,$imgB64"
            mediaUri.isNotBlank() -> mediaUri
            imgUri.isNotBlank() -> imgUri
            else -> b?.page_metadata?.url.orEmpty()
        }
        ExtraStepExtraction(ToolType.READ_URL, target.ifBlank { summary.ifBlank { "Capture Screenshot" } }, out, actionTitle = "Capture Screenshot")
    }
    "click_browser_pixel" -> {
        val b = step.click_browser_pixel
        val label = when (b?.click_type) { ClickType.CLICK_TYPE_RIGHT -> "Right-click"; ClickType.CLICK_TYPE_DOUBLE -> "Double-click"; else -> "Click" }
        val coords = if (b != null) "$label (${b.x}, ${b.y})" else "Click pixel"
        val page = pageTargetLabel(b?.page_metadata, b?.page_id.orEmpty())
        ExtraStepExtraction(ToolType.UNKNOWN, if (page.isNotBlank()) "$coords on $page" else coords, b?.browser_state_diff.orEmpty(), actionTitle = "Click Browser Pixel")
    }
    "browser_input" -> {
        val b = step.browser_input
        val typed = b?.text?.trim()?.take(60).orEmpty()
        val target = when { typed.isNotBlank() && b != null -> "\"$typed\" → element #${b.index}"; b != null -> "Element #${b.index}"; else -> summary.ifBlank { "Browser Input" } }
        ExtraStepExtraction(ToolType.UNKNOWN, target, b?.browser_state_diff.orEmpty(), actionTitle = "Type in Browser")
    }
    "browser_click_element" -> {
        val b = step.browser_click_element
        val target = b?.description?.takeIf(String::isNotBlank) ?: b?.let { "Element #${it.index}" } ?: summary.ifBlank { "Click Element" }
        ExtraStepExtraction(ToolType.UNKNOWN, target, b?.browser_state_diff.orEmpty(), actionTitle = "Click Browser Element")
    }
    "browser_scroll" -> {
        val b = step.browser_scroll
        val dir = when (b?.direction) {
            ScrollDirection.SCROLL_DIRECTION_UP -> "up"; ScrollDirection.SCROLL_DIRECTION_DOWN -> "down"
            ScrollDirection.SCROLL_DIRECTION_LEFT -> "left"; ScrollDirection.SCROLL_DIRECTION_RIGHT -> "right"; else -> ""
        }
        val target = buildString {
            append("Scroll")
            if (dir.isNotBlank()) append(" $dir")
            if (b?.scroll_to_end == true) append(" to end")
            else if (b != null && (b.pixels_scrolled_y != 0 || b.pixels_scrolled_x != 0)) append(" (${b.pixels_scrolled_x}, ${b.pixels_scrolled_y}px)")
        }
        ExtraStepExtraction(ToolType.UNKNOWN, target, b?.browser_state_diff.orEmpty(), actionTitle = "Scroll Browser")
    }
    "browser_get_dom" -> {
        val b = step.browser_get_dom
        val target = pageTargetLabel(b?.page_metadata, b?.page_id.orEmpty())
        val out = b?.serialized_dom_tree?.takeIf(String::isNotBlank) ?: b?.serialized_dom_tree_uri?.takeIf(String::isNotBlank)?.let { "[DOM at $it]" }.orEmpty()
        ExtraStepExtraction(ToolType.READ_URL, target.ifBlank { summary.ifBlank { "Get Browser DOM" } }, out, actionTitle = "Inspect Browser DOM")
    }
    "list_browser_pages" -> {
        val pages = step.list_browser_pages?.pages.orEmpty()
        val out = pages.joinToString("\n") { p ->
            val title = p.page_title.ifBlank { p.page_id }
            if (p.url.isNotBlank()) "• $title (${p.url})" else "• $title"
        }
        ExtraStepExtraction(ToolType.READ_URL, "${pages.size} open page(s)", out, actionTitle = "List Browser Pages")
    }
    "capture_browser_console_logs" -> {
        val b = step.capture_browser_console_logs
        val target = pageTargetLabel(b?.page_metadata, b?.page_id.orEmpty())
        val out = b?.console_logs?.lines.orEmpty().joinToString("\n") { line ->
            val prefix = listOf(line.timestamp_str, line.type).filter(String::isNotBlank).joinToString(" ")
            if (prefix.isNotBlank()) "[$prefix] ${line.output}" else line.output
        }
        ExtraStepExtraction(ToolType.UNKNOWN, target.ifBlank { summary.ifBlank { "Browser Console Logs" } }, out, actionTitle = "Capture Console Logs")
    }
    "browser_refresh_page" -> {
        val b = step.browser_refresh_page
        val target = pageTargetLabel(b?.page_metadata, b?.page_id.orEmpty())
        ExtraStepExtraction(ToolType.READ_URL, target.ifBlank { summary.ifBlank { "Refresh Browser Page" } }, b?.browser_state_diff ?: action, actionTitle = "Refresh Browser Page")
    }
    else -> null
}

/**
 * JSON fallback helpers used by [TrajectoryParser] for AGY steps.
 */
internal fun extractNotifyUserJsonText(step: JSONObject): String? {
    val nu = step.optJSONObject("notifyUser") ?: step.optJSONObject("notify_user") ?: return null
    val message = nu.optString("notificationContent", nu.optString("notification_content", nu.optString("message", "")))
    val paths = mutableListOf<String>()
    val urisArr = nu.optJSONArray("reviewAbsoluteUris") ?: nu.optJSONArray("review_absolute_uris")
        ?: nu.optJSONArray("pathsToReview") ?: nu.optJSONArray("paths_to_review")
    if (urisArr != null) {
        for (idx in 0 until urisArr.length()) cleanUriPath(urisArr.optString(idx, "")).takeIf(String::isNotBlank)?.let(paths::add)
    }
    cleanUriPath(nu.optString("diffsUri", nu.optString("diffs_uri", ""))).takeIf(String::isNotBlank)?.let(paths::add)
    val blocked = nu.optBoolean("isBlocking", nu.optBoolean("is_blocking", nu.optBoolean("blockedOnUser", nu.optBoolean("blocked_on_user", false))))
    return formatNotifyUserMarkdown(message, paths.distinct(), blocked).takeIf(String::isNotBlank)
}

internal fun extractExtraJsonToolCallFromStep(
    step: JSONObject,
    stepIndex: Int,
    stepType: String,
    toolSummary: String,
    toolAction: String,
    resolveStatus: (hasOutput: Boolean, isPending: Boolean) -> String
): ToolCall? {
    val id = stepIndex.toString()
    fun obj(camel: String, snake: String): JSONObject? = step.optJSONObject(camel) ?: step.optJSONObject(snake)
    fun str(o: JSONObject?, vararg keys: String): String =
        keys.firstNotNullOfOrNull { k -> o?.optString(k, "")?.takeIf(String::isNotBlank) }.orEmpty()
    fun make(name: String, type: ToolType, cmd: String, out: String = "", exitCode: Int? = null, paths: List<String> = emptyList(), title: String? = null) =
        ToolCall(id = id, name = name, toolType = type, command = cmd.ifBlank { toolSummary.ifBlank { title ?: name } },
            output = out, status = resolveStatus(out.isNotBlank() || exitCode != null, false), exitCode = exitCode, filePaths = paths, actionTitle = title)

    obj("taskBoundary", "task_boundary")?.let { tb ->
        val mode = str(tb, "mode").removePrefix("AGENT_MODE_").takeIf { it != "UNSPECIFIED" }.orEmpty()
        val name = str(tb, "taskName", "task_name")
        val title = listOfNotNull(mode.takeIf(String::isNotBlank)?.let { "[$it]" }, name.takeIf(String::isNotBlank)).joinToString(" ")
        val out = listOfNotNull(str(tb, "taskStatus", "task_status").takeIf(String::isNotBlank)?.let { "Status: $it" },
            str(tb, "taskSummary", "task_summary", "deltaSummary", "delta_summary").takeIf(String::isNotBlank)).joinToString("\n\n")
        return make("task_boundary", ToolType.SYSTEM_NOTIFICATION, title, out, title = "Task Boundary")
    }
    obj("shellExec", "shell_exec")?.let { se ->
        val out = listOfNotNull(str(se, "output").takeIf(String::isNotBlank), str(se, "errorMessage", "error_message").takeIf(String::isNotBlank)).joinToString("\n")
        val code = if (se.has("exitCode") || se.has("exit_code")) se.optInt("exitCode", se.optInt("exit_code", 0)) else null
        return make("bash", ToolType.BASH, str(se, "command"), out, exitCode = code)
    }
    obj("commandStatus", "command_status")?.let { cs ->
        val cid = str(cs, "commandId", "command_id").take(12)
        val out = str(cs, "combined", "delta").ifBlank { listOf(str(cs, "stdout"), str(cs, "stderr")).filter(String::isNotBlank).joinToString("\n") }
        val code = if (cs.has("exitCode") || cs.has("exit_code")) cs.optInt("exitCode", cs.optInt("exit_code", 0)) else null
        return make("bash", ToolType.BASH, if (cid.isNotBlank()) "Command status ($cid)" else "Command status", out, exitCode = code, title = "Command Status")
    }
    obj("sendCommandInput", "send_command_input")?.let { sci ->
        val cid = str(sci, "commandId", "command_id").take(12)
        val input = str(sci, "input")
        val cmd = if (sci.optBoolean("terminate", false)) "Terminate command ($cid)" else if (input.isNotBlank()) "Send input: ${input.take(80)}" else "Send input ($cid)"
        return make("bash", ToolType.BASH, cmd, str(sci.optJSONObject("output"), "full", "truncated"), title = "Send Command Input")
    }
    obj("readTerminal", "read_terminal")?.let { rt ->
        val cmd = str(rt, "name").ifBlank { str(rt, "processId", "process_id").takeIf(String::isNotBlank)?.let { "Terminal $it" }.orEmpty() }
        return make("bash", ToolType.BASH, cmd, str(rt, "contents"), title = "Read Terminal")
    }
    obj("toolSearch", "tool_search")?.let { ts ->
        val arr = ts.optJSONArray("functionNames") ?: ts.optJSONArray("function_names")
        val names = if (arr != null) (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) } else emptyList()
        return make("find", ToolType.FIND, names.joinToString(", "), names.joinToString("\n"), title = "Tool Search")
    }
    obj("viewCodeItem", "view_code_item")?.let { vci ->
        val path = cleanUriPath(str(vci, "absoluteUri", "absolute_uri"))
        return make("view_file", ToolType.VIEW_FILE, shortFileName(path), path, paths = listOfNotNull(path.takeIf(String::isNotBlank)), title = "View Code Item")
    }
    obj("viewFileOutline", "view_file_outline")?.let { vfo ->
        val path = cleanUriPath(str(vfo, "absolutePathUri", "absolute_path_uri"))
        return make("view_file", ToolType.VIEW_FILE, "Outline: ${shortFileName(path)}", str(vfo, "contents", "rawContent", "raw_content"), paths = listOfNotNull(path.takeIf(String::isNotBlank)), title = "View File Outline")
    }
    obj("findAllReferences", "find_all_references")?.let { far ->
        val path = cleanUriPath(str(far, "absoluteUri", "absolute_uri"))
        val sym = str(far, "symbol")
        val cmd = if (sym.isNotBlank() && path.isNotBlank()) "$sym in ${shortFileName(path)}" else sym.ifBlank { shortFileName(path) }
        return make("grep_search", ToolType.GREP_SEARCH, cmd, toolAction.ifBlank { toolSummary }, paths = listOfNotNull(path.takeIf(String::isNotBlank)), title = "Find All References")
    }
    obj("codeSearch", "code_search")?.let { cs ->
        return make("grep_search", ToolType.GREP_SEARCH, str(cs, "query"), toolAction.ifBlank { toolSummary }, title = "Code Search")
    }
    obj("move", "move")?.let { mv ->
        val src = cleanUriPath(str(mv, "srcAbsolutePathUri", "src_absolute_path_uri"))
        val dst = cleanUriPath(str(mv, "dstAbsolutePathUri", "dst_absolute_path_uri"))
        return make("edit_file", ToolType.EDIT_FILE, "Move ${shortFileName(src)} → ${shortFileName(dst)}", "$src\n→ $dst", paths = listOf(src, dst).filter(String::isNotBlank), title = "Move File")
    }
    obj("deleteDirectory", "delete_directory")?.let { dd ->
        val dir = cleanUriPath(str(dd, "directoryPathUri", "directory_path_uri"))
        return make("edit_file", ToolType.EDIT_FILE, "Delete ${shortFileName(dir)}", dir, paths = listOfNotNull(dir.takeIf(String::isNotBlank)), title = "Delete Directory")
    }
    obj("writeBlob", "write_blob")?.let { wb ->
        val path = cleanUriPath(str(wb, "targetPath", "target_path"))
        return make("edit_file", ToolType.EDIT_FILE, shortFileName(path).ifBlank { str(wb, "blobId", "blob_id") }, str(wb, "errorMessage", "error_message").ifBlank { path }, paths = listOfNotNull(path.takeIf(String::isNotBlank)), title = "Write Blob")
    }
    obj("readNotebook", "read_notebook")?.let { rn ->
        val path = cleanUriPath(str(rn.optJSONObject("args"), "absolutePathUri", "absolute_path_uri"))
        return make("view_file", ToolType.VIEW_FILE, shortFileName(path), str(rn.optJSONObject("reply"), "flattenedContent", "flattened_content"), paths = listOfNotNull(path.takeIf(String::isNotBlank)), title = "Read Notebook")
    }
    obj("editNotebook", "edit_notebook")?.let { en ->
        val path = cleanUriPath(str(en.optJSONObject("args"), "absolutePathUri", "absolute_path_uri"))
        return make("edit_file", ToolType.EDIT_FILE, "Edit ${shortFileName(path)}", toolAction.ifBlank { toolSummary }, paths = listOfNotNull(path.takeIf(String::isNotBlank)), title = "Edit Notebook")
    }
    obj("executeNotebook", "execute_notebook")?.let { xn ->
        val path = cleanUriPath(str(xn.optJSONObject("args"), "absolutePathUri", "absolute_path_uri"))
        return make("bash", ToolType.BASH, "Run ${shortFileName(path)}", str(xn.optJSONObject("reply"), "errorTrace", "error_trace").ifBlank { toolAction.ifBlank { toolSummary } }, paths = listOfNotNull(path.takeIf(String::isNotBlank)), title = "Execute Notebook")
    }

    val browserSpecs = listOf(
        Triple("openBrowserUrl", "open_browser_url", ToolType.READ_URL to "Open Browser URL"),
        Triple("readBrowserPage", "read_browser_page", ToolType.READ_URL to "Read Browser Page"),
        Triple("executeBrowserJavascript", "execute_browser_javascript", ToolType.UNKNOWN to "Run Browser JS"),
        Triple("captureBrowserScreenshot", "capture_browser_screenshot", ToolType.READ_URL to "Capture Screenshot"),
        Triple("clickBrowserPixel", "click_browser_pixel", ToolType.UNKNOWN to "Click Browser Pixel"),
        Triple("browserInput", "browser_input", ToolType.UNKNOWN to "Type in Browser"),
        Triple("browserClickElement", "browser_click_element", ToolType.UNKNOWN to "Click Browser Element"),
        Triple("browserScroll", "browser_scroll", ToolType.UNKNOWN to "Scroll Browser"),
        Triple("browserGetDom", "browser_get_dom", ToolType.READ_URL to "Inspect Browser DOM"),
        Triple("listBrowserPages", "list_browser_pages", ToolType.READ_URL to "List Browser Pages"),
        Triple("captureBrowserConsoleLogs", "capture_browser_console_logs", ToolType.UNKNOWN to "Capture Console Logs"),
        Triple("browserRefreshPage", "browser_refresh_page", ToolType.READ_URL to "Refresh Browser Page")
    )
    for ((camel, snake, metaPair) in browserSpecs) {
        val b = obj(camel, snake)
        if (b != null || stepType.equals("CORTEX_STEP_TYPE_${snake.uppercase()}", ignoreCase = true)) {
            val pm = b?.optJSONObject("pageMetadata") ?: b?.optJSONObject("page_metadata")
            val target = str(b, "url", "description", "javascriptDescription", "javascript_description", "screenshotName", "screenshot_name", "text")
                .ifBlank { str(pm, "pageTitle", "page_title", "url") }
                .ifBlank { str(b, "pageId", "page_id") }
            val out = str(b, "javascriptResult", "javascript_result", "serializedDomTree", "serialized_dom_tree", "browserStateDiff", "browser_state_diff")
                .ifBlank { str(b?.optJSONObject("webDocument") ?: b?.optJSONObject("web_document"), "text", "summary") }
            return make(if (metaPair.first == ToolType.READ_URL) "read_url" else snake, metaPair.first, target, out, title = metaPair.second)
        }
    }
    return null
}
