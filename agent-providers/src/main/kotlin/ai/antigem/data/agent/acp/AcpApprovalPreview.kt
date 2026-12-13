package ai.antigem.data.agent.acp

import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.domain.model.ToolType
import kotlinx.serialization.json.*

internal data class AcpApprovalPreview(val title: String, val detail: String?)

private val sensitiveApproval = Regex(
    """(?i)authorization\s*[:=]|bearer\s+|(?:token|api[_-]?key|secret|password|passwd|cookie|private[_ -]?key)["']?\s*[:= ]|://[^\s/]*@|(?:^|\s)(?:-u|--user|--password)\s+|(?:^|\W)(?:sk-|gh[pousr]_|github_pat_)\w{8,}"""
)

internal fun acpApprovalPart(value: String): String = when {
    value.length > 8192 -> "（内容过长，未显示）"
    sensitiveApproval.containsMatchIn(value) -> "（敏感内容已隐藏）"
    else -> value
}

/** A reference-only request may borrow facts from the current active tool, never another turn/session. */
internal fun acpApprovalPreview(
    params: JsonObject, sessionId: String, conversationId: String, turn: ChatMessage?,
): AcpApprovalPreview {
    val call = params.obj("toolCall") ?: return AcpApprovalPreview("工具权限", null)
    val id = call.string("toolCallId")?.takeIf { it.isNotBlank() }
    val child = call.obj("_meta")?.get("opencode/child-session") != null ||
        params.obj("_meta")?.get("opencode/child-session") != null
    val sameTurn = turn?.takeIf {
        id != null && sessionId.isNotBlank() && params.string("sessionId") == sessionId &&
            it.conversationId == conversationId && it.isStreaming && it.role == MessageRole.ASSISTANT &&
            !child
    }
    val previous = sameTurn?.toolCalls?.singleOrNull { it.id == id }?.takeIf {
        it.interactionType == "acp" && (it.status == "RUNNING" || it.status == "QUEUED")
    }
    val locations = (call["locations"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.string("path") }
    // Explicit replacements (even empty) supersede the previous tool snapshot.
    val fallback = previous?.takeIf {
        val sameEdit = call.string("kind") == "edit" && it.toolType == ToolType.EDIT_FILE &&
            locations.isNotEmpty() && locations == it.filePaths
        ("kind" !in call || sameEdit) && "rawInput" !in call && "content" !in call &&
            ("locations" !in call || locations == it.filePaths)
    }
    val operation = when (call.string("kind")) {
        "execute" -> "执行命令"
        "read" -> "读取文件"
        "edit" -> "编辑文件"
        "delete" -> "删除文件"
        "move" -> "移动文件"
        "search" -> "搜索"
        "fetch" -> "访问网络"
        else -> null
    }
    val title = call.string("title")?.takeIf { it.isNotBlank() } ?: operation
        ?: fallback?.actionTitle ?: fallback?.name ?: "工具权限"
    val input = call.obj("rawInput") ?: fallback?.inputRaw?.takeIf { it.length <= 8192 }?.let {
        runCatching { Json.parseToJsonElement(it) as? JsonObject }.getOrNull()
    }
    val paths = (locations + fallback?.filePaths.orEmpty() +
        listOfNotNull(input?.string("path"), input?.string("file_path"), input?.string("filePath"), input?.string("Path")))
        .filter { it.isNotBlank() }.distinct()
    val detail = buildList<String> {
        if (child) add("来自子任务")
        if (operation != null && operation != title) add(operation)
        input?.string("cwd")?.let { add("工作目录：" + acpApprovalPart(it)) }
        input?.string("url")?.let {
            val url = it.substringBefore('?').substringBefore('#')
            add("访问：" + acpApprovalPart(url) + if (url != it) "（已隐藏参数）" else "")
        }
        (input?.string("command") ?: input?.string("CommandLine"))?.let { add("$ " + acpApprovalPart(it)) }
        if (input?.get("additionalPermissions") is JsonObject) add("还请求了额外权限")
        if ("rawInput" in call && input == null && call["rawInput"] != JsonNull) add("其他参数未显示")
        for (path in paths.take(8)) add("# " + acpApprovalPart(path))
        if (paths.size > 8) add("另有 " + (paths.size - 8) + " 个路径未显示")
        fun showDiff(path: String, diff: String) {
            if (path !in paths.take(8)) add("# " + acpApprovalPart(path))
            if (diff.isNotEmpty()) add(acpApprovalPart(diff).lineSequence().joinToString("\n") { line ->
                if (line.startsWith('+') || line.startsWith('-')) line.first() + " " + line.drop(1) else line
            })
        }
        val diffs = (call["content"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
            .filter { it.string("type") == "diff" }
        for (diff in diffs.take(4)) {
            val path = diff.string("path") ?: continue
            val old = diff.string("oldText")
            val new = diff.string("newText") ?: continue
            showDiff(path, if (old.orEmpty().length > 32768 || new.length > 32768) "（差异过长，未显示）"
                else acpDiffPreview(old, new))
        }
        val remembered = if (fallback != null) sameTurn.structuredBlocks.filterIsInstance<StructuredBlock.FileDiff>()
            .singleOrNull { it.nativeEventId == id }?.entries.orEmpty() else emptyList()
        for (entry in remembered.take(4)) showDiff(entry.path, entry.diffPreview)
        if (diffs.size > 4 || remembered.size > 4) add("还有其他文件差异未显示")
    }.joinToString("\n").ifBlank { null }
    val bounded = detail?.let { if (it.length > 12000) it.take(12000) + "\n（部分内容未显示）" else it }
    return AcpApprovalPreview(acpApprovalPart(title), bounded)
}
