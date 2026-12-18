package ai.antigem.domain.chat

import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.PlanStepItem
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.domain.model.ToolCall
import exa.language_server_pb.CortexStepStatus
import exa.language_server_pb.CortexStepType
import exa.language_server_pb.Step
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private val HUB_SUBAGENT_TOOL_NAMES = setOf("invoke_subagent", "browser_subagent")
private const val HUB_UPDATE_STEPS_TOOL_NAME = "update_steps"
private val CONVERSATION_ID_REGEX = Regex(""""conversationId"\s*:\s*"([^"]+)"""")
private const val MAX_ACTION_TARGET_LEN = 36

internal fun isHubSubagentToolName(name: String): Boolean =
    name.trim().lowercase() in HUB_SUBAGENT_TOOL_NAMES

internal fun isHubStructuredInputToolName(name: String): Boolean {
    val lower = name.trim().lowercase()
    return lower in HUB_SUBAGENT_TOOL_NAMES || lower == HUB_UPDATE_STEPS_TOOL_NAME
}

internal fun extractHubSubagentInputRaw(
    step: Step,
    argsMap: Map<String, String>,
    argumentsJson: String?,
): String? {
    argumentsJson?.takeIf { it.isNotBlank() }?.let { return it }
    val invoke = step.invoke_subagent
    val browser = step.browser_subagent
    if (argsMap.isEmpty() && invoke == null && browser == null) return null
    return buildJsonObject {
        argsMap.forEach { (k, v) -> put(k, v) }
        if (invoke != null) {
            invoke.subagent_name.takeIf { it.isNotBlank() && "Role" !in argsMap }?.let { put("Role", it) }
            invoke.prompt.takeIf { it.isNotBlank() && "Prompt" !in argsMap }?.let { put("Prompt", it) }
            invoke.conversation_id.takeIf { it.isNotBlank() && "conversationId" !in argsMap }?.let { put("conversationId", it) }
        }
        if (browser != null) {
            browser.task_name.takeIf { it.isNotBlank() && "Role" !in argsMap }?.let { put("Role", it) }
            browser.task.takeIf { it.isNotBlank() && "Task" !in argsMap }?.let { put("Task", it) }
            browser.subagent_id.takeIf { it.isNotBlank() && "subagentId" !in argsMap }?.let { put("subagentId", it) }
            browser.task_summary.takeIf { it.isNotBlank() && "summary" !in argsMap }?.let { put("summary", it) }
        }
    }.toString()
}

/**
 * Summarizes live activity across `AgentStateUpdate.subtrajectory_updates` into a concise
 * human-readable status line (e.g. `"子代理 · 读取 Foo.kt"` / `"子代理 · 执行命令"`).
 */
fun summarizeSubtrajectoryUpdates(subtrajectorySteps: Map<String, Map<Int, Step>>): String? {
    if (subtrajectorySteps.isEmpty()) return null

    val activeEntries = subtrajectorySteps.entries.filter { (_, steps) ->
        steps.values.any { isSubtrajectoryStepActiveOrWaiting(it) }
    }
    val candidates = activeEntries.ifEmpty { subtrajectorySteps.entries.toList() }

    val selected = candidates.maxByOrNull { (_, steps) ->
        val latest = selectLatestSubtrajectoryStep(steps)
        val ts = latest?.let {
            parseTimestampToMillis(it.metadata?.started_at)
                ?: parseTimestampToMillis(it.metadata?.created_at)
                ?: parseTimestampToMillis(it.metadata?.completed_at)
        } ?: 0L
        val maxIdx = steps.keys.maxOrNull()?.toLong() ?: -1L
        ts * 100_000L + maxIdx
    } ?: return null

    val action = extractSubtrajectoryLatestAction(selected.value) ?: return null
    val activeCount = activeEntries.size
    return if (activeCount > 1) "子代理 ($activeCount) · $action" else "子代理 · $action"
}

/**
 * Inspects the latest active or most recent step inside a single subtrajectory and formats
 * a concise human-readable action label (e.g. `"读取 Foo.kt"`, `"执行命令"`, `"思考中"`).
 */
fun extractSubtrajectoryLatestAction(steps: Map<Int, Step>): String? {
    val step = selectLatestSubtrajectoryStep(steps) ?: return null
    return formatSubtrajectoryStepAction(step)
}

internal fun enrichSubagentToolCallOutput(
    toolCall: ToolCall,
    subtrajectorySteps: Map<String, Map<Int, Step>>,
): ToolCall {
    if (!isHubSubagentToolName(toolCall.name) || subtrajectorySteps.isEmpty()) return toolCall
    val input = parseJsonObjectOrNull(toolCall.inputRaw)
    val childId = extractSubagentChildId(toolCall, input)
    val status = ExecutionState.fromLegacyStatus(toolCall.status)
    val matchedSteps = resolveMatchingSubtrajectorySteps(
        childId = childId,
        input = input,
        isRunning = status == ExecutionState.RUNNING,
        subtrajectorySteps = subtrajectorySteps,
    ) ?: return toolCall
    val liveAction = extractSubtrajectoryLatestAction(matchedSteps) ?: return toolCall
    val liveSummary = "子代理 · $liveAction"
    val nextActionTitle = when {
        status == ExecutionState.RUNNING -> liveSummary
        toolCall.actionTitle.isNullOrBlank() -> liveSummary
        else -> toolCall.actionTitle
    }
    val nextOutput = if (toolCall.output.isBlank()) liveSummary else toolCall.output
    return if (nextActionTitle == toolCall.actionTitle && nextOutput == toolCall.output) {
        toolCall
    } else {
        toolCall.copy(actionTitle = nextActionTitle, output = nextOutput)
    }
}

internal fun extractHubSubagentActivity(
    toolCall: ToolCall,
    id: String,
    sequence: Int,
    stepIndex: Int,
    subtrajectorySteps: Map<String, Map<Int, Step>> = emptyMap(),
): StructuredBlock.SubagentActivity? {
    if (!isHubSubagentToolName(toolCall.name)) return null
    val input = parseJsonObjectOrNull(toolCall.inputRaw)
    fun arg(vararg keys: String): String = keys.firstNotNullOfOrNull { key ->
        (input?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
    }.orEmpty()

    val childId = extractSubagentChildId(toolCall, input)
    val role = arg("Role", "role", "subagent_name")
        .ifBlank { toolCall.command.takeIf { it.isNotBlank() && it != toolCall.name }.orEmpty() }
    val agentType = arg("TypeName", "type_name")
        .ifBlank { if (toolCall.name.equals("browser_subagent", ignoreCase = true)) "browser" else "" }
    val prompt = arg("Prompt", "prompt", "Task", "task")
    val execState = ExecutionState.fromLegacyStatus(toolCall.status)

    val matchedSteps = resolveMatchingSubtrajectorySteps(
        childId = childId,
        input = input,
        isRunning = execState == ExecutionState.RUNNING,
        subtrajectorySteps = subtrajectorySteps,
    )
    val liveProgress = matchedSteps?.let(::extractSubtrajectoryLatestAction)?.let { "子代理 · $it" }
    val outputSummary = extractSubagentOutputSummary(toolCall.output)
    val resultSummary = when {
        execState == ExecutionState.RUNNING -> liveProgress ?: outputSummary.orEmpty()
        !outputSummary.isNullOrBlank() -> outputSummary
        else -> liveProgress.orEmpty()
    }

    return StructuredBlock.SubagentActivity(
        id = id,
        sequence = sequence,
        status = execState,
        nativeEventId = stepIndex.toString(),
        childConversationId = childId,
        role = role,
        agentType = agentType,
        taskPrompt = prompt,
        resultSummary = resultSummary,
        durationMs = toolCall.durationMs,
    )
}

internal fun extractHubUpdateStepsPlan(
    toolCall: ToolCall,
    id: String,
    sequence: Int,
    stepIndex: Int,
): StructuredBlock.PlanProgress? {
    if (!toolCall.name.equals(HUB_UPDATE_STEPS_TOOL_NAME, ignoreCase = true)) return null
    if (ExecutionState.fromLegacyStatus(toolCall.status) != ExecutionState.SUCCESS) return null
    val input = parseJsonObjectOrNull(toolCall.inputRaw) ?: return null
    val rawSteps = input["steps"] as? JsonArray
        ?: (input["steps"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.let { encoded ->
            runCatching { Json.parseToJsonElement(encoded) as? JsonArray }.getOrNull()
        }
        ?: return null
    val steps = rawSteps.mapNotNull { entry ->
        val obj = entry as? JsonObject ?: return@mapNotNull null
        val title = (obj["title"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val rawStatus = (obj["status"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val stepStatus = when (rawStatus) {
            "done" -> "completed"
            null -> "unknown"
            else -> rawStatus
        }
        PlanStepItem(text = title, status = stepStatus)
    }
    val planStatus = if (steps.isEmpty() || steps.all { it.executionState == ExecutionState.SUCCESS }) {
        ExecutionState.SUCCESS
    } else ExecutionState.RUNNING
    return StructuredBlock.PlanProgress(
        id = id,
        sequence = sequence,
        status = planStatus,
        nativeEventId = stepIndex.toString(),
        steps = steps,
    )
}

private fun parseJsonObjectOrNull(raw: String?): JsonObject? =
    raw?.takeIf { it.isNotBlank() }?.let { text ->
        runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull()
    }

private fun extractSubagentChildId(toolCall: ToolCall, input: JsonObject?): String? {
    fun arg(vararg keys: String): String? = keys.firstNotNullOfOrNull { key ->
        (input?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
    }
    return CONVERSATION_ID_REGEX.find(toolCall.output)?.groupValues?.getOrNull(1)
        ?.takeIf { it.isNotBlank() }
        ?: arg("conversationId", "conversation_id", "subagentId", "subagent_id")
}

private fun resolveMatchingSubtrajectorySteps(
    childId: String?,
    input: JsonObject?,
    isRunning: Boolean,
    subtrajectorySteps: Map<String, Map<Int, Step>>,
): Map<Int, Step>? {
    if (subtrajectorySteps.isEmpty()) return null
    if (!childId.isNullOrBlank()) {
        subtrajectorySteps[childId]?.takeIf { it.isNotEmpty() }?.let { return it }
    }
    val altKeys = listOf("trajectoryId", "trajectory_id", "subagentId", "subagent_id", "conversationId", "conversation_id")
    for (key in altKeys) {
        val candidate = (input?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
        if (candidate != null) {
            subtrajectorySteps[candidate]?.takeIf { it.isNotEmpty() }?.let { return it }
        }
    }
    if (isRunning && subtrajectorySteps.size == 1) {
        return subtrajectorySteps.values.firstOrNull()?.takeIf { it.isNotEmpty() }
    }
    return null
}

private fun extractSubagentOutputSummary(output: String): String? {
    val trimmed = output.trim()
    if (trimmed.isBlank()) return null
    if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
        val obj = parseJsonObjectOrNull(trimmed)
        if (obj != null) {
            val fromJson = listOf("summary", "result", "message", "output").firstNotNullOfOrNull { key ->
                (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotBlank() }
            }
            return fromJson?.lineSequence()?.firstOrNull { it.isNotBlank() }?.trim()?.let(::truncateTarget)
        }
    }
    return trimmed.lineSequence().firstOrNull { it.isNotBlank() }?.trim()?.let(::truncateTarget)
}

private fun isSubtrajectoryStepActiveOrWaiting(step: Step): Boolean =
    isStepStatusActive(step.status) ||
        step.status == CortexStepStatus.CORTEX_STEP_STATUS_WAITING ||
        step.requested_interaction != null

private fun isSubtrajectoryNoiseStep(step: Step): Boolean =
    step.type == CortexStepType.CORTEX_STEP_TYPE_USER_INPUT ||
        step.type == CortexStepType.CORTEX_STEP_TYPE_DUMMY ||
        step.type == CortexStepType.CORTEX_STEP_TYPE_EPHEMERAL_MESSAGE ||
        step.type == CortexStepType.CORTEX_STEP_TYPE_CONVERSATION_HISTORY ||
        step.type == CortexStepType.CORTEX_STEP_TYPE_CHECKPOINT

private fun selectLatestSubtrajectoryStep(steps: Map<Int, Step>): Step? {
    if (steps.isEmpty()) return null
    val sorted = steps.entries.sortedBy { it.key }
    return sorted.lastOrNull { isSubtrajectoryStepActiveOrWaiting(it.value) && !isSubtrajectoryNoiseStep(it.value) }?.value
        ?: sorted.lastOrNull { isSubtrajectoryStepActiveOrWaiting(it.value) }?.value
        ?: sorted.lastOrNull { !isSubtrajectoryNoiseStep(it.value) }?.value
        ?: sorted.lastOrNull()?.value
}

private fun formatSubtrajectoryStepAction(step: Step): String? {
    val meta = step.metadata
    val args = step.generic?.args.orEmpty()
    val rawName = meta?.tool_call?.name?.trim()?.lowercase().orEmpty()

    if (step.status == CortexStepStatus.CORTEX_STEP_STATUS_WAITING || step.requested_interaction != null) {
        val isChoice = step.type == CortexStepType.CORTEX_STEP_TYPE_ASK_QUESTION ||
            rawName == "ask_question" ||
            step.ask_question != null ||
            step.requested_interaction?.ask_question != null
        return if (isChoice) "等待选择" else "等待确认"
    }

    if (step.type == CortexStepType.CORTEX_STEP_TYPE_PLANNER_RESPONSE || step.planner_response != null) {
        val pr = step.planner_response
        return when {
            !pr?.response.isNullOrBlank() -> if (isStepStatusActive(step.status)) "生成回复" else "已生成回复"
            !pr?.thinking.isNullOrBlank() -> "思考中"
            else -> "思考中"
        }
    }

    if (step.type == CortexStepType.CORTEX_STEP_TYPE_TASK_BOUNDARY || step.task_boundary != null) {
        val tb = step.task_boundary
        val label = tb?.task_status?.trim()?.takeIf { it.isNotBlank() }
            ?: tb?.task_name?.trim()?.takeIf { it.isNotBlank() }
        if (label != null) return truncateTarget(label)
    }

    if (step.type == CortexStepType.CORTEX_STEP_TYPE_NOTIFY_USER || step.notify_user != null) {
        val firstLine = step.notify_user?.notification_content?.lineSequence()?.firstOrNull { it.isNotBlank() }?.trim()
        return firstLine?.let(::truncateTarget) ?: "发送通知"
    }

    return when {
        rawName in setOf("view_file", "read_file") ||
            step.type == CortexStepType.CORTEX_STEP_TYPE_VIEW_FILE ||
            step.view_file != null -> {
            val fileName = extractBasename(
                args["AbsolutePath"] ?: args["Path"] ?: args["path"] ?: step.view_file?.absolute_path_uri
            )
            if (fileName != null) "读取 $fileName" else "读取文件"
        }
        rawName in setOf("write_to_file", "write_file", "replace_file_content", "multi_replace_file_content", "edit_file", "code_action", "codeaction") ||
            step.type == CortexStepType.CORTEX_STEP_TYPE_CODE_ACTION ||
            step.code_action != null ||
            step.write_to_file != null -> {
            val fileName = extractBasename(
                args["TargetFile"]
                    ?: args["Path"]
                    ?: args["path"]
                    ?: step.write_to_file?.target_file_uri
                    ?: step.code_action?.action_spec?.command?.file_?.absolute_uri
                    ?: step.code_action?.action_spec?.create_file?.path?.absolute_uri
                    ?: step.code_action?.action_result?.edit?.absolute_uri
            )
            if (fileName != null) "编辑 $fileName" else "编辑文件"
        }
        rawName in setOf("run_command", "bash", "terminal", "shell_exec") ||
            step.type == CortexStepType.CORTEX_STEP_TYPE_RUN_COMMAND ||
            step.type == CortexStepType.CORTEX_STEP_TYPE_SHELL_EXEC ||
            step.run_command != null -> "执行命令"
        rawName in setOf("list_dir", "list_directory") ||
            step.type == CortexStepType.CORTEX_STEP_TYPE_LIST_DIRECTORY ||
            step.list_directory != null -> {
            val dirName = extractBasename(args["DirectoryPath"] ?: step.list_directory?.directory_path_uri)
            if (dirName != null) "浏览 $dirName" else "浏览目录"
        }
        rawName == "grep_search" ||
            step.type == CortexStepType.CORTEX_STEP_TYPE_GREP_SEARCH ||
            step.grep_search != null -> {
            val query = (args["Query"] ?: step.grep_search?.query)?.trim()?.takeIf { it.isNotBlank() }
            if (query != null) "搜索 ${truncateTarget(query)}" else "搜索代码"
        }
        rawName in setOf("find", "find_by_name") ||
            step.type == CortexStepType.CORTEX_STEP_TYPE_FIND ||
            step.find != null -> {
            val pattern = (args["Pattern"] ?: step.find?.pattern)?.trim()?.takeIf { it.isNotBlank() }
            if (pattern != null) "查找 ${truncateTarget(pattern)}" else "查找文件"
        }
        rawName == "search_web" ||
            step.type == CortexStepType.CORTEX_STEP_TYPE_SEARCH_WEB ||
            step.search_web != null -> {
            val query = (args["query"] ?: step.search_web?.query)?.trim()?.takeIf { it.isNotBlank() }
            if (query != null) "搜索 ${truncateTarget(query)}" else "网页搜索"
        }
        rawName in setOf("read_url", "read_url_content", "read_resource") ||
            step.type == CortexStepType.CORTEX_STEP_TYPE_READ_URL_CONTENT ||
            step.type == CortexStepType.CORTEX_STEP_TYPE_READ_RESOURCE ||
            step.read_url_content != null -> "读取网页"
        rawName.startsWith("browser_") ||
            rawName == "open_browser_url" ||
            step.type == CortexStepType.CORTEX_STEP_TYPE_OPEN_BROWSER_URL ||
            step.type == CortexStepType.CORTEX_STEP_TYPE_READ_BROWSER_PAGE ||
            step.type == CortexStepType.CORTEX_STEP_TYPE_CAPTURE_BROWSER_SCREENSHOT ||
            step.type == CortexStepType.CORTEX_STEP_TYPE_BROWSER_CLICK_ELEMENT -> "操作浏览器"
        isHubSubagentToolName(rawName) ||
            step.type == CortexStepType.CORTEX_STEP_TYPE_INVOKE_SUBAGENT ||
            step.type == CortexStepType.CORTEX_STEP_TYPE_BROWSER_SUBAGENT ||
            step.invoke_subagent != null ||
            step.browser_subagent != null -> "调度子代理"
        rawName in setOf("call_mcp_tool", "mcp_tool") ||
            rawName.startsWith("mcp_") ||
            step.type == CortexStepType.CORTEX_STEP_TYPE_MCP_TOOL ||
            step.mcp_tool != null -> {
            val toolName = (args["ToolName"] ?: step.mcp_tool?.tool_call?.name ?: rawName.removePrefix("mcp_"))
                .trim().takeIf { it.isNotBlank() }
            if (toolName != null) "调用 ${truncateTarget(toolName)}" else "调用工具"
        }
        else -> {
            val fallback = meta?.tool_summary?.trim()?.takeIf { it.isNotBlank() }
                ?: meta?.tool_action?.trim()?.takeIf { it.isNotBlank() }
                ?: rawName.takeIf { it.isNotBlank() && it != "unknown_tool" }
            when {
                fallback != null -> truncateTarget(fallback)
                step.status == CortexStepStatus.CORTEX_STEP_STATUS_ERROR -> "执行出错"
                isStepStatusActive(step.status) -> "执行中"
                else -> null
            }
        }
    }
}

private fun extractBasename(rawPath: String?): String? {
    val clean = rawPath?.removePrefix("file://")?.trim()?.trimEnd('/')?.takeIf { it.isNotBlank() } ?: return null
    val base = clean.substringAfterLast('/').ifBlank { clean }
    return truncateTarget(base)
}

private fun truncateTarget(text: String): String =
    if (text.length <= MAX_ACTION_TARGET_LEN) text else text.take(MAX_ACTION_TARGET_LEN - 1).trimEnd() + "…"
