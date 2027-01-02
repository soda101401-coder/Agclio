package com.agclio.ui.chat

import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.ExecutionState
import com.agclio.domain.model.StructuredBlock
import com.agclio.domain.model.ToolSemanticCategory
import com.agclio.domain.model.ToolType
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

internal data class AutoLivePreviewMatch(
    val htmlFilePath: String,
    val title: String,
    val triggerFilePath: String
)

private val explicitInteractiveFenceRegex = Regex(
    "(?m)^\\s*```\\s*(interactive_ui|interactive_app|html_app|canvas_app|live_preview|html_preview|widget|ui|mini_app)\\b",
    RegexOption.IGNORE_CASE
)

private val htmlExtensions = setOf("html", "htm")
private val companionWebExtensions = setOf("css", "js", "mjs", "jsx", "ts", "tsx", "svg")
private val failedLegacyStatuses = setOf("FAILED", "ERROR", "REJECTED", "DECLINED", "CANCELED", "CANCELLED")

/**
 * Automatically matches a local HTML entry file modified during an assistant turn
 * (via [StructuredBlock.FileDiff], [StructuredBlock.ArtifactDelivery], file-edit
 * [StructuredBlock.ToolExecution], or legacy [ChatMessage.toolCalls]) so the chat
 * timeline can attach a zero-token live-reloading preview card without requiring the
 * agent to emit a `live_preview` code block.
 *
 * Performs local filesystem checks and should be invoked off the main thread.
 */
internal fun resolveAutoLivePreview(
    rawPaths: List<String>,
    workspaceUri: String?
): AutoLivePreviewMatch? {
    if (rawPaths.isEmpty()) return null

    val workspaceRoot = workspaceUri
        ?.removePrefix("file://")
        ?.trim()
        ?.trimEnd('/')
        ?.takeIf { it.isNotBlank() }
        ?.let(::File)
        ?.takeIf { it.isDirectory }
        ?.canonicalOrAbsolute()

    // Deduplicate while keeping the latest occurrence at the end, then scan newest-first.
    val resolvedCandidates = LinkedHashMap<String, File>()
    for (raw in rawPaths) {
        val file = resolveCandidateFile(raw, workspaceRoot) ?: continue
        resolvedCandidates.remove(file.absolutePath)
        resolvedCandidates[file.absolutePath] = file
    }
    if (resolvedCandidates.isEmpty()) return null

    val newestFirst = resolvedCandidates.values.toList().asReversed()

    // Priority 1: Directly edited/created HTML file in this turn.
    for (file in newestFirst) {
        if (file.extension.lowercase() in htmlExtensions && file.isFile && file.canRead()) {
            return AutoLivePreviewMatch(
                htmlFilePath = file.absolutePath,
                title = previewDisplayTitle(file),
                triggerFilePath = file.absolutePath
            )
        }
    }

    // Priority 2: Companion web asset (.css / .js / .svg / etc.) -> nearest index.html or unique .html.
    for (file in newestFirst) {
        if (file.extension.lowercase() in companionWebExtensions && file.isFile) {
            val entry = findNearestHtmlEntry(file.parentFile, workspaceRoot)
            if (entry != null) {
                return AutoLivePreviewMatch(
                    htmlFilePath = entry.absolutePath,
                    title = previewDisplayTitle(entry),
                    triggerFilePath = file.absolutePath
                )
            }
        }
    }

    return null
}

internal fun hasExplicitInteractivePreviewFence(message: ChatMessage): Boolean {
    if (explicitInteractiveFenceRegex.containsMatchIn(message.content)) return true
    for (block in message.structuredBlocks) {
        if (block is StructuredBlock.Text && explicitInteractiveFenceRegex.containsMatchIn(block.markdown)) {
            return true
        }
    }
    return false
}

internal fun extractModifiedPaths(message: ChatMessage): List<String> {
    val paths = mutableListOf<String>()
    val nativeChanges = message.nativeToolFileChanges
    if (nativeChanges != null) {
        for (change in nativeChanges) {
            if (change.status.uppercase() in failedLegacyStatuses) continue
            when (ExecutionState.fromLegacyStatus(change.status)) {
                ExecutionState.FAILED, ExecutionState.REJECTED, ExecutionState.CANCELED, ExecutionState.TERMINATED -> continue
                else -> Unit
            }
            for (entry in change.entries) {
                if (!entry.changeType.equals("delete", ignoreCase = true) && entry.path.isNotBlank()) paths.add(entry.path)
            }
        }
    }
    for (block in message.structuredBlocks) {
        when (block) {
            is StructuredBlock.FileDiff -> {
                if (nativeChanges != null) continue
                if (block.status == ExecutionState.FAILED ||
                    block.status == ExecutionState.REJECTED ||
                    block.status == ExecutionState.CANCELED
                ) continue
                for (entry in block.entries) {
                    if (entry.changeType.equals("delete", ignoreCase = true)) continue
                    if (entry.path.isNotBlank()) paths.add(entry.path)
                }
            }
            is StructuredBlock.ArtifactDelivery -> {
                // Receipt-backed deliveries use the scoped file card; this matcher probes local paths.
                if (block.requiresWorkspaceVerification || block.nativeAttachment != null) continue
                if (block.status == ExecutionState.FAILED ||
                    block.status == ExecutionState.REJECTED ||
                    block.status == ExecutionState.CANCELED
                ) continue
                if (block.uri.isNotBlank()) paths.add(block.uri)
            }
            is StructuredBlock.ToolExecution -> {
                if (nativeChanges != null) continue
                val isFileEdit = block.category == ToolSemanticCategory.EDIT_FILE ||
                    block.toolCall.toolType == ToolType.EDIT_FILE
                if (!isFileEdit) continue
                if (block.status == ExecutionState.FAILED ||
                    block.status == ExecutionState.REJECTED ||
                    block.status == ExecutionState.CANCELED
                ) continue
                val reported = block.toolCall.filePaths.filter { it.isNotBlank() }
                if (reported.isNotEmpty()) {
                    paths.addAll(reported)
                } else {
                    val target = block.targetObject?.trim().orEmpty()
                    if (target.isNotEmpty() && (target.contains('/') || target.contains('.'))) {
                        paths.add(target)
                    }
                }
            }
            else -> Unit
        }
    }
    if (nativeChanges != null) return paths
    for (toolCall in message.toolCalls) {
        if (toolCall.toolType != ToolType.EDIT_FILE) continue
        if (toolCall.status.uppercase() in failedLegacyStatuses) continue
        for (path in toolCall.filePaths) {
            if (path.isNotBlank()) paths.add(path)
        }
    }
    return paths
}

private fun resolveCandidateFile(rawPath: String, workspaceRoot: File?): File? {
    val trimmed = rawPath.trim()
    if (trimmed.isEmpty()) return null
    val lower = trimmed.lowercase()
    if (lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("content://")) {
        return null
    }
    val cleaned = trimmed.removePrefix("file://").trim()
    if (cleaned.isEmpty()) return null
    val file = if (cleaned.startsWith("/")) {
        File(cleaned)
    } else if (workspaceRoot != null) {
        File(workspaceRoot, cleaned)
    } else {
        return null
    }
    return file.canonicalOrAbsolute()
}

private fun findNearestHtmlEntry(startDir: File?, workspaceRoot: File?): File? {
    var dir = startDir?.canonicalOrAbsolute() ?: return null
    val stopAt = workspaceRoot?.canonicalOrAbsolute()
    val withinWorkspace = stopAt != null && isSameOrDescendant(dir, stopAt)
    var depth = 0
    while (depth <= 1 && dir.isDirectory) {
        val indexHtml = File(dir, "index.html")
        if (indexHtml.isFile && indexHtml.canRead()) return indexHtml.canonicalOrAbsolute()
        val indexHtm = File(dir, "index.htm")
        if (indexHtm.isFile && indexHtm.canRead()) return indexHtm.canonicalOrAbsolute()

        val htmlFiles = dir.listFiles { child ->
            child.isFile && child.canRead() && child.extension.lowercase() in htmlExtensions
        }?.toList().orEmpty()
        if (htmlFiles.size == 1) {
            return htmlFiles.first().canonicalOrAbsolute()
        }

        if (withinWorkspace && dir.absolutePath == stopAt?.absolutePath) break
        val parent = dir.parentFile?.canonicalOrAbsolute() ?: break
        if (parent.absolutePath == dir.absolutePath) break
        if (withinWorkspace && !isSameOrDescendant(parent, stopAt!!)) break
        dir = parent
        depth++
    }
    return null
}

private fun previewDisplayTitle(file: File): String {
    val name = file.name.ifBlank { "index.html" }
    val parentName = file.parentFile?.name?.takeIf { it.isNotBlank() }
    return if (name.equals("index.html", ignoreCase = true) || name.equals("index.htm", ignoreCase = true)) {
        if (parentName != null) "$parentName/$name" else name
    } else {
        name
    }
}

private fun isSameOrDescendant(dir: File, ancestor: File): Boolean {
    val dirPath = dir.absolutePath.trimEnd('/')
    val ancPath = ancestor.absolutePath.trimEnd('/')
    return dirPath == ancPath || dirPath.startsWith("$ancPath/")
}

private fun File.canonicalOrAbsolute(): File =
    runCatching { canonicalFile }.getOrElse { absoluteFile }


/** A resolved null is distinct from deciding whether to swap an existing footer for a preview. */
internal data class FooterPreview(val match: AutoLivePreviewMatch?)

private val noPreview = FooterPreview(null)

@Composable
internal fun rememberFooterPreview(footer: ChatFeedItem.AssistantFooter, workspaceUri: String?): FooterPreview? {
    val paths = footer.previewPaths
    if (paths.isEmpty()) return noPreview
    val message = footer.message
    val prepare = com.agclio.ui.components.LocalChatPreviewWindow.current?.value?.prepare ?: true
    return key(message.conversationId, message.id, workspaceUri, paths) {
        var resolved by remember { mutableStateOf<FooterPreview?>(null) }
        LaunchedEffect(prepare) {
            if (prepare && resolved == null) {
                resolved = FooterPreview(withContext(Dispatchers.IO) { resolveAutoLivePreview(paths, workspaceUri) })
            }
        }
        resolved
    }
}

internal fun modifiedPreviewPaths(message: ChatMessage): List<String> {
    if (message.structuredBlocks.isEmpty() && message.toolCalls.isEmpty() && message.nativeToolFileChanges.isNullOrEmpty()) return emptyList()
    val paths = extractModifiedPaths(message)
    val hasWebEdit = paths.any { raw ->
        val extension = raw.trim().substringAfterLast('.', "").lowercase()
        extension in htmlExtensions || extension in companionWebExtensions
    }
    // Preserve the original edit order for canonical paths, including symlinks.
    return if (hasWebEdit && !hasExplicitInteractivePreviewFence(message)) paths else emptyList()
}
