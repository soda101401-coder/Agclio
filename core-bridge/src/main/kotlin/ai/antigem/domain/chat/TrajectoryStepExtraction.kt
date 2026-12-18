package ai.antigem.domain.chat

import ai.antigem.domain.chat.TrajectoryEngine.Companion.CHECKLIST_LINE_REGEX
import ai.antigem.domain.chat.TrajectoryEngine.Companion.CLIENT_MSG_TAG_PREFIX
import ai.antigem.domain.chat.TrajectoryEngine.Companion.HTML_COMMENT_REGEX
import ai.antigem.domain.chat.TrajectoryEngine.Companion.TASK_ID_REGEX
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.ChatTurn
import ai.antigem.domain.model.ChoiceQuestionnaire
import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.PlanStepItem
import ai.antigem.domain.model.ToolCall
import ai.antigem.domain.model.ToolType
import ai.antigem.domain.model.TurnBlock
import ai.antigem.domain.model.fromProto
import exa.language_server_pb.BrainEntryType
import exa.language_server_pb.CortexStepStatus
import exa.language_server_pb.CortexStepType
import exa.language_server_pb.CortexStepUserInput
import exa.language_server_pb.Step
import exa.language_server_pb.TaskDelta
import exa.language_server_pb.TaskDeltaType
import exa.language_server_pb.TaskStatus
import exa.language_server_pb.UnifiedDiffLine
import exa.language_server_pb.UnifiedDiffLineType

/**
 * Extracts blocks strictly in-order from a single Step protobuf message.
 */
internal fun TrajectoryEngine.extractStepBlocks(
    step: Step,
    stepIndex: Int,
    isStreaming: Boolean,
    blocks: MutableList<TurnBlock>
) {
    if (step.type == CortexStepType.CORTEX_STEP_TYPE_USER_INPUT || step.user_input != null) {
        return
    }

    if (step.type == CortexStepType.CORTEX_STEP_TYPE_CHECKPOINT) {
        if (step.status == CortexStepStatus.CORTEX_STEP_STATUS_DONE) {
            blocks.add(
                TurnBlock.Compaction(
                    stepIndex = stepIndex,
                    summary = "上下文已压缩",
                    timestampMs = parseTimestampToMillis(step.metadata?.completed_at)
                        ?: parseTimestampToMillis(step.metadata?.created_at)
                        ?: 0L
                )
            )
        }
        return
    }

    if (step.type == CortexStepType.CORTEX_STEP_TYPE_BRAIN_UPDATE || step.brain_update != null) {
        extractBrainUpdatePlan(step, stepIndex, blocks)?.let { blocks.add(it) }
        return
    }

    if (step.type == CortexStepType.CORTEX_STEP_TYPE_PLANNER_RESPONSE || step.planner_response != null) {
        val thinking = step.planner_response?.thinking
        val response = step.planner_response?.response
        val thinkingDurationMs = parseDurationToMillis(step.planner_response?.thinking_duration)

        if (!thinking.isNullOrBlank()) {
            blocks.add(TurnBlock.Thinking(stepIndex = stepIndex, thought = thinking, durationMs = thinkingDurationMs, isStreaming = isStreaming))
        }
        if (!response.isNullOrBlank()) {
            blocks.add(TurnBlock.Text(stepIndex = stepIndex, markdown = response, isStreaming = isStreaming))
        }
        return
    }

    if (step.type == CortexStepType.CORTEX_STEP_TYPE_SYSTEM_MESSAGE || step.system_message != null) {
        val sysMsg = step.system_message
        val msgText = sysMsg?.message?.takeIf { it.isNotBlank() } ?: ""
        val renderTitle = sysMsg?.render_info?.title?.takeIf { it.isNotBlank() && it != "System" }
            ?: sysMsg?.agent_message?.render_details?.message_title?.takeIf { it.isNotBlank() }
            ?: extractTitleFromSystemMessage(msgText)
        val isHidden = sysMsg?.render_info?.hidden == true || sysMsg?.agent_message?.hide_from_user == true

        val isBackgroundStopNotice = msgText.contains("subagents and background tasks have been stopped", ignoreCase = true) ||
                msgText.contains("server restart", ignoreCase = true) ||
                msgText.contains("stopped due to server restart", ignoreCase = true)

        if (!isHidden && !isBackgroundStopNotice && msgText.isNotBlank()) {
            blocks.add(
                TurnBlock.SystemNotice(
                    stepIndex = stepIndex,
                    title = renderTitle,
                    content = msgText
                )
            )
        }
        return
    }

    val stepError = step.error_message?.error.realError() ?: step.error.realError()
    val isErrorType = step.type == CortexStepType.CORTEX_STEP_TYPE_ERROR_MESSAGE ||
            step.status == CortexStepStatus.CORTEX_STEP_STATUS_ERROR ||
            stepError != null

    if (isErrorType) {
        // An explicit tool step keeps its native identity and result even when it fails.
        // A separate ERROR_MESSAGE is a turn diagnostic, not a tool.
        if (step.type != CortexStepType.CORTEX_STEP_TYPE_ERROR_MESSAGE) {
            val tool = extractToolCallFromStep(step, stepIndex)
            if (tool != null && tool.toolType != ToolType.UNKNOWN &&
                tool.toolType != ToolType.ASK_CHOICE && tool.toolType != ToolType.SYSTEM_NOTIFICATION &&
                tool.toolType != ToolType.GENERATE_IMAGE) {
                val details = listOfNotNull(
                    tool.output,
                    stepError?.user_error_message,
                    stepError?.short_error,
                    stepError?.model_error_message,
                    stepError?.full_error,
                    stepError?.error_code?.takeIf { it != 0 }?.let { "Code: $it" },
                    stepError?.error_id?.takeIf { it.isNotBlank() }?.let { "ID: $it" }
                ).filter { it.isNotBlank() }.distinct().joinToString("\n\n")
                blocks.add(TurnBlock.Tool(stepIndex = stepIndex,
                    toolCall = tool.copy(status = "FAILED", output = details)))
                return
            }
        }
        val userMsg = stepError?.user_error_message?.takeIf { it.isNotBlank() } ?: "智能体执行出错"
        val shortErr = stepError?.short_error?.takeIf { it.isNotBlank() }
            ?: stepError?.model_error_message?.takeIf { it.isNotBlank() }
            ?: ""
        val fullErr = stepError?.full_error?.takeIf { it.isNotBlank() } ?: ""
        val code = stepError?.error_code
        val errId = stepError?.error_id ?: ""

        val title = when {
            shortErr.contains("cancel", ignoreCase = true) || userMsg.contains("cancel", ignoreCase = true) || userMsg.contains("stopped by user", ignoreCase = true) -> "已被用户停止"
            shortErr.contains("auth", ignoreCase = true) || userMsg.contains("auth", ignoreCase = true) -> "需要登录验证"
            shortErr.contains("quota", ignoreCase = true) || shortErr.contains("credit", ignoreCase = true) || code == 429 -> "超出额度 / 用量上限"
            shortErr.contains("model not found", ignoreCase = true) || shortErr.contains("unknown model", ignoreCase = true) -> "模型配置错误"
            shortErr.contains("network", ignoreCase = true) || shortErr.contains("connect", ignoreCase = true) -> "网络 / 服务器连接错误"
            else -> "智能体执行出错"
        }

        blocks.add(
            TurnBlock.ErrorNotice(
                stepIndex = stepIndex,
                title = title,
                userMessage = userMsg,
                shortError = shortErr,
                fullError = fullErr,
                errorCode = code,
                errorId = errId,
                rawJson = if (fullErr.isBlank() && stepError != null) stepError.toString() else ""
            )
        )
        return
    }

    val toolCall = extractToolCallFromStep(step, stepIndex)
    if (toolCall != null) {
        blocks.add(TurnBlock.Tool(stepIndex = stepIndex, toolCall = toolCall))
    }
}

internal fun extractBrainUpdatePlan(
    step: Step,
    stepIndex: Int,
    existingBlocks: List<TurnBlock>
): TurnBlock.Plan? {
    val update = step.brain_update ?: return null
    var latest: TurnBlock.Plan? = null
    for (delta in update.deltas) {
        val entry = delta.after ?: delta.before
        val type = entry?.type?.takeUnless { it == BrainEntryType.BRAIN_ENTRY_TYPE_UNSPECIFIED }
            ?: update.entry_type
        if (type != BrainEntryType.BRAIN_ENTRY_TYPE_TASK && type != BrainEntryType.BRAIN_ENTRY_TYPE_PLAN) continue

        val id = entry?.id?.takeIf { it.isNotBlank() }
        val previous = latest?.takeIf { it.entryType == type && (id == null || it.entryId == id) }
            ?: existingBlocks.asReversed().filterIsInstance<TurnBlock.Plan>()
                .firstOrNull { it.entryType == type && (id == null || it.entryId == id) }
        val after = delta.after?.content
        val snapshot = after?.let { parseMarkdownChecklist(it) }.orEmpty()
        val before = delta.before?.content?.let { parseMarkdownChecklist(it) }.orEmpty()
        val items = (previous?.items ?: before).toMutableList()
        val taskChanges = delta.summary?.task?.deltas.orEmpty()
        val planChanges = delta.summary?.plan
        val hasDeltas = taskChanges.isNotEmpty() ||
            (planChanges != null && (planChanges.items_added.isNotEmpty() || planChanges.items_completed.isNotEmpty()))
        val didChange = if (snapshot.isNotEmpty() ||
            (after != null && !hasDeltas && (before.isNotEmpty() || items.isNotEmpty()))
        ) {
            items.clear()
            items.addAll(snapshot)
            true
        } else if (type == BrainEntryType.BRAIN_ENTRY_TYPE_TASK) {
            taskChanges.fold(false) { changed, task -> applyNativeTaskDelta(items, task) || changed }
        } else {
            val plan = planChanges ?: continue
            for (text in plan.items_added.map { stripHtmlComments(it) }.map(String::trim).filter(String::isNotEmpty)) {
                if (items.none { it.step.text == text }) items.add(TurnBlock.Plan.Item(null, PlanStepItem(text)))
            }
            for (text in plan.items_completed.map { stripHtmlComments(it) }.map(String::trim).filter(String::isNotEmpty)) {
                val index = items.indexOfFirst { it.step.text == text }
                val item = TurnBlock.Plan.Item(null, PlanStepItem(text, "completed"))
                if (index >= 0) items[index] = item else items.add(item)
            }
            items.isNotEmpty() && (plan.items_added.isNotEmpty() || plan.items_completed.isNotEmpty())
        }
        if (!didChange) continue
        latest = TurnBlock.Plan(
            stepIndex = stepIndex,
            entryType = type,
            entryId = id ?: previous?.entryId,
            title = after?.let { extractMarkdownHeading(it) } ?: previous?.title.orEmpty(),
            items = items,
            status = planExecutionState(step.status, items.map { it.step })
        )
    }
    return latest
}

internal fun applyNativeTaskDelta(items: MutableList<TurnBlock.Plan.Item>, task: TaskDelta): Boolean {
    val id = task.id.takeIf(String::isNotBlank)
    val text = stripHtmlComments(task.content).trim()
    val byId = if (id != null) items.indexOfFirst { it.id == id } else -1
    val index = if (byId >= 0) byId else items.indices.singleOrNull {
        text.isNotBlank() && items[it].step.text == text && (id == null || items[it].id == null)
    } ?: -1
    val status = when (task.status) {
        TaskStatus.TASK_STATUS_DONE -> "completed"
        TaskStatus.TASK_STATUS_IN_PROGRESS -> "in_progress"
        TaskStatus.TASK_STATUS_TODO -> "pending"
        TaskStatus.TASK_STATUS_UNSPECIFIED -> items.getOrNull(index)?.step?.status ?: "pending"
    }
    when (task.type) {
        TaskDeltaType.TASK_DELTA_TYPE_ADD, TaskDeltaType.TASK_DELTA_TYPE_UPDATE -> {
            val label = text.ifBlank { items.getOrNull(index)?.step?.text.orEmpty() }
            if (label.isBlank() || (index < 0 && task.type == TaskDeltaType.TASK_DELTA_TYPE_UPDATE)) return false
            val item = TurnBlock.Plan.Item(id ?: items.getOrNull(index)?.id, PlanStepItem(label, status))
            if (index >= 0) items[index] = item else items.add(item)
        }
        TaskDeltaType.TASK_DELTA_TYPE_DELETE, TaskDeltaType.TASK_DELTA_TYPE_PRUNE -> {
            if (index < 0) return false
            items.removeAt(index)
        }
        TaskDeltaType.TASK_DELTA_TYPE_MOVE, TaskDeltaType.TASK_DELTA_TYPE_UNSPECIFIED -> return false
    }
    return true
}

internal fun parseMarkdownChecklist(markdown: String): List<TurnBlock.Plan.Item> {
    val items = mutableListOf<TurnBlock.Plan.Item>()
    for (rawLine in markdown.lineSequence()) {
        val match = CHECKLIST_LINE_REGEX.matchEntire(rawLine) ?: continue
        val mark = match.groupValues[1]
        val text = stripHtmlComments(match.groupValues[2]).trim()
        if (text.isBlank()) continue
        val status = when (mark) {
            "x", "X" -> "completed"
            "/", "-", "~" -> "in_progress"
            else -> "pending"
        }
        val id = TASK_ID_REGEX.find(match.groupValues[2])?.groupValues?.get(1)
        items.add(TurnBlock.Plan.Item(id, PlanStepItem(text, status)))
    }
    return items
}

internal fun extractMarkdownHeading(markdown: String): String? {
    for (rawLine in markdown.lineSequence()) {
        val trimmed = rawLine.trim()
        if (trimmed.startsWith("#")) {
            val heading = stripHtmlComments(trimmed.trimStart('#')).trim()
            if (heading.isNotBlank()) return heading.take(80)
        }
    }
    return null
}

internal fun stripHtmlComments(text: String): String =
    HTML_COMMENT_REGEX.replace(text, "")

internal fun planExecutionState(stepStatus: CortexStepStatus, steps: List<PlanStepItem>): ExecutionState = when {
    stepStatus == CortexStepStatus.CORTEX_STEP_STATUS_ERROR -> ExecutionState.FAILED
    stepStatus == CortexStepStatus.CORTEX_STEP_STATUS_CANCELED ||
        stepStatus == CortexStepStatus.CORTEX_STEP_STATUS_INTERRUPTED -> ExecutionState.CANCELED
    steps.isNotEmpty() && steps.all { it.executionState == ExecutionState.SUCCESS } -> ExecutionState.SUCCESS
    steps.any { it.executionState == ExecutionState.RUNNING || it.executionState == ExecutionState.QUEUED } -> ExecutionState.RUNNING
    isStepStatusActive(stepStatus) -> ExecutionState.RUNNING
    else -> ExecutionState.SUCCESS
}

/**
 * Extracts a domain ToolCall from a typed Step protobuf model without regex.
 */
internal fun TrajectoryEngine.extractToolCallFromStep(step: Step, stepIndex: Int): ToolCall? {
    val meta = step.metadata
    val tcMeta = meta?.tool_call

    val argsMap: Map<String, String> = step.generic?.args ?: emptyMap()

    val rawName = tcMeta?.name?.takeIf { it.isNotBlank() }
        ?: when (step.type) {
            CortexStepType.CORTEX_STEP_TYPE_RUN_COMMAND -> "run_command"
            CortexStepType.CORTEX_STEP_TYPE_VIEW_FILE -> "view_file"
            CortexStepType.CORTEX_STEP_TYPE_CODE_ACTION -> "code_action"
            CortexStepType.CORTEX_STEP_TYPE_LIST_DIRECTORY -> "list_dir"
            CortexStepType.CORTEX_STEP_TYPE_GREP_SEARCH -> "grep_search"
            CortexStepType.CORTEX_STEP_TYPE_FIND -> "find"
            CortexStepType.CORTEX_STEP_TYPE_SEARCH_WEB -> "search_web"
            CortexStepType.CORTEX_STEP_TYPE_READ_URL_CONTENT, CortexStepType.CORTEX_STEP_TYPE_READ_RESOURCE -> "read_url"
            CortexStepType.CORTEX_STEP_TYPE_GENERATE_IMAGE -> "generate_image"
            CortexStepType.CORTEX_STEP_TYPE_MCP_TOOL -> "call_mcp_tool"
            CortexStepType.CORTEX_STEP_TYPE_ASK_QUESTION -> "ask_question"
            CortexStepType.CORTEX_STEP_TYPE_INVOKE_SUBAGENT -> "invoke_subagent"
            CortexStepType.CORTEX_STEP_TYPE_BROWSER_SUBAGENT -> "browser_subagent"
            else -> when {
                step.run_command != null -> "run_command"
                step.view_file != null -> "view_file"
                step.code_action != null -> "code_action"
                step.write_to_file != null -> "write_to_file"
                step.list_directory != null -> "list_dir"
                step.grep_search != null -> "grep_search"
                step.find != null -> "find"
                step.search_web != null -> "search_web"
                step.read_url_content != null -> "read_url"
                step.generate_image != null -> "generate_image"
                step.mcp_tool != null -> "call_mcp_tool"
                step.ask_question != null || step.requested_interaction?.ask_question != null -> "ask_question"
                step.invoke_subagent != null -> "invoke_subagent"
                step.browser_subagent != null -> "browser_subagent"
                else -> meta?.tool_summary?.takeIf { it.isNotBlank() } ?: "unknown_tool"
            }
        }

    val toolType = when (rawName) {
        "run_command", "bash", "terminal" -> ToolType.BASH
        "view_file", "read_file" -> ToolType.VIEW_FILE
        "write_to_file", "write_file", "replace_file_content", "multi_replace_file_content", "edit_file", "code_action", "codeaction" -> ToolType.EDIT_FILE
        "list_dir", "list_directory" -> ToolType.LIST_DIR
        "grep_search" -> ToolType.GREP_SEARCH
        "find", "find_by_name" -> ToolType.FIND
        "search_web" -> ToolType.SEARCH_WEB
        "read_url", "read_url_content", "read_resource" -> ToolType.READ_URL
        "generate_image" -> ToolType.GENERATE_IMAGE
        "call_mcp_tool", "mcp_tool" -> ToolType.MCP
        "ask_choices", "ask_question", "user_choice" -> ToolType.ASK_CHOICE
        "system_notice", "system_notification", "system_message" -> ToolType.SYSTEM_NOTIFICATION
        else -> if (rawName.startsWith("mcp_")) ToolType.MCP else ToolType.UNKNOWN
    }

    val toolId = stepIndex.toString()
    val fullOutputUri = step.generic?.result?.full_output_uri

    val runCmd = step.run_command
    val codeAct = step.code_action
    val viewF = step.view_file
    val listDir = step.list_directory
    val searchW = step.search_web
    val grepS = step.grep_search
    val findF = step.find
    val readUrl = step.read_url_content
    val genImg = step.generate_image
    val mcp = step.mcp_tool
    val askQ = step.ask_question

    var command = ""
    var output = ""
    var exitCode: Int? = null
    var questionnaire: ChoiceQuestionnaire? = null
    var filePaths: List<String> = emptyList()

    when (rawName) {
        "run_command", "bash", "terminal" -> {
            val cmd = runCmd?.command_line?.takeIf { it.isNotBlank() }
                ?: runCmd?.proposed_command_line?.takeIf { it.isNotBlank() }
                ?: argsMap["CommandLine"]
                ?: meta?.tool_summary?.takeIf { it.isNotBlank() }
                ?: "run_command"
            command = cmd
            output = runCmd?.combined_output?.full?.takeIf { it.isNotBlank() }
                ?: runCmd?.stdout ?: ""
            exitCode = runCmd?.exit_code
        }
        "view_file", "read_file" -> {
            val rawPath = (argsMap["AbsolutePath"]
                ?: argsMap["Path"]
                ?: argsMap["path"]
                ?: viewF?.absolute_path_uri
                ?: "").removePrefix("file://")
            if (rawPath.isNotBlank()) filePaths = listOf(rawPath)
            val fileName = rawPath.substringAfterLast('/').ifBlank { rawPath }
            val startLine = argsMap["StartLine"]?.toIntOrNull() ?: viewF?.start_line
            val endLine = argsMap["EndLine"]?.toIntOrNull() ?: viewF?.end_line
            val lineRange = if (startLine != null && endLine != null) " (lines $startLine-$endLine)"
                else if (endLine != null) " (lines 1-$endLine)"
                else ""
            command = if (fileName.isNotBlank()) "$fileName$lineRange" else if (meta?.tool_summary?.isNotBlank() == true) meta.tool_summary else "view_file"
            output = viewF?.content?.takeIf { it.isNotBlank() }
                ?: fullOutputUri?.let { "[File content at $it]" }
                ?: ""
        }
        "write_to_file", "write_file" -> {
            val rawPath = (argsMap["TargetFile"]
                ?: argsMap["Path"]
                ?: argsMap["path"]
                ?: codeAct?.action_spec?.create_file?.path?.absolute_uri
                ?: codeAct?.action_result?.edit?.absolute_uri
                ?: "").removePrefix("file://")
            if (rawPath.isNotBlank()) filePaths = listOf(rawPath)
            val fileName = rawPath.substringAfterLast('/').ifBlank { rawPath }
            val codeContent = argsMap["CodeContent"] ?: argsMap["Content"] ?: ""
            val diff = formatUnifiedDiffLines(codeAct?.action_result?.edit?.diff?.unified_diff?.lines)
            command = if (fileName.isNotBlank()) fileName else if (meta?.tool_summary?.isNotBlank() == true) meta.tool_summary else rawName
            output = if (!diff.isNullOrBlank()) diff else addedFileDiff(codeContent)
        }
        "replace_file_content", "edit_file", "code_action", "codeaction" -> {
            val rawPath = (argsMap["TargetFile"]
                ?: argsMap["Path"]
                ?: argsMap["path"]
                ?: codeAct?.action_spec?.command?.file_?.absolute_uri
                ?: codeAct?.action_spec?.create_file?.path?.absolute_uri
                ?: codeAct?.action_result?.edit?.absolute_uri
                ?: "").removePrefix("file://")
            if (rawPath.isNotBlank()) filePaths = listOf(rawPath)
            val fileName = rawPath.substringAfterLast('/').ifBlank { rawPath }
            val startLine = argsMap["StartLine"]?.toIntOrNull() ?: codeAct?.action_spec?.command?.line_range?.start_line
            val endLine = argsMap["EndLine"]?.toIntOrNull() ?: codeAct?.action_spec?.command?.line_range?.end_line
            val lineRange = if (startLine != null && endLine != null) " (lines $startLine-$endLine)" else ""
            command = if (fileName.isNotBlank()) "$fileName$lineRange" else if (meta?.tool_summary?.isNotBlank() == true) meta.tool_summary else rawName
            val diff = formatUnifiedDiffLines(codeAct?.action_result?.edit?.diff?.unified_diff?.lines)
            val genericResult = step.generic?.result?.result?.takeIf { it.isNotBlank() }
            output = if (!diff.isNullOrBlank()) diff else genericResult ?: run {
                val target = argsMap["TargetContent"] ?: argsMap["Target"] ?: ""
                val replacement = argsMap["ReplacementContent"] ?: argsMap["Replacement"] ?: ""
                if (target.isNotBlank() || replacement.isNotBlank()) {
                    buildString {
                        append("--- Target (${startLine ?: 1}-${endLine ?: "?"})\n")
                        append("+++ Replacement\n")
                        if (target.isNotEmpty()) target.lineSequence().forEach { append('-').append(it).append('\n') }
                        if (replacement.isNotEmpty()) replacement.lineSequence().forEach { append('+').append(it).append('\n') }
                    }.trimEnd()
                } else ""
            }
        }
        "multi_replace_file_content" -> {
            val rawPath = (argsMap["TargetFile"]
                ?: argsMap["Path"]
                ?: codeAct?.action_spec?.command?.file_?.absolute_uri
                ?: codeAct?.action_result?.edit?.absolute_uri
                ?: "").removePrefix("file://")
            if (rawPath.isNotBlank()) filePaths = listOf(rawPath)
            val fileName = rawPath.substringAfterLast('/').ifBlank { rawPath }
            command = if (fileName.isNotBlank()) "$fileName (multi-replace)" else if (meta?.tool_summary?.isNotBlank() == true) meta.tool_summary else "multi_replace_file_content"
            val diff = formatUnifiedDiffLines(codeAct?.action_result?.edit?.diff?.unified_diff?.lines)
            output = if (!diff.isNullOrBlank()) diff else (argsMap["ReplacementChunks"] ?: "")
        }
        "list_dir" -> {
            val rawDir = (argsMap["DirectoryPath"]
                ?: listDir?.directory_path_uri
                ?: "").removePrefix("file://")
            val dirName = rawDir.substringAfterLast('/').ifBlank { rawDir }
            command = if (dirName.isNotBlank()) dirName else if (meta?.tool_summary?.isNotBlank() == true) meta.tool_summary else "list_dir"
            output = if (listDir != null && listDir.results.isNotEmpty()) {
                listDir.results.joinToString("\n") { entry ->
                    val icon = if (entry.is_dir) "📁" else "📄"
                    val size = if (entry.size_bytes > 0L) " (${entry.size_bytes} B)" else ""
                    "$icon ${entry.name}$size"
                }
            } else if (listDir != null && listDir.children.isNotEmpty()) {
                listDir.children.joinToString("\n") { "📄 $it" }
            } else ""
        }
        "grep_search" -> {
            val query = argsMap["Query"] ?: grepS?.query ?: ""
            val searchPath = (argsMap["SearchPath"]
                ?: grepS?.search_path_uri
                ?: "").removePrefix("file://")
            val pathDisplay = searchPath.substringAfterLast('/').ifBlank { searchPath }
            command = if (query.isNotBlank() && pathDisplay.isNotBlank()) "\"$query\" in $pathDisplay"
                else if (query.isNotBlank()) query
                else if (meta?.tool_summary?.isNotBlank() == true) meta.tool_summary
                else "grep_search"
            output = if (grepS != null && grepS.results.isNotEmpty()) {
                grepS.results.joinToString("\n") { "${it.relative_path.ifBlank { it.absolute_path }}:${it.line_number}: ${it.content}" }
            } else {
                grepS?.raw_output ?: grepS?.command_run ?: ""
            }
        }
        "find", "find_by_name" -> {
            val pattern = argsMap["Pattern"] ?: findF?.pattern ?: "*"
            val dir = (argsMap["SearchDirectory"] ?: findF?.search_directory ?: "").removePrefix("file://").substringAfterLast('/')
            command = if (dir.isNotBlank()) "$pattern in $dir" else "find $pattern"
            output = findF?.truncated_output?.takeIf { it.isNotBlank() } ?: findF?.raw_output ?: findF?.command_run ?: ""
        }
        "search_web" -> {
            val query = argsMap["query"] ?: searchW?.query ?: ""
            val metaSummary = meta?.tool_summary ?: ""
            command = if (query.isNotBlank()) query else if (metaSummary.isNotBlank()) metaSummary else "search_web"
            output = buildString {
                if (searchW != null && searchW.summary.isNotBlank()) {
                    append(searchW.summary)
                }
                if (searchW != null && searchW.web_documents.isNotEmpty()) {
                    if (isNotEmpty()) append("\n\n")
                    searchW.web_documents.forEach { r ->
                        append("• ${r.title} (${r.url})\n  ${r.summary.ifBlank { r.text }}\n")
                    }
                }
            }
        }
        "read_url", "read_url_content" -> {
            val url = argsMap["Url"] ?: readUrl?.url ?: ""
            val metaSummary = meta?.tool_summary ?: ""
            command = if (url.isNotBlank()) url else if (metaSummary.isNotBlank()) metaSummary else "read_url"
            output = readUrl?.web_document?.text?.takeIf { it.isNotBlank() } ?: readUrl?.web_document?.summary ?: ""
        }
        "generate_image" -> {
            val prompt = argsMap["Prompt"] ?: genImg?.prompt ?: ""
            val metaSummary = meta?.tool_summary ?: ""
            command = if (prompt.isNotBlank()) prompt else if (metaSummary.isNotBlank()) metaSummary else "generate_image"
            val inlineBytes = genImg?.generated_media?.inline_data
            val inlineBase64 = if (inlineBytes != null && inlineBytes.size > 0) inlineBytes.base64() else ""
            val imageBase64 = genImg?.generated_image?.base64_data?.takeIf { it.isNotBlank() } ?: ""

            output = when {
                inlineBase64.isNotBlank() -> {
                    val mime = genImg?.generated_media?.mime_type?.takeIf { it.isNotBlank() } ?: "image/png"
                    "data:$mime;base64,$inlineBase64"
                }
                imageBase64.isNotBlank() -> {
                    val mime = genImg?.generated_image?.mime_type?.takeIf { it.isNotBlank() } ?: "image/png"
                    "data:$mime;base64,$imageBase64"
                }
                genImg?.generated_media?.uri?.isNotBlank() == true -> {
                    genImg.generated_media?.uri.orEmpty()
                }
                genImg?.generated_image?.uri?.isNotBlank() == true -> {
                    genImg.generated_image?.uri.orEmpty()
                }
                else -> ""
            }
        }
        "call_mcp_tool" -> {
            val sName = argsMap["ServerName"] ?: mcp?.server_name ?: ""
            val tName = argsMap["ToolName"] ?: mcp?.tool_call?.name ?: ""
            val metaSummary = meta?.tool_summary ?: ""
            command = if (sName.isNotBlank() && tName.isNotBlank()) "$sName / $tName" else if (tName.isNotBlank()) tName else if (metaSummary.isNotBlank()) metaSummary else "call_mcp_tool"
            output = mcp?.result_string?.takeIf { it.isNotBlank() }
                ?: mcp?.result_uri?.let { "[Result at $it]" }
                ?: ""
        }
        "ask_choices", "ask_question", "user_choice" -> {
            val askQuestions = askQ?.questions?.takeIf { it.isNotEmpty() }
                ?: step.requested_interaction?.ask_question?.questions?.takeIf { it.isNotEmpty() }

            val titleText = meta?.tool_action?.takeIf { it.isNotBlank() }
                ?: meta?.tool_summary?.takeIf { it.isNotBlank() }
                ?: "Questionnaire"

            if (askQuestions != null && askQuestions.isNotEmpty()) {
                questionnaire = ChoiceQuestionnaire.fromProto(
                    title = titleText,
                    questions = askQuestions,
                    description = meta?.tool_action?.takeIf { it != titleText }
                )
            }
            command = titleText

            val completedResponses = step.completed_interactions
                .mapNotNull { it.response?.ask_question?.responses }
                .flatten()
                .filter { it.question.isNotBlank() }

            if (completedResponses.isNotEmpty()) {
                output = completedResponses.joinToString("\n\n") { resp ->
                    val selectedIds = resp.selected_option_ids
                    val matchedOpts = resp.options.filter { opt -> selectedIds.contains(opt.id) || selectedIds.contains(opt.text) }
                    val answerText = when {
                        resp.skipped -> "Skipped"
                        matchedOpts.isNotEmpty() -> matchedOpts.joinToString(", ") { it.text }
                        resp.write_in_response.isNotBlank() -> "Other: \"${resp.write_in_response}\""
                        selectedIds.isNotEmpty() -> selectedIds.joinToString(", ")
                        else -> "Submitted"
                    }
                    "• ${resp.question}: $answerText"
                }
            } else if (askQuestions != null && askQuestions.isNotEmpty()) {
                val answeredQuestions = askQuestions.filter { it.selected_option_ids.isNotEmpty() || it.write_in_response.isNotBlank() || it.skipped }
                if (answeredQuestions.isNotEmpty()) {
                    output = answeredQuestions.joinToString("\n\n") { q ->
                        val matchedOpts = q.options.filter { opt -> q.selected_option_ids.contains(opt.id) || q.selected_option_ids.contains(opt.text) }
                        val answerText = when {
                            q.skipped -> "Skipped"
                            matchedOpts.isNotEmpty() -> matchedOpts.joinToString(", ") { it.text }
                            q.write_in_response.isNotBlank() -> "Other: \"${q.write_in_response}\""
                            q.selected_option_ids.isNotEmpty() -> q.selected_option_ids.joinToString(", ")
                            else -> "Submitted"
                        }
                        "• ${q.question}: $answerText"
                    }
                } else {
                    output = askQuestions.joinToString("\n\n") { q ->
                        "${q.question}\n" + q.options.joinToString("\n") { opt -> "• ${opt.text}" }
                    }
                }
            }
        }
        else -> {
            command = meta?.tool_action?.takeIf { it.isNotBlank() }
                ?: meta?.tool_summary?.takeIf { it.isNotBlank() }
                ?: rawName
            output = step.generic?.result?.result?.takeIf { it.isNotBlank() }
                ?: fullOutputUri?.let { "[Output at $it]" }
                ?: ""
        }
    }

    if (command.isBlank()) {
        command = meta?.tool_action?.ifBlank { meta.tool_summary.ifBlank { rawName } } ?: rawName
    }

    val status = when (step.status) {
        CortexStepStatus.CORTEX_STEP_STATUS_DONE -> {
            userRespondedStepIndices.remove(stepIndex)
            "SUCCESS"
        }
        CortexStepStatus.CORTEX_STEP_STATUS_ERROR -> {
            userRespondedStepIndices.remove(stepIndex)
            "FAILED"
        }
        CortexStepStatus.CORTEX_STEP_STATUS_CANCELED -> {
            userRespondedStepIndices.remove(stepIndex)
            when {
                output.contains("rejected", ignoreCase = true) -> "REJECTED"
                output.contains("terminated", ignoreCase = true) || output.contains("stopped", ignoreCase = true) -> "TERMINATED"
                step.requested_interaction != null -> "REJECTED"
                else -> "TERMINATED"
            }
        }
        CortexStepStatus.CORTEX_STEP_STATUS_WAITING -> {
            if (toolType == ToolType.ASK_CHOICE) {
                if (userRespondedStepIndices.contains(stepIndex)) "RUNNING" else "AWAITING_CHOICE"
            } else {
                if (userRespondedStepIndices.contains(stepIndex)) "RUNNING" else "PENDING_APPROVAL"
            }
        }
        CortexStepStatus.CORTEX_STEP_STATUS_RUNNING,
        CortexStepStatus.CORTEX_STEP_STATUS_PENDING,
        CortexStepStatus.CORTEX_STEP_STATUS_GENERATING,
        CortexStepStatus.CORTEX_STEP_STATUS_QUEUED -> {
            if (toolType == ToolType.ASK_CHOICE && !userRespondedStepIndices.contains(stepIndex)) {
                "AWAITING_CHOICE"
            } else {
                "RUNNING"
            }
        }
        else -> if (step.requested_interaction != null || toolType == ToolType.ASK_CHOICE) {
            if (userRespondedStepIndices.contains(stepIndex)) "RUNNING" else if (toolType == ToolType.ASK_CHOICE) "AWAITING_CHOICE" else "PENDING_APPROVAL"
        } else "RUNNING"
    }

    val startMs = parseTimestampToMillis(step.metadata?.started_at) ?: parseTimestampToMillis(step.metadata?.created_at)
    val endMs = parseTimestampToMillis(step.metadata?.completed_at) ?: parseTimestampToMillis(step.metadata?.finished_generating_at)
    val toolDurationMs = if (startMs != null && endMs != null && endMs >= startMs) {
        endMs - startMs
    } else null

    return ToolCall(
        id = toolId,
        name = rawName,
        toolType = toolType,
        command = command,
        output = output,
        status = status,
        exitCode = exitCode,
        durationMs = toolDurationMs,
        stepIndex = stepIndex,
        trajectoryId = trajectoryId,
        filePaths = filePaths,
        inputRaw = if (isHubStructuredInputToolName(rawName)) extractHubSubagentInputRaw(step, argsMap, tcMeta?.arguments_json) else null,
        interactionType = when {
            step.requested_interaction?.permission != null -> "permission"
            step.requested_interaction?.mcp != null -> "mcp"
            step.requested_interaction?.approval_interaction != null -> "approvalInteraction"
            step.requested_interaction?.read_url_content != null -> "readUrlContent"
            step.requested_interaction?.browser_action != null -> "browserAction"
            else -> null
        },
        questionnaire = questionnaire,
        nativeApprovalScopes = step.requested_interaction?.permission?.let { permission ->
            permission.approval_scope_filter.map { it.name }.takeIf { it.isNotEmpty() }
                ?: if (permission.persist_suggestion_type.name == "PERSIST_SUGGESTION_TYPE_BLOCKED")
                    listOf("PERMISSION_SCOPE_ONCE") else null
        }
    )
}

/**
 * The chat turn of a user-input step. A request sent by a voice call shows what was said (and the voice's line),
 * without the call's prompt scaffolding or the speech clips; the full prompt stays in [ChatTurn.User.rawText].
 */
internal fun TrajectoryEngine.userTurnOf(step: Step, stepIndex: Int): ChatTurn.User {
    val userText = extractUserText(step.user_input)
    val tags = step.user_input?.tags.orEmpty()
    val clientMessageId = tags.firstOrNull { it.startsWith(CLIENT_MSG_TAG_PREFIX) }?.removePrefix(CLIENT_MSG_TAG_PREFIX)?.takeIf { it.isNotBlank() }
    val createdAt = parseTimestampToMillis(step.metadata?.created_at)?.takeIf { it > 0 }
    val voice = VoiceTurn.parse(userText, tags)
    // The first trajectory step cannot supplement a prior user turn; older clients mislabeled it.
    val isSupplement = stepIndex != 0 && ai.antigem.data.remote.services.AgyChatService.STEERING_TAG in tags
    // files sent by path are listed in the message's hidden text: shown as cards (the text keeps the list, hidden
    // on screen, so editing the message brings the files back)
    val (displayText, directAttachments) = ai.antigem.data.files.AttachedFiles.restoreMessage(
        attachmentContext, conversationId, "agy", clientMessageId, userText,
        extractUserAttachments(step.user_input, stepIndex), inlineTextInPrompt = true
    )
    val attachments = deduplicateUserAttachments(
        directAttachments + ai.antigem.data.files.AttachedFiles.extract(displayText, "att_$stepIndex").second
    )
    if (voice == null) return ChatTurn.User(stepIndex = stepIndex, text = displayText, attachments = attachments, createdAt = createdAt, clientMessageId = clientMessageId, isSupplement = isSupplement)
    return ChatTurn.User(
        stepIndex = stepIndex,
        text = voice.spoken.ifBlank { "Voice request" },
        attachments = attachments.filterNot { it.isAudio },
        createdAt = createdAt,
        viaVoice = true,
        voiceLine = voice.voiceLine,
        rawText = userText,
        clientMessageId = clientMessageId,
        isSupplement = isSupplement
    )
}

internal fun extractUserText(userInput: CortexStepUserInput?): String {
    if (userInput == null) return ""
    val direct = userInput.user_response.takeIf { it.isNotBlank() }
        ?: userInput.query.takeIf { it.isNotBlank() }
        ?: ""
    if (direct.isNotBlank()) return direct
    val itemsText = userInput.items.mapNotNull { it.text.takeIf { t -> t.isNotBlank() } }.joinToString("\n")
    return itemsText
}

internal fun extractUserAttachments(userInput: CortexStepUserInput?, stepIndex: Int): List<ChatAttachment> {
    if (userInput == null) return emptyList()
    val list = mutableListOf<ChatAttachment>()

    userInput.media.forEachIndexed { idx, media ->
        val resolvedMime = media.mime_type
        val cleanUri = (media.uri).removePrefix("file://")
        val base64Data = if (media.inline_data.size > 0) media.inline_data.base64() else ""
        if (resolvedMime.isBlank() && cleanUri.isBlank() && base64Data.isBlank()) {
            return@forEachIndexed
        }
        val isAud = resolvedMime.startsWith("audio/") || cleanUri.endsWith(".m4a", true) || cleanUri.endsWith(".mp3", true) || cleanUri.endsWith(".wav", true) || cleanUri.endsWith(".ogg", true)
        val isImg = resolvedMime.startsWith("image/") || cleanUri.endsWith(".png", true) || cleanUri.endsWith(".jpg", true) || cleanUri.endsWith(".jpeg", true) || cleanUri.endsWith(".webp", true) || cleanUri.endsWith(".gif", true) || cleanUri.endsWith(".svg", true)
        val dur = (media.duration_seconds).toInt()
        val resolvedName = when {
            media.display_name.isNotBlank() && !media.display_name.startsWith("attachment_") -> media.display_name
            media.description.isNotBlank() -> media.description
            isAud -> if (dur > 0) {
                val mins = dur / 60
                val secs = dur % 60
                "Voice Note (${String.format("%d:%02d", mins, secs)})"
            } else "Voice Note"
            isImg -> "Image"
            else -> "attachment_$idx"
        }
        list.add(
            ChatAttachment(
                id = "att_${stepIndex}_$idx",
                name = resolvedName,
                path = cleanUri,
                isImage = isImg,
                isAudio = isAud,
                durationSeconds = dur,
                mimeType = resolvedMime.ifBlank { if (isAud) "audio/mp4" else if (isImg) "image/jpeg" else "" },
                base64 = if (base64Data.isNotBlank()) base64Data else null
            )
        )
    }

    userInput.images.forEachIndexed { idx, img ->
        val cleanUri = (img.uri).removePrefix("file://")
        val base64Data = img.base64_data
        if (cleanUri.isNotBlank() || base64Data.isNotBlank()) {
            val mime = img.mime_type.takeIf { it.isNotBlank() } ?: "image/jpeg"
            list.add(
                ChatAttachment(
                    id = "att_${stepIndex}_img_$idx",
                    name = img.caption.takeIf { it.isNotBlank() } ?: "Image",
                    path = cleanUri,
                    isImage = true,
                    isAudio = false,
                    durationSeconds = 0,
                    mimeType = mime,
                    base64 = if (base64Data.isNotBlank()) base64Data else null
                )
            )
        }
    }

    return deduplicateUserAttachments(list)
}

/**
 * Deduplicates user message attachments extracted from overlapping sources
 * (e.g. `userInput.media` + `userInput.images` + hidden path blocks), merging
 * richer path/base64/name fields into the first occurrence so 2 images stay 2.
 */
internal fun deduplicateUserAttachments(items: List<ChatAttachment>): List<ChatAttachment> {
    if (items.size <= 1) return items
    val result = mutableListOf<ChatAttachment>()
    val byPath = mutableMapOf<String, Int>()
    val byPayload = mutableMapOf<String, Int>()

    fun normalizedPath(path: String): String =
        path.trim().removePrefix("file://").trimEnd('/')

    fun payloadFingerprint(att: ChatAttachment): String? {
        val b64 = att.base64?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val mime = att.mimeType.orEmpty().lowercase()
        return "$mime:${b64.length}:${b64.take(64)}:${b64.takeLast(64)}"
    }

    fun isGenericName(name: String): Boolean =
        name.isBlank() || name.equals("Image", ignoreCase = true) ||
            name.equals("Attachment", ignoreCase = true) || name.startsWith("attachment_")

    for (att in items) {
        val normPath = normalizedPath(att.path)
        val fingerprint = payloadFingerprint(att)
        val existingIdx = (if (normPath.isNotEmpty()) byPath[normPath] else null)
            ?: (if (fingerprint != null) byPayload[fingerprint] else null)

        if (existingIdx != null) {
            val prev = result[existingIdx]
            val merged = prev.copy(
                name = if (isGenericName(prev.name) && !isGenericName(att.name)) att.name else prev.name,
                path = prev.path.ifBlank { att.path },
                base64 = prev.base64?.takeIf { it.isNotBlank() } ?: att.base64,
                mimeType = prev.mimeType?.takeIf { it.isNotBlank() } ?: att.mimeType,
                isImage = prev.isImage || att.isImage,
                isAudio = prev.isAudio || att.isAudio,
                durationSeconds = if (prev.durationSeconds > 0) prev.durationSeconds else att.durationSeconds
            )
            result[existingIdx] = merged
            val mergedPath = normalizedPath(merged.path)
            if (mergedPath.isNotEmpty()) byPath[mergedPath] = existingIdx
            payloadFingerprint(merged)?.let { byPayload[it] = existingIdx }
        } else {
            val idx = result.size
            result.add(att)
            if (normPath.isNotEmpty()) byPath[normPath] = idx
            if (fingerprint != null) byPayload[fingerprint] = idx
        }
    }
    return result
}

internal fun extractTitleFromSystemMessage(msgText: String): String {
    val clean = msgText.trim()
    if (clean.startsWith("Schedule timer:", ignoreCase = true) || clean.startsWith("Schedule timer", ignoreCase = true)) {
        return "Schedule Timer"
    }
    if (clean.startsWith("Timer has expired", ignoreCase = true)) {
        return "Timer Expired"
    }
    if (clean.startsWith("Task completed:", ignoreCase = true)) {
        return "Task Completed"
    }
    if (clean.contains("[Message]", ignoreCase = true)) {
        val prefix = clean.substringBefore("[Message]").trim().removeSuffix(":")
        if (prefix.isNotBlank() && prefix.length <= 40) {
            return prefix
        }
        return "System Notification"
    }
    val firstLine = clean.lines().firstOrNull()?.trim() ?: ""
    if (firstLine.contains(":") && firstLine.indexOf(":") in 3..40) {
        val candidate = firstLine.substringBefore(":").trim()
        if (!candidate.contains("\n") && candidate.length <= 40) {
            return candidate
        }
    }
    return if (firstLine.isNotBlank() && firstLine.length <= 40) firstLine else "System Notification"
}

private fun formatUnifiedDiffLines(lines: List<UnifiedDiffLine>?): String? {
    if (lines.isNullOrEmpty()) return null
    return lines.joinToString("\n") { line ->
        val text = line.text
        when (line.type) {
            UnifiedDiffLineType.UNIFIED_DIFF_LINE_TYPE_INSERT ->
                if (text.startsWith("+")) text else "+$text"
            UnifiedDiffLineType.UNIFIED_DIFF_LINE_TYPE_DELETE ->
                if (text.startsWith("-")) text else "-$text"
            UnifiedDiffLineType.UNIFIED_DIFF_LINE_TYPE_UNCHANGED ->
                if (text.startsWith(" ") || text.startsWith("@@") || text.startsWith("+++") || text.startsWith("---")) text else " $text"
            else -> text
        }
    }
}

private fun addedFileDiff(content: String): String =
    if (content.isEmpty()) "" else content.lineSequence().joinToString("\n") { "+$it" }
