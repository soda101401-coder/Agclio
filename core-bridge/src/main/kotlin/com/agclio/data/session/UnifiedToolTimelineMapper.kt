package com.agclio.data.session

import com.agclio.data.json.int
import com.agclio.data.json.long
import com.agclio.data.json.str as jsonStr
import com.agclio.domain.model.ExecutionState
import com.agclio.domain.model.CanonicalToolFilePath
import com.agclio.domain.model.FileDiffEntry
import com.agclio.domain.model.PlanStepItem
import com.agclio.domain.model.StructuredBlock
import com.agclio.domain.model.ToolCall
import com.agclio.domain.model.ToolType
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Provider-agnostic normalizer for Rust `/api/v2/...` [ToolRecord] timeline entries.
 * Aligns T3 Code `ToolLifecycleItemType`, Zed `ToolKind`, and Vibe Kanban `ActionType`
 * into Agclio's unified [ToolType] and [StructuredBlock] timeline projections with zero
 * per-provider branching.
 */
object UnifiedToolTimelineMapper {

    fun resolveToolType(kind: String, name: String): ToolType {
        val k = kind.trim().lowercase()
        val n = name.trim().lowercase()
        // Rust AGY stores the exact native step kind. The recognized step enum names
        // must hit semantic aliases before broad "read"/"view" fallbacks.
        return resolveToken(k.removePrefix("cortex_step_type_"))
            ?: resolveToken(n)
            ?: when {
                k.contains("command") || k.contains("bash") || k.contains("shell") || k.contains("exec") -> ToolType.BASH
                k.contains("edit") || k.contains("write") || k.contains("patch") || k.contains("file_change") -> ToolType.EDIT_FILE
                k.contains("read") || k.contains("view") -> ToolType.VIEW_FILE
                k.contains("grep") || k.contains("search_code") || k.contains("ripgrep") -> ToolType.GREP_SEARCH
                k.contains("find") || k.contains("glob") -> ToolType.FIND
                k.contains("list") && k.contains("dir") -> ToolType.LIST_DIR
                k.contains("web_search") || k.contains("search_web") -> ToolType.SEARCH_WEB
                k.contains("fetch") || k.contains("read_url") || k.contains("web") -> ToolType.READ_URL
                k.contains("question") || k.contains("user_input") || k.contains("ask_") -> ToolType.ASK_CHOICE
                k.contains("image") -> ToolType.GENERATE_IMAGE
                k.contains("mcp") || k.contains("hook") || k.contains("dynamic_tool") -> ToolType.MCP
                else -> ToolType.UNKNOWN
            }
    }

    private fun resolveToken(token: String): ToolType? = when (token) {
        "bash", "run_command", "command", "command_execution", "command_run", "shell", "terminal", "execute", "exec" -> ToolType.BASH
        "edit_file", "file_change", "file_edit", "write_file", "write", "edit", "patch", "apply_patch", "multi_edit", "delete_file", "move_file", "delete", "move" -> ToolType.EDIT_FILE
        "view_file", "read_file", "file_read", "read", "open_file", "cat" -> ToolType.VIEW_FILE
        "list_dir", "list_directory", "list_files", "ls", "dir" -> ToolType.LIST_DIR
        "grep_search", "grep", "search", "code_search", "text_search", "ripgrep" -> ToolType.GREP_SEARCH
        "find", "find_by_name", "glob", "file_search" -> ToolType.FIND
        "search_web", "web_search", "google_search" -> ToolType.SEARCH_WEB
        "read_url", "read_url_content", "web_fetch", "fetch", "fetch_url", "browse" -> ToolType.READ_URL
        "generate_image", "image_view", "view_image", "image" -> ToolType.GENERATE_IMAGE
        "mcp", "mcp_tool_call", "dynamic_tool_call", "hook" -> ToolType.MCP
        "ask_question", "ask_user_question", "ask_choice", "user_input", "question" -> ToolType.ASK_CHOICE
        "system_notice", "system_notification" -> ToolType.SYSTEM_NOTIFICATION
        else -> null
    }

    fun extractFilePaths(meta: JsonObject?): List<String> {
        if (meta == null) return emptyList()
        val fromList = (meta["filePaths"] as? JsonArray ?: meta["paths"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
            .orEmpty()
        if (fromList.isNotEmpty()) return fromList.distinct()
        val single = listOfNotNull(
            meta.str("path"),
            meta.str("filePath"),
            meta.str("targetPath"),
            meta.str("file"),
        )
        return single.distinct()
    }

    /**
     * Projects optional rich companion blocks (`FileDiff`, `SubagentActivity`, `PlanProgress`)
     * from normalized [ToolRecord.meta] so all 7 Rust CLIs populate the unified Changes tab,
     * Subagent cards, and Plan progress cards identically.
     */
    fun extractCompanionBlocks(
        messageId: String,
        updatedAtMs: Long,
        record: ToolRecord,
        tool: ToolCall,
        canonicalFileChanges: List<CanonicalToolFilePath>? = null,
        useLegacyPlanProjection: Boolean = true,
        useLegacySubagentProjection: Boolean = true,
        nextSeq: () -> Int,
    ): List<StructuredBlock> {
        val meta = record.meta as? JsonObject
        val state = ExecutionState.fromLegacyStatus(tool.status)
        val result = ArrayList<StructuredBlock>(2)

        if (canonicalFileChanges == null) {
            // Genuine old remote snapshots only: current Rust owns normalization.
            if (meta != null) extractLegacyFileDiffBlock(updatedAtMs, tool, state, meta, nextSeq)?.let(result::add)
        } else if (canonicalFileChanges.isNotEmpty()) {
            // This is a light per-tool anchor and preview path receipt. The merged
            // turn block carries the single authoritative full diff.
            result.add(StructuredBlock.FileDiff(
                id = "tool_diff_${tool.id}", sequence = nextSeq(), timestampMs = updatedAtMs,
                status = state, entries = canonicalFileChanges.map { FileDiffEntry(it.path, it.changeType) },
                summary = tool.actionTitle.orEmpty(),
            ))
        }
        if (meta != null) {
            if (useLegacySubagentProjection) extractLegacySubagentBlock(messageId, updatedAtMs, record, tool, state, meta, nextSeq)?.let(result::add)
            if (useLegacyPlanProjection) extractLegacyPlanBlock(messageId, updatedAtMs, record, state, meta, nextSeq)?.let(result::add)
        }

        return result
    }

    private fun extractLegacyFileDiffBlock(
        updatedAtMs: Long,
        tool: ToolCall,
        state: ExecutionState,
        meta: JsonObject,
        nextSeq: () -> Int,
    ): StructuredBlock.FileDiff? {
        val rawDiffs = (meta["diffs"] as? JsonArray)
            ?: (meta["fileChanges"] as? JsonArray)
            ?: (meta["changes"] as? JsonArray)
        val entries = if (rawDiffs != null) {
            rawDiffs.mapNotNull { elem ->
                val obj = elem as? JsonObject ?: return@mapNotNull null
                val path = obj.str("path") ?: obj.str("filePath") ?: obj.str("newPath") ?: return@mapNotNull null
                FileDiffEntry(
                    path = path,
                    changeType = obj.str("changeType") ?: obj.str("kind") ?: obj.str("action") ?: "modify",
                    addedLines = obj.int("addedLines") ?: obj.int("additions"),
                    removedLines = obj.int("removedLines") ?: obj.int("deletions"),
                    diffPreview = obj.rawText("diffPreview") ?: obj.rawText("diff") ?: obj.rawText("patch").orEmpty(),
                    oldPath = obj.str("oldPath") ?: obj.str("previousPath"),
                )
            }
        } else {
            val singleDiff = meta.rawText("diff") ?: meta.rawText("patch")
            val primaryPath = tool.filePaths.firstOrNull() ?: meta.str("path") ?: meta.str("filePath")
            if (singleDiff != null && primaryPath != null) {
                val (added, removed) = countUnifiedDiffLines(singleDiff)
                listOf(
                    FileDiffEntry(
                        path = primaryPath,
                        changeType = meta.str("changeType") ?: "modify",
                        addedLines = meta.int("addedLines") ?: added,
                        removedLines = meta.int("removedLines") ?: removed,
                        diffPreview = singleDiff,
                        oldPath = meta.str("oldPath") ?: meta.str("previousPath"),
                    )
                )
            } else {
                emptyList()
            }
        }
        if (entries.isEmpty()) return null
        return StructuredBlock.FileDiff(
            id = "tool_diff_${tool.id}",
            sequence = nextSeq(),
            timestampMs = updatedAtMs,
            status = state,
            entries = entries,
            summary = meta.str("summary") ?: tool.actionTitle.orEmpty(),
        )
    }

    private fun extractLegacySubagentBlock(
        messageId: String,
        updatedAtMs: Long,
        record: ToolRecord,
        tool: ToolCall,
        state: ExecutionState,
        meta: JsonObject,
        nextSeq: () -> Int,
    ): StructuredBlock.SubagentActivity? {
        val k = record.kind.trim().lowercase()
        val n = record.name.trim().lowercase()
        val isSubagent = k in setOf("subagent", "collab_agent_tool_call", "collab_agent", "agent", "task") ||
            n in setOf("subagent", "collab_agent_tool_call", "invoke_subagent", "task", "agent")
        val childId = meta.str("childConversationId") ?: meta.str("subagentId") ?: meta.str("sessionId")
        val role = meta.str("role") ?: meta.str("subagentRole") ?: meta.str("agentType").orEmpty()
        if (!isSubagent && childId == null) return null
        val prompt = meta.str("taskPrompt") ?: meta.str("prompt") ?: meta.str("description") ?: tool.command
        if (childId == null && role.isBlank() && prompt.isBlank()) return null
        val childActivity = meta["childActivity"] as? JsonObject
        val baseSummary = meta.str("resultSummary") ?: tool.output.take(280)
        val childSummary = childActivity?.let { ca ->
            val toolCount = ca.int("toolCount") ?: 0
            val lastTool = ca.str("lastToolName")
            val snippet = ca.str("lastTextSnippet")
            buildList {
                if (toolCount > 0) {
                    if (lastTool != null) add("$toolCount 次子工具 · 最近: $lastTool")
                    else add("$toolCount 次子工具")
                }
                if (snippet != null) add(snippet)
            }.joinToString(" · ")
        }.orEmpty()
        val effectiveSummary = if (childSummary.isNotBlank() && (baseSummary.isBlank() || state == ExecutionState.RUNNING)) {
            childSummary
        } else {
            baseSummary
        }
        val effectiveTimestampMs = maxOf(updatedAtMs, childActivity?.long("latestTimestampMs") ?: 0L)
        return StructuredBlock.SubagentActivity(
            id = "$messageId:subagent:${tool.id}",
            sequence = nextSeq(),
            timestampMs = effectiveTimestampMs,
            status = state,
            childConversationId = childId,
            role = role.ifBlank { tool.actionTitle ?: tool.name },
            agentType = meta.str("agentType") ?: meta.str("provider").orEmpty(),
            taskPrompt = prompt,
            resultSummary = effectiveSummary,
            durationMs = tool.durationMs ?: meta.long("durationMs"),
        )
    }

    private fun extractLegacyPlanBlock(
        messageId: String,
        updatedAtMs: Long,
        record: ToolRecord,
        state: ExecutionState,
        meta: JsonObject,
        nextSeq: () -> Int,
    ): StructuredBlock.PlanProgress? {
        val k = record.kind.trim().lowercase()
        val n = record.name.trim().lowercase()
        val isPlan = k in setOf("plan", "update_plan", "todo_write", "plan_update") ||
            n in setOf("plan", "update_plan", "update_steps", "todowrite", "todo_write")
        val rawSteps = (meta["steps"] as? JsonArray) ?: (meta["entries"] as? JsonArray) ?: return null
        if (!isPlan && rawSteps.isEmpty()) return null
        val steps = rawSteps.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val text = obj.str("text") ?: obj.str("content") ?: obj.str("title") ?: return@mapNotNull null
            PlanStepItem(
                text = text,
                status = obj.str("status") ?: "pending",
            )
        }
        if (steps.isEmpty()) return null
        return StructuredBlock.PlanProgress(
            id = "$messageId:plan:${record.id}",
            sequence = nextSeq(),
            timestampMs = updatedAtMs,
            status = state,
            title = meta.str("title") ?: meta.str("explanation") ?: "Plan",
            steps = steps,
            markdownSummary = meta.str("markdown") ?: meta.str("explanation").orEmpty(),
        )
    }

    private fun countUnifiedDiffLines(diff: String): Pair<Int, Int> {
        var added = 0
        var removed = 0
        diff.lineSequence().forEach { line ->
            when {
                line.startsWith("+") && !line.startsWith("+++") -> added++
                line.startsWith("-") && !line.startsWith("---") -> removed++
            }
        }
        return added to removed
    }

    private fun JsonObject.rawText(key: String): String? = jsonStr(key)

    private fun JsonObject.str(key: String): String? = jsonStr(key)?.trim()?.takeIf { it.isNotEmpty() }
}
