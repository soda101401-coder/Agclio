package ai.antigem.domain.chat

import android.util.Log
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.ToolCall
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Universal domain parser for converting raw AGY/Cortex steps into UI ChatMessage,
 * ChatAttachment, and ToolCall models.
 */
object TrajectoryParser {
    private const val TAG = "TrajectoryParser"

    fun normalizeToolName(name: String): String = when (name.lowercase().trim()) {
        "web_search", "search_web", "search" -> "web_search"
        "read_url", "read_url_content", "web_reader",
        "open_browser_url", "read_browser_page", "capture_browser_screenshot",
        "browser_get_dom", "list_browser_pages", "browser_refresh_page" -> "read_url"
        "run_command", "terminal", "bash",
        "shell_exec", "command_status", "send_command_input", "read_terminal", "execute_notebook" -> "bash"
        "view_file", "viewfile", "view_code_item", "view_file_outline", "read_notebook" -> "view_file"
        "edit_file", "modifyfile", "write_to_file", "replace_file_content", "codeaction",
        "filechange", "file_change", "move", "delete_directory", "write_blob", "edit_notebook" -> "edit_file"
        "list_dir", "listdirectory" -> "list_dir"
        "find", "find_by_name", "tool_search" -> "find"
        "grep_search", "code_search", "find_all_references" -> "grep_search"
        "generate_image", "generateimage" -> "generate_image"
        else -> name.lowercase().trim()
    }

    fun findLastUserStepIndex(steps: JSONArray): Int {
        for (i in (steps.length() - 1) downTo 0) {
            val step = steps.optJSONObject(i) ?: continue
            val stepType = step.optString("type", "")
            if (stepType == "CORTEX_STEP_TYPE_USER_INPUT" || step.has("userInput")) {
                val stepInfo = step.optJSONObject("metadata")?.optJSONObject("sourceTrajectoryStepInfo")
                return stepInfo?.optInt("stepIndex", step.optInt("stepIndex", i)) ?: step.optInt("stepIndex", i)
            }
        }
        return -1
    }

    /**
     * Parses steps JSON payload into chronological ChatMessages.
     */
    fun parseStepsToChatMessages(stepsJson: String, conversationId: String): List<ChatMessage> {
        return try {
            val root = JSONObject(stepsJson)
            val steps = root.optJSONArray("steps")
                ?: root.optJSONObject("update")?.optJSONObject("mainTrajectoryUpdate")?.optJSONObject("stepsUpdate")?.optJSONArray("steps")
                ?: root.optJSONObject("mainTrajectoryUpdate")?.optJSONObject("stepsUpdate")?.optJSONArray("steps")
                ?: root.optJSONObject("stepsUpdate")?.optJSONArray("steps")
                ?: return emptyList()
            val status = root.optJSONObject("update")?.optString("status", "") ?: root.optString("status", "")
            parseStepsArrayToChatMessages(steps, conversationId, status)
        } catch (e: Exception) {
            Log.e(TAG, "parseStepsToChatMessages error: ${e.message}")
            emptyList()
        }
    }

    /**
     * Parses steps array into chat messages with chronological tool ordering and live status.
     */
    fun parseStepsArrayToChatMessages(
        steps: JSONArray,
        conversationId: String,
        cascadeStatus: String = ""
    ): List<ChatMessage> {
        val messages = mutableListOf<ChatMessage>()
        try {
            val turnTools = linkedMapOf<String, ToolCall>()
            val turnStepTexts = sortedMapOf<Int, String>()
            val turnStepThoughts = sortedMapOf<Int, String>()
            var turnAssistantId: String? = null

            fun appendStepText(stepIndex: Int, text: String) {
                val existing = turnStepTexts[stepIndex]
                turnStepTexts[stepIndex] = if (existing != null) "$existing\n\n$text" else text
            }

            fun flushAssistant() {
                if (turnAssistantId != null || turnStepThoughts.isNotEmpty() || turnStepTexts.isNotEmpty() || turnTools.isNotEmpty()) {
                    messages.add(
                        ChatMessage(
                            id = turnAssistantId ?: UUID.randomUUID().toString(),
                            conversationId = conversationId,
                            role = MessageRole.ASSISTANT,
                            content = turnStepTexts.values.joinToString("\n\n").trim(),
                            thoughtText = turnStepThoughts.values.joinToString("\n\n").trim().takeIf { it.isNotBlank() },
                            toolCalls = turnTools.values.toList(),
                            isStreaming = false
                        )
                    )
                    turnStepThoughts.clear()
                    turnStepTexts.clear()
                    turnTools.clear()
                    turnAssistantId = null
                }
            }

            val imageRegex = Regex("""\[Attached Image:\s*([^\]]+)\]\(([^)]+)\)""", RegexOption.IGNORE_CASE)
            val fileRegex = Regex("""\[Attached File:\s*([^\]]+)\]\(([^)]+)\)""", RegexOption.IGNORE_CASE)

            for (i in 0 until steps.length()) {
                val step = steps.optJSONObject(i) ?: continue
                val stepType = step.optString("type", "")
                val stepInfo = step.optJSONObject("metadata")?.optJSONObject("sourceTrajectoryStepInfo")
                val stepIndex = stepInfo?.optInt("stepIndex", step.optInt("stepIndex", i)) ?: step.optInt("stepIndex", i)

                if (stepType == "CORTEX_STEP_TYPE_USER_INPUT" || step.has("userInput")) {
                    flushAssistant()
                    val userInput = step.optJSONObject("userInput")
                    var userText = ""
                    val userAttachments = mutableListOf<ChatAttachment>()
                    if (userInput != null) {
                        val items = userInput.optJSONArray("items")
                        userText = if (items != null && items.length() > 0) items.getJSONObject(0).optString("text", "")
                        else userInput.optString("content", "")

                        val mediaArr = userInput.optJSONArray("media")
                        if (mediaArr != null) {
                            for (mIdx in 0 until mediaArr.length()) {
                                val mObj = mediaArr.optJSONObject(mIdx) ?: continue
                                val mime = mObj.optString("mimeType", mObj.optString("mime_type", ""))
                                val cleanPath = mObj.optString("uri", "").removePrefix("file://")
                                val inline = mObj.optString("inlineData", mObj.optString("inline_data", ""))
                                if (mime.isBlank() && cleanPath.isBlank() && inline.isBlank()) continue
                                val dur = mObj.optInt("durationSeconds", mObj.optInt("duration_seconds", 0))
                                val isAud = mime.startsWith("audio/") || cleanPath.endsWith(".m4a", true) || cleanPath.endsWith(".mp3", true) || cleanPath.endsWith(".wav", true) || cleanPath.endsWith(".ogg", true)
                                val isImg = mime.startsWith("image/") || cleanPath.endsWith(".png", true) || cleanPath.endsWith(".jpg", true) || cleanPath.endsWith(".jpeg", true) || cleanPath.endsWith(".webp", true) || cleanPath.endsWith(".gif", true) || cleanPath.endsWith(".svg", true)
                                val desc = mObj.optString("description", if (isAud) "Voice note" else if (isImg) "Image" else "Attachment")
                                userAttachments.add(
                                    ChatAttachment(
                                        id = "att_${conversationId}_${stepIndex}_$mIdx", name = desc, path = cleanPath,
                                        isImage = isImg, isAudio = isAud, durationSeconds = dur,
                                        mimeType = mime.ifBlank { if (isAud) "audio/mp4" else if (isImg) "image/jpeg" else "" },
                                        base64 = inline.ifBlank { null }
                                    )
                                )
                            }
                        }

                        imageRegex.findAll(userText).forEachIndexed { idx, match ->
                            userAttachments.add(
                                ChatAttachment(
                                    id = "att_${conversationId}_${stepIndex}_img_$idx",
                                    name = match.groupValues[1].trim(),
                                    path = match.groupValues[2].trim().removePrefix("file://"),
                                    isImage = true, isAudio = false
                                )
                            )
                        }
                        fileRegex.findAll(userText).forEachIndexed { idx, match ->
                            userAttachments.add(
                                ChatAttachment(
                                    id = "att_${conversationId}_${stepIndex}_file_$idx",
                                    name = match.groupValues[1].trim(),
                                    path = match.groupValues[2].trim().removePrefix("file://"),
                                    isImage = false, isAudio = false
                                )
                            )
                        }
                    }
                    userAttachments.addAll(ai.antigem.data.files.AttachedFiles.extract(userText, "att_${conversationId}_$stepIndex").second)
                    val dedupedAttachments = deduplicateUserAttachments(userAttachments)
                    if (userText.isNotBlank() || dedupedAttachments.isNotEmpty()) {
                        messages.add(
                            ChatMessage(
                                id = "user_${conversationId}_$stepIndex", conversationId = conversationId,
                                role = MessageRole.USER, content = userText,
                                attachments = dedupedAttachments, stepIndex = stepIndex
                            )
                        )
                    }
                } else {
                    if (turnAssistantId == null) turnAssistantId = "assistant_${conversationId}_$stepIndex"

                    if (step.has("plannerResponse")) {
                        val pr = step.getJSONObject("plannerResponse")
                        val th = pr.optString("thinking", "")
                        val resp = pr.optString("response", "")
                        if (th.isNotBlank()) turnStepThoughts[stepIndex] = th
                        if (resp.isNotBlank()) appendStepText(stepIndex, resp)
                    }

                    if (stepType == "CORTEX_STEP_TYPE_NOTIFY_USER" || step.has("notifyUser") || step.has("notify_user")) {
                        extractNotifyUserJsonText(step)?.let { appendStepText(stepIndex, it) }
                        continue
                    }

                    val tool = extractToolCallFromStep(step, stepIndex, conversationId, cascadeStatus)
                    if (tool != null) {
                        val targetId = tool.id
                        turnTools[targetId] = tool.copy(id = targetId, name = normalizeToolName(tool.name))
                        val marker = "<!-- tool_call:$targetId -->"
                        if (turnStepTexts.values.none { it.contains(marker) }) appendStepText(stepIndex, marker)
                    } else {
                        extractStepErrorJson(step, stepIndex)?.let { stepErrJson ->
                            appendStepText(stepIndex, "<!-- error:$stepIndex -->\n$stepErrJson\n<!-- /error -->")
                        }
                    }
                }
            }
            flushAssistant()
        } catch (e: Exception) {
            Log.e(TAG, "parseStepsArrayToChatMessages error: ${e.message}")
        }
        return messages
    }

    /**
     * Extracts a ToolCall from a trajectory step.
     */
    fun extractToolCallFromStep(
        step: JSONObject,
        stepIndex: Int,
        conversationId: String,
        cascadeStatus: String = ""
    ): ToolCall? {
        val meta = step.optJSONObject("metadata")
        val stepInfo = meta?.optJSONObject("sourceTrajectoryStepInfo")
        val actualStepIndex = when {
            stepInfo?.has("stepIndex") == true -> stepInfo.getInt("stepIndex")
            step.has("stepIndex") -> step.getInt("stepIndex")
            else -> stepIndex
        }
        val trajId = stepInfo?.optString("trajectoryId", "")?.takeIf { it.isNotBlank() }
            ?: step.optString("trajectoryId", "").takeIf { it.isNotBlank() }

        val reqInteraction = step.optJSONObject("requestedInteraction")
        val perm = reqInteraction?.optJSONObject("permission")
            ?: reqInteraction?.optJSONObject("confirmation")
            ?: step.optJSONObject("permission")
            ?: meta?.optJSONObject("permission")

        val stepType = step.optString("type", "")
        val interactionType = when {
            perm != null || reqInteraction?.has("permission") == true -> "permission"
            reqInteraction?.has("mcp") == true -> "mcp"
            reqInteraction?.has("approvalInteraction") == true -> "approvalInteraction"
            reqInteraction?.has("readUrlContent") == true -> "readUrlContent"
            reqInteraction?.has("browserAction") == true -> "browserAction"
            step.has("mcpTool") || step.has("callMcpTool") || stepType.contains("MCP") ||
                reqInteraction?.optString("type")?.contains("MCP", ignoreCase = true) == true -> "mcp"
            step.has("generic") -> "approvalInteraction"
            step.has("readUrlContent") -> "readUrlContent"
            else -> "permission"
        }

        val rawCall = extractRawToolCallFromStep(step, actualStepIndex, conversationId, cascadeStatus) ?: return null
        return rawCall.copy(
            stepIndex = actualStepIndex,
            trajectoryId = trajId ?: rawCall.trajectoryId,
            interactionType = if (reqInteraction != null && (perm != null ||
                reqInteraction.has("mcp") || reqInteraction.has("approvalInteraction") ||
                reqInteraction.has("readUrlContent") || reqInteraction.has("browserAction"))) interactionType
                else rawCall.interactionType ?: interactionType,
            nativeApprovalScopes = perm?.let { permission ->
                val declared = permission.optJSONArray("approvalScopeFilter")
                val scopes = if (declared == null) emptyList() else (0 until declared.length()).mapNotNull {
                    declared.optString(it).takeIf { value -> value.startsWith("PERMISSION_SCOPE_") }
                }
                scopes.takeIf { it.isNotEmpty() } ?: if (permission.optString("persistSuggestionType") ==
                    "PERSIST_SUGGESTION_TYPE_BLOCKED") listOf("PERMISSION_SCOPE_ONCE") else null
            }
        )
    }

    private fun extractRawToolCallFromStep(
        step: JSONObject,
        stepIndex: Int,
        conversationId: String,
        cascadeStatus: String = ""
    ): ToolCall? {
        val meta = step.optJSONObject("metadata")
        val toolSummary = meta?.optString("toolSummary", "")?.trim() ?: ""
        val toolAction = meta?.optString("toolAction", "")?.trim() ?: ""
        val stepStatus = step.optString("status", "")
        val stepType = step.optString("type", "")

        val reqInteraction = step.optJSONObject("requestedInteraction")
        val perm = reqInteraction?.optJSONObject("permission")
            ?: reqInteraction?.optJSONObject("confirmation")
            ?: step.optJSONObject("permission")
            ?: meta?.optJSONObject("permission")

        val rc = step.optJSONObject("runCommand")
        val generic = step.optJSONObject("generic")
        val genericArgs = generic?.optJSONObject("args")
        val metaTc = meta?.optJSONObject("toolCall")
        val plannerPr = step.optJSONObject("plannerResponse")
        val callsArr = step.optJSONArray("tool_calls") ?: step.optJSONArray("toolCalls")
            ?: plannerPr?.optJSONArray("toolCalls") ?: plannerPr?.optJSONArray("tool_calls")
        val firstTc = callsArr?.optJSONObject(0)

        fun makeToolId(): String = stepIndex.toString()

        fun parseArgsJson(obj: JSONObject?): JSONObject? {
            if (obj == null) return null
            obj.optJSONObject("args")?.let { return it }
            obj.optJSONObject("argsJson")?.let { return it }
            obj.optJSONObject("arguments")?.let { return it }
            val jsonStr = obj.optString("argumentsJson", "").takeIf { it.isNotBlank() }
                ?: obj.optString("args", "").takeIf { it.isNotBlank() }
            if (jsonStr != null) {
                try { return JSONObject(jsonStr) } catch (_: Exception) {}
            }
            return null
        }
        val tcArgs = parseArgsJson(firstTc) ?: parseArgsJson(metaTc) ?: genericArgs

        val isStepRunning = stepStatus in setOf("CORTEX_STEP_STATUS_RUNNING", "CORTEX_STEP_STATUS_PENDING", "CORTEX_STEP_STATUS_GENERATING", "RUNNING")
        val isStepDone = stepStatus in setOf("CORTEX_STEP_STATUS_DONE", "DONE", "SUCCESS")

        val isProposedRunCommand = rc != null && rc.has("proposedCommandLine") &&
            rc.optString("commandLine", "").isBlank() &&
            (rc.optJSONObject("combinedOutput")?.optString("full") ?: rc.optString("output", "")).isBlank() &&
            !rc.has("exitCode")
        val isProposedGenericCommand = genericArgs?.has("CommandLine") == true && !step.has("runCommand")

        val isWaitingPermission = !isStepRunning && !isStepDone && (
            perm != null || (reqInteraction != null && reqInteraction.length() > 0) ||
            stepType == "CORTEX_STEP_TYPE_CONFIRM" || stepStatus == "CORTEX_STEP_STATUS_WAITING" ||
            stepStatus == "WAITING" || isProposedRunCommand || isProposedGenericCommand
        )

        fun resolveStatus(hasOutput: Boolean, isPending: Boolean = false): String = when {
            isStepDone -> "SUCCESS"
            stepStatus == "CORTEX_STEP_STATUS_ERROR" || stepStatus == "ERROR" || stepStatus == "FAILED" -> "FAILED"
            stepStatus == "CORTEX_STEP_STATUS_CANCELLED" || stepStatus == "CANCELLED" || stepStatus == "REJECTED" -> "REJECTED"
            stepStatus == "CORTEX_STEP_STATUS_WAITING" || stepStatus == "WAITING" || isPending -> "PENDING_APPROVAL"
            isStepRunning -> "RUNNING"
            else -> if (isPending) "PENDING_APPROVAL" else if (hasOutput) "SUCCESS" else "RUNNING"
        }

        // 0. Explicit Confirmation / Permission Request
        if (isWaitingPermission) {
            val isMcpWaiting = reqInteraction?.has("mcp") == true ||
                reqInteraction?.optString("type")?.contains("MCP", ignoreCase = true) == true ||
                step.has("mcpTool") || step.has("callMcpTool") || stepType.contains("MCP") ||
                genericArgs?.has("ServerName") == true || tcArgs?.has("ServerName") == true

            if (isMcpWaiting) {
                val mcp = step.optJSONObject("mcpTool") ?: step.optJSONObject("callMcpTool")
                    ?: step.optJSONObject("mcp") ?: reqInteraction?.optJSONObject("mcp")
                val sName = mcp?.optString("serverName", "")?.ifBlank {
                    tcArgs?.optString("ServerName", tcArgs.optString("serverName", genericArgs?.optString("ServerName", ""))) ?: ""
                } ?: ""
                val tName = mcp?.optJSONObject("toolCall")?.optString("name", "")
                    ?.ifBlank { mcp.optString("toolName", mcp.optString("name", "")) }
                    ?.ifBlank { tcArgs?.optString("ToolName", tcArgs.optString("toolName", genericArgs?.optString("ToolName", ""))) ?: "" } ?: ""
                val cmdDisplay = if (sName.isNotBlank() && tName.isNotBlank()) "$sName / $tName" else tName.ifBlank { toolSummary.ifBlank { "MCP Tool" } }
                val normName = if (sName.isNotBlank() && tName.isNotBlank()) "mcp_${sName}_$tName" else if (tName.isNotBlank()) "mcp_$tName" else "mcp_tool"
                return ToolCall(id = makeToolId(), name = normName, command = cmdDisplay, output = toolAction.ifBlank { "[Awaiting confirmation]" }, status = "PENDING_APPROVAL", interactionType = "mcp")
            }

            val rawToolName = perm?.optString("toolName", "")?.ifBlank {
                meta?.optJSONObject("toolCall")?.optString("name", "") ?: ""
            }?.ifBlank { generic?.optString("name", "") ?: "" } ?: ""

            val cmd = when {
                rc != null && rc.optString("commandLine", rc.optString("proposedCommandLine", rc.optString("CommandLine", rc.optString("command", "")))).isNotBlank() ->
                    rc.optString("commandLine", rc.optString("proposedCommandLine", rc.optString("CommandLine", rc.optString("command", ""))))
                perm?.optString("command", "")?.isNotBlank() == true -> perm.optString("command")
                perm?.optJSONObject("resource")?.optString("target", "")?.isNotBlank() == true -> perm.getJSONObject("resource").getString("target")
                tcArgs?.has("CommandLine") == true -> tcArgs.getString("CommandLine")
                tcArgs?.has("commandLine") == true -> tcArgs.getString("commandLine")
                tcArgs?.has("command") == true -> tcArgs.getString("command")
                tcArgs?.has("TargetFile") == true -> tcArgs.getString("TargetFile")
                tcArgs?.has("AbsolutePath") == true -> tcArgs.getString("AbsolutePath")
                tcArgs?.has("query") == true -> tcArgs.getString("query")
                generic?.optString("name", "")?.isNotBlank() == true -> generic.getString("name")
                else -> toolSummary.ifBlank { toolAction }
            }
            return ToolCall(
                id = makeToolId(), name = normalizeToolName(rawToolName.ifBlank { "bash" }),
                command = cmd.ifBlank { "Command execution" },
                output = toolAction.ifBlank { "[Awaiting confirmation]" }, status = "PENDING_APPROVAL"
            )
        }

        val parsedArgs = parseArgsJson(genericArgs ?: tcArgs)
        val genericResultPayload = generic?.optJSONObject("result")?.optJSONObject("payload")

        // Generic Step Pattern
        if (stepType == "CORTEX_STEP_TYPE_GENERIC" || genericArgs != null || parsedArgs != null || (stepType.isBlank() && metaTc != null)) {
            val name = generic?.optString("name", "")?.takeIf { it.isNotBlank() }
                ?: metaTc?.optString("name", "")?.takeIf { it.isNotBlank() }
                ?: parsedArgs?.optString("ToolName", parsedArgs.optString("toolName", ""))?.takeIf { it.isNotBlank() } ?: ""

            if (name.isNotBlank() || (parsedArgs != null && parsedArgs.length() > 0)) {
                val mName = if (name.isBlank() && parsedArgs?.has("CommandLine") == true) "run_command" else name
                val cmd = when {
                    parsedArgs?.has("CommandLine") == true -> parsedArgs.optString("CommandLine", "")
                    parsedArgs?.has("commandLine") == true -> parsedArgs.optString("commandLine", "")
                    parsedArgs?.has("query") == true -> parsedArgs.optString("query", "")
                    parsedArgs?.has("AbsolutePath") == true -> parsedArgs.optString("AbsolutePath", "")
                    parsedArgs?.has("TargetFile") == true -> parsedArgs.optString("TargetFile", "")
                    parsedArgs?.has("DirectoryPath") == true -> parsedArgs.optString("DirectoryPath", "")
                    parsedArgs?.has("Prompt") == true -> parsedArgs.optString("Prompt", "")
                    parsedArgs?.has("ServerName") == true -> {
                        val s = parsedArgs.optString("ServerName")
                        val t = parsedArgs.optString("ToolName")
                        if (s.isNotBlank() && t.isNotBlank()) "$s / $t" else t
                    }
                    else -> toolSummary.ifBlank { toolAction }
                }
                val out = when {
                    genericResultPayload?.has("runCommand") == true -> genericResultPayload.getJSONObject("runCommand").optJSONObject("combinedOutput")?.optString("full", "") ?: ""
                    genericResultPayload?.has("searchWeb") == true -> genericResultPayload.getJSONObject("searchWeb").optString("summary", "")
                    genericResultPayload?.has("viewFile") == true -> genericResultPayload.getJSONObject("viewFile").optString("content", "")
                    genericResultPayload?.has("codeAction") == true -> genericResultPayload.getJSONObject("codeAction").optString("diff", "")
                    genericResultPayload?.has("mcpTool") == true -> genericResultPayload.getJSONObject("mcpTool").optString("result", "")
                    else -> generic?.optJSONObject("result")?.optString("payload", "") ?: ""
                }
                val exitCode = if (genericResultPayload?.has("runCommand") == true) genericResultPayload.getJSONObject("runCommand").optInt("exitCode", 0) else null
                return ToolCall(
                    id = makeToolId(), name = normalizeToolName(mName.ifBlank { "unknown" }),
                    command = cmd, output = out,
                    status = resolveStatus(out.isNotBlank() || exitCode != null, isWaitingPermission),
                    exitCode = exitCode
                )
            }
        }

        // Run Command
        if (step.has("runCommand")) {
            val cmd = rc?.optString("commandLine", rc.optString("proposedCommandLine", rc.optString("CommandLine", rc.optString("command", ""))))
                ?.takeIf { it.isNotBlank() }
                ?: tcArgs?.optString("CommandLine", tcArgs.optString("commandLine", tcArgs.optString("command", ""))) ?: ""
            val out = rc?.optJSONObject("combinedOutput")?.optString("full") ?: rc?.optString("output", "") ?: ""
            val exitCode = if (rc != null && rc.has("exitCode")) rc.optInt("exitCode", 0) else null
            val toolStatus = resolveStatus(out.isNotBlank() || exitCode != null, isProposedRunCommand || isWaitingPermission || stepStatus == "CORTEX_STEP_STATUS_WAITING")
            return ToolCall(
                id = makeToolId(), name = "bash", command = cmd.ifBlank { toolSummary },
                output = if (toolStatus == "PENDING_APPROVAL" && out.isBlank()) toolAction.ifBlank { "[Awaiting confirmation]" } else out,
                status = toolStatus, exitCode = exitCode
            )
        }

        // MCP Tool Call
        if (step.has("mcpTool") || step.has("callMcpTool") || step.has("mcp") || stepType.contains("MCP")) {
            val mcp = step.optJSONObject("mcpTool") ?: step.optJSONObject("callMcpTool") ?: step.optJSONObject("mcp") ?: JSONObject()
            val serverName = mcp.optString("serverName", mcp.optString("server", "")).trim()
            val tcObj = mcp.optJSONObject("toolCall") ?: mcp.optJSONObject("call") ?: mcp.optJSONObject("mcpToolCall")
            val toolName = (tcObj?.optString("name", tcObj.optString("toolName", ""))?.ifBlank { mcp.optString("name", mcp.optString("toolName", "")) } ?: "").trim()
            val argsObj = tcObj?.optJSONObject("arguments") ?: tcObj?.optJSONObject("args") ?: mcp.optJSONObject("arguments") ?: mcp.optJSONObject("args")
            val argsJsonStr = tcObj?.optString("argumentsJson", "")?.takeIf { it.isNotBlank() }
                ?: tcObj?.optString("argsJson", "")?.takeIf { it.isNotBlank() }
                ?: mcp.optString("argumentsJson", "")?.takeIf { it.isNotBlank() }
            val parsedArgsObj = argsObj ?: argsJsonStr?.let { runCatching { JSONObject(it) }.getOrNull() }
            val argsSummary = when {
                parsedArgsObj != null -> {
                    val keys = parsedArgsObj.keys().asSequence().toList()
                    if (keys.size == 1) {
                        val v = parsedArgsObj.opt(keys[0])?.toString() ?: ""
                        "${keys[0]}: ${if (v.length > 80) "${v.take(80)}..." else v}"
                    } else parsedArgsObj.toString()
                }
                !argsJsonStr.isNullOrBlank() -> argsJsonStr.trim()
                else -> ""
            }
            val commandDisplay = when {
                serverName.isNotBlank() && toolName.isNotBlank() -> if (argsSummary.isNotBlank()) "$serverName / $toolName($argsSummary)" else "$serverName / $toolName"
                toolName.isNotBlank() -> if (argsSummary.isNotBlank()) "$toolName($argsSummary)" else toolName
                serverName.isNotBlank() -> "MCP: $serverName"
                else -> toolSummary.ifBlank { "MCP Tool" }
            }
            val resObj = mcp.opt("result") ?: mcp.opt("response") ?: mcp.opt("output")
            val resError = mcp.optString("error", "").takeIf { it.isNotBlank() }
            val outStr = when {
                resError != null -> "Error: $resError"
                resObj is JSONObject -> {
                    val contentArr = resObj.optJSONArray("content")
                    if (contentArr != null && contentArr.length() > 0) {
                        (0 until contentArr.length()).mapNotNull { contentArr.optJSONObject(it)?.optString("text", "")?.takeIf(String::isNotBlank) }
                            .joinToString("\n").ifBlank { resObj.toString(2) }
                    } else resObj.optString("value", resObj.optString("text", resObj.toString(2)))
                }
                resObj is JSONArray -> resObj.toString(2)
                resObj != null && resObj.toString().isNotBlank() -> resObj.toString()
                else -> ""
            }
            val hasOutput = outStr.isNotBlank() || resError != null
            val toolStatus = when {
                resError != null -> "FAILED"
                isWaitingPermission -> "PENDING_APPROVAL"
                isStepRunning || (!hasOutput && !isStepDone) -> "RUNNING"
                else -> resolveStatus(hasOutput, isWaitingPermission)
            }
            val normName = when {
                serverName.isNotBlank() && toolName.isNotBlank() -> "mcp_${serverName}_$toolName"
                toolName.isNotBlank() -> "mcp_$toolName"
                else -> "mcp_tool"
            }
            return ToolCall(
                id = makeToolId(), name = normName, command = commandDisplay,
                output = when {
                    toolStatus == "PENDING_APPROVAL" && outStr.isBlank() -> toolAction.ifBlank { "[Awaiting confirmation]" }
                    toolStatus == "RUNNING" && outStr.isBlank() -> toolAction.ifBlank { "Executing MCP tool..." }
                    else -> outStr
                },
                status = toolStatus, interactionType = "mcp"
            )
        }

        // View File (excluding VIEW_FILE_OUTLINE which has its own extractor)
        if (step.has("viewFile") || (stepType.contains("VIEW_FILE") && !stepType.contains("VIEW_FILE_OUTLINE"))) {
            val vf = step.optJSONObject("viewFile") ?: JSONObject()
            val rawPath = vf.optString("absolutePathUri", vf.optString("absolutePath", "")).removePrefix("file://")
            val startLine = vf.optInt("startLine", -1)
            val endLine = vf.optInt("endLine", -1)
            val lineRange = if (startLine > 0 && endLine > 0) " (lines $startLine-$endLine)" else if (endLine > 0) " (lines 1-$endLine)" else ""
            val fileName = rawPath.substringAfterLast('/').ifBlank { rawPath }
            val mediaUri = vf.optJSONObject("mediaData")?.optString("uri", "") ?: ""
            val numLines = vf.optInt("numLines", 0)
            val numBytes = vf.optInt("numBytes", 0)
            val rawContent = vf.optString("content", "")
            val out = when {
                rawContent.isNotBlank() -> rawContent
                mediaUri.isNotBlank() -> "[Image: $mediaUri]"
                numLines > 0 || numBytes > 0 -> "$rawPath\n$numLines lines, $numBytes bytes"
                rawPath.isNotBlank() -> rawPath
                else -> toolAction.ifBlank { toolSummary }
            }
            return ToolCall(
                id = makeToolId(), name = "view_file",
                command = if (fileName.isNotBlank()) "$fileName$lineRange" else toolSummary.ifBlank { "View File" },
                output = out, status = resolveStatus(out.isNotBlank())
            )
        }

        // List Directory
        if (step.has("listDirectory") || stepType.contains("LIST_DIRECTORY")) {
            val ld = step.optJSONObject("listDirectory") ?: JSONObject()
            val rawDir = ld.optString("directoryPathUri", ld.optString("directoryPath", "")).removePrefix("file://")
            val dirName = rawDir.substringAfterLast('/').ifBlank { rawDir }
            val resultsArr = ld.optJSONArray("results")
            val out = if (resultsArr != null && resultsArr.length() > 0) {
                (0 until resultsArr.length()).joinToString("\n") { idx ->
                    val item = resultsArr.getJSONObject(idx)
                    val size = item.optString("sizeBytes", "")
                    "${if (item.optBoolean("isDir", false)) "📁" else "📄"} ${item.optString("name", "")}${if (size.isNotBlank()) " ($size bytes)" else ""}"
                }
            } else ld.optString("output", rawDir.ifBlank { toolAction.ifBlank { toolSummary } })
            return ToolCall(id = makeToolId(), name = "list_dir", command = dirName.ifBlank { toolSummary.ifBlank { "Directory" } }, output = out, status = resolveStatus(out.isNotBlank()))
        }

        // Grep Search
        if (step.has("grepSearch") || stepType.contains("GREP")) {
            val gs = step.optJSONObject("grepSearch") ?: JSONObject()
            val query = gs.optString("query", "")
            val rawPath = gs.optString("searchPathUri", gs.optString("searchPath", "")).removePrefix("file://")
            val pathDisplay = rawPath.substringAfterLast('/').ifBlank { rawPath }
            val total = gs.optInt("totalResults", -1)
            val commandRun = gs.optString("commandRun", "")
            val out = when {
                total >= 0 -> "$total matches found for \"$query\" in $rawPath\n$commandRun"
                commandRun.isNotBlank() -> commandRun
                else -> toolAction.ifBlank { toolSummary }
            }
            return ToolCall(
                id = makeToolId(), name = "grep_search",
                command = if (query.isNotBlank()) "\"$query\" in $pathDisplay" else toolSummary.ifBlank { "Search Code" },
                output = out, status = resolveStatus(true)
            )
        }

        // Find Files (excluding FIND_ALL_REFERENCES and FINDINGS)
        if ((step.has("find") || stepType.contains("FIND")) && !stepType.contains("FINDINGS") && !stepType.contains("FIND_ALL_REFERENCES")) {
            val f = step.optJSONObject("find") ?: JSONObject()
            val pat = f.optString("pattern", "*")
            val rawDir = f.optString("searchDirectory", "").removePrefix("file://")
            val dir = rawDir.substringAfterLast('/')
            val out = f.optString("truncatedOutput", f.optString("output", rawDir.ifBlank { toolAction.ifBlank { toolSummary } }))
            return ToolCall(
                id = makeToolId(), name = "find",
                command = if (dir.isNotBlank()) "$pat in $dir" else toolSummary.ifBlank { "Find $pat" },
                output = out, status = resolveStatus(out.isNotBlank())
            )
        }

        // Edit / Modify File
        if (step.has("modifyFile") || step.has("codeAction") || step.has("fileChange") || step.has("file_change") ||
            stepType.contains("FILE_CHANGE") || stepType.contains("CODE_ACTION")) {
            val ca = step.optJSONObject("codeAction") ?: step.optJSONObject("modifyFile")
                ?: step.optJSONObject("fileChange") ?: step.optJSONObject("file_change") ?: JSONObject()
            val path = ca.optString("uri", ca.optString("absolutePathUri", ca.optString("absolute_path_uri", ca.optString("path", "")))).removePrefix("file://")
            val fileName = path.substringAfterLast('/').ifBlank { path }
            val diff = ca.optString("diff", ca.optString("patch", ca.optString("content", ca.optString("instruction", ""))))
            return ToolCall(
                id = makeToolId(), name = "edit_file",
                command = fileName.ifBlank { toolSummary.ifBlank { "Edit File" } },
                output = diff.ifBlank { toolAction.ifBlank { toolSummary.ifBlank { "File modified" } } },
                status = resolveStatus(true),
                filePaths = listOfNotNull(path.takeIf(String::isNotBlank))
            )
        }

        // Search Web
        if (step.has("searchWeb") || stepType.contains("SEARCH_WEB")) {
            val sw = step.optJSONObject("searchWeb") ?: JSONObject()
            val summary = sw.optString("summary", sw.optString("output", step.optString("content", "")))
            return ToolCall(
                id = makeToolId(), name = "web_search",
                command = sw.optString("query", "").ifBlank { toolSummary.ifBlank { "Web Search" } },
                output = summary.ifBlank { toolAction }, status = resolveStatus(summary.isNotBlank())
            )
        }

        // Read URL Content
        if (step.has("readUrlContent") || stepType.contains("READ_URL")) {
            val ru = step.optJSONObject("readUrlContent") ?: JSONObject()
            val content = ru.optString("markdown", ru.optString("content", ""))
            return ToolCall(
                id = makeToolId(), name = "read_url",
                command = ru.optString("url", "").ifBlank { toolSummary.ifBlank { "Read URL" } },
                output = content, status = resolveStatus(content.isNotBlank())
            )
        }

        // Generate Image
        if (step.has("generateImage") || stepType.contains("GENERATE_IMAGE")) {
            val gi = step.optJSONObject("generateImage") ?: JSONObject()
            val gm = gi.optJSONObject("generatedMedia")
            val mimeType = gm?.optString("mimeType", "image/jpeg")?.ifBlank { "image/jpeg" } ?: "image/jpeg"
            val inlineData = gm?.optString("inlineData", gm.optString("inline_data", "")) ?: ""
            val rawUri = gm?.optString("uri", "")?.ifBlank { gi.optString("uri", "") } ?: ""
            val output = if (inlineData.isNotBlank()) "data:$mimeType;base64,$inlineData" else rawUri
            return ToolCall(
                id = makeToolId(), name = "generate_image",
                command = gi.optString("prompt", "").ifBlank { toolSummary.ifBlank { "Generate Image" } },
                output = output, status = resolveStatus(output.isNotBlank())
            )
        }

        // Extended AGY steps (task_boundary, terminal/shell, code nav, file ops, notebook, browser)
        return extractExtraJsonToolCallFromStep(step, stepIndex, stepType, toolSummary, toolAction, ::resolveStatus)
    }

    /**
     * Extracts structured error JSON payload from a trajectory step if present.
     */
    fun extractStepErrorJson(step: JSONObject, stepIndex: Int): String? {
        fun JSONObject.says() = optString("userErrorMessage").isNotBlank() || optString("shortError").isNotBlank() ||
            optString("fullError").isNotBlank() || optString("modelErrorMessage").isNotBlank() || optString("message").isNotBlank() ||
            optInt("errorCode", 0) != 0
        val errObj = (step.optJSONObject("errorMessage")?.optJSONObject("error") ?: step.optJSONObject("error"))?.takeIf { it.says() }
        val plannerErr = step.optJSONObject("plannerResponse")?.optJSONObject("error")?.takeIf { it.says() }
        val stepType = step.optString("type", "")
        val isErrorStep = errObj != null || plannerErr != null || stepType.contains("ERROR", ignoreCase = true)
        val fallbackError = if (isErrorStep) null else (extractStepError(step) ?: return null)

        val target = errObj ?: plannerErr ?: step
        val userError = fallbackError ?: target.optString("userErrorMessage", "").takeIf { it.isNotBlank() }
            ?: if (stepType.contains("AUTH", ignoreCase = true)) "Authentication Required" else "Agent Execution Error"
        val shortError = target.optString("shortError", "").takeIf { it.isNotBlank() }
            ?: target.optString("message", "").takeIf { it.isNotBlank() }
            ?: target.optString("modelErrorMessage", "").takeIf { it.isNotBlank() } ?: ""
        val fullError = target.optString("fullError", "").takeIf { it.isNotBlank() } ?: ""
        val errorCode = if (target.has("errorCode")) target.optInt("errorCode") else if (target.has("code")) target.optInt("code") else null
        val errorId = target.optString("errorId", "")

        val title = when {
            shortError.contains("auth", ignoreCase = true) || userError.contains("auth", ignoreCase = true) -> "Authentication Required"
            shortError.contains("quota", ignoreCase = true) || shortError.contains("credit", ignoreCase = true) || errorCode == 429 -> "Quota / Usage Limit Exceeded"
            shortError.contains("model not found", ignoreCase = true) || shortError.contains("unknown model", ignoreCase = true) -> "Model Configuration Error"
            shortError.contains("network", ignoreCase = true) || shortError.contains("connect", ignoreCase = true) -> "Network / Server Connection Error"
            else -> "Agent Execution Error"
        }

        return JSONObject().apply {
            put("title", title)
            put("userMessage", userError)
            put("shortError", shortError)
            put("fullError", fullError)
            if (errorCode != null) put("errorCode", errorCode)
            if (errorId.isNotBlank()) put("errorId", errorId)
            if (fullError.isBlank() && errObj != null) put("rawJson", errObj.toString())
        }.toString()
    }

    /**
     * Extracts an error message from a trajectory step if present.
     */
    fun extractStepError(step: JSONObject): String? {
        fun extractFromErrObj(err: JSONObject?, fallbackMsg: String? = null): String? {
            if (err == null) return fallbackMsg
            val shortError = err.optString("shortError", "").takeIf { it.isNotBlank() }
            val userError = err.optString("userErrorMessage", "").takeIf { it.isNotBlank() }
            val message = err.optString("message", "").takeIf { it.isNotBlank() } ?: fallbackMsg
            return when {
                userError != null && shortError != null && userError != shortError -> "$userError: $shortError"
                shortError != null -> shortError
                userError != null -> userError
                else -> message
            }
        }
        step.optJSONObject("errorMessage")?.let { errMsgObj ->
            extractFromErrObj(errMsgObj.optJSONObject("error"), errMsgObj.optString("message", "").takeIf { it.isNotBlank() })?.let { return it }
        }
        extractFromErrObj(step.optJSONObject("error"))?.let { return it }
        (step.opt("error") as? String)?.takeIf { it.isNotBlank() }?.let { return it }
        step.optString("executionError", "").takeIf { it.isNotBlank() }?.let { return it }
        extractFromErrObj(step.optJSONObject("plannerResponse")?.optJSONObject("error"))?.let { return it }
        val stepType = step.optString("type", "")
        if (stepType.contains("ERROR", ignoreCase = true)) {
            return step.optString("description", "").takeIf { it.isNotBlank() } ?: "Agent execution terminated due to error."
        }
        val status = step.optString("status", "")
        if (status.contains("ERROR", ignoreCase = true) || status.contains("FAIL", ignoreCase = true)) {
            return "Model step error (${status.removePrefix("CORTEX_STEP_STATUS_").lowercase().replace('_', ' ')})"
        }
        return null
    }
}
