package com.agclio.ui.components

enum class TableAlignment { LEFT, CENTER, RIGHT }

enum class AlertType { NOTE, TIP, IMPORTANT, WARNING, CAUTION }

@androidx.compose.runtime.Immutable
sealed class MarkdownBlock {
    @androidx.compose.runtime.Immutable
    data class Paragraph(val text: String) : MarkdownBlock()
    @androidx.compose.runtime.Immutable
    data class Alert(val type: AlertType, val title: String? = null, val text: String) : MarkdownBlock()
    @androidx.compose.runtime.Immutable
    data class AgentThought(val thought: String, val durationMs: Long? = null, val isStreaming: Boolean = false) : MarkdownBlock()
    @androidx.compose.runtime.Immutable
    data class AgentTool(val toolCall: com.agclio.domain.model.ToolCall) : MarkdownBlock()
    @androidx.compose.runtime.Immutable
    data class AgentError(
        val title: String = "错误",
        val userMessage: String = "",
        val shortError: String = "",
        val fullError: String = "",
        val errorCode: Int? = null,
        val errorId: String = "",
        val rawJson: String = "",
        /** A fix the card offers as a button ("opencode_providers": reconnect in Settings → OpenCode → Providers). */
        val action: String? = null
    ) : MarkdownBlock()
    @androidx.compose.runtime.Immutable
    data class Header(val level: Int, val text: String) : MarkdownBlock()
    @androidx.compose.runtime.Immutable
    data class Bullet(val indent: Int, val text: String) : MarkdownBlock()
    @androidx.compose.runtime.Immutable
    data class Numbered(val number: String, val text: String, val indent: Int = 0) : MarkdownBlock()
    @androidx.compose.runtime.Immutable
    data class Task(val isChecked: Boolean, val text: String, val indent: Int = 0) : MarkdownBlock()
    @androidx.compose.runtime.Immutable
    data class Blockquote(val text: String) : MarkdownBlock()
    @androidx.compose.runtime.Immutable
    data class Code(val language: String, val code: String) : MarkdownBlock()
    /** GPT-style copyable prose card (e.g. ```copy Title or ```draft) rendered in body typography with 1-tap copy. */
    @androidx.compose.runtime.Immutable
    data class CopyCard(val title: String? = null, val text: String) : MarkdownBlock()
    @androidx.compose.runtime.Immutable
    data class Math(val latex: String, val isDisplay: Boolean = true) : MarkdownBlock()
    @androidx.compose.runtime.Immutable
    data class Mermaid(val code: String) : MarkdownBlock()
    @androidx.compose.runtime.Immutable
    data class A2Ui(val json: String, val complete: Boolean) : MarkdownBlock()
    @androidx.compose.runtime.Immutable
    data class McpCard(val json: String, val complete: Boolean) : MarkdownBlock()
    @androidx.compose.runtime.Immutable
    data class InteractiveUi(val htmlCode: String, val title: String = "交互式应用", val complete: Boolean = true, val filePath: String? = null) : MarkdownBlock()
    /** An ```agclio-memory block (Agent memory): shown as a chip; [complete] once its closing fence arrived. */
    @androidx.compose.runtime.Immutable
    data class MemoryChip(val body: String, val complete: Boolean) : MarkdownBlock()
    @androidx.compose.runtime.Immutable
    data class Image(val alt: String, val url: String) : MarkdownBlock()

    @androidx.compose.runtime.Immutable
    data class Video(val alt: String, val url: String) : MarkdownBlock()
    @androidx.compose.runtime.Immutable
    data class Audio(val alt: String, val url: String) : MarkdownBlock()
    @androidx.compose.runtime.Immutable
    data class YouTubeVideo(
        val videoId: String,
        val originalUrl: String,
        val title: String? = null,
        val customThumbnailUrl: String? = null
    ) : MarkdownBlock()
    @androidx.compose.runtime.Immutable
    data class Details(val summary: String, val body: String, val defaultOpen: Boolean = false) : MarkdownBlock()
    @androidx.compose.runtime.Immutable
    data class Table(val headers: List<String>, val rows: List<List<String>>, val alignments: List<TableAlignment>) : MarkdownBlock()
    @androidx.compose.runtime.Immutable
    object HorizontalRule : MarkdownBlock()
}

internal object MarkdownBlockCache {
    private data class Key(val content: String, val parseMode: String)
    private val cache = android.util.LruCache<Key, List<MarkdownBlock>>(128)

    fun get(content: String, parseMode: String = "default"): List<MarkdownBlock>? =
        cache.get(Key(content, parseMode))

    fun put(content: String, parseMode: String = "default", blocks: List<MarkdownBlock>) {
        cache.put(Key(content, parseMode), blocks)
    }

    fun getOrParse(
        content: String,
        toolCalls: List<com.agclio.domain.model.ToolCall> = emptyList(),
        parseMode: String = "default"
    ): List<MarkdownBlock> {
        val base = cache.get(Key(content, parseMode)) ?: parseMarkdownBlocks(content, toolCalls).also {
            cache.put(Key(content, parseMode), it)
        }
        if (toolCalls.isEmpty()) return base
        val toolsById = toolCalls.associateBy { it.id }
        val patched = ArrayList<MarkdownBlock>(base.size + toolCalls.size)
        val seenIds = HashSet<String>(toolCalls.size)
        for (block in base) {
            if (block is MarkdownBlock.AgentTool) {
                seenIds.add(block.toolCall.id)
                val latest = toolsById[block.toolCall.id]
                patched.add(if (latest != null) MarkdownBlock.AgentTool(latest) else block)
            } else {
                patched.add(block)
            }
        }
        for (tc in toolCalls) {
            if (tc.id !in seenIds) {
                patched.add(MarkdownBlock.AgentTool(tc))
            }
        }
        return patched
    }
}

fun com.agclio.domain.model.CanonicalMarkdownBlock.toUiMarkdownBlock(): MarkdownBlock = when (this) {
    is com.agclio.domain.model.CanonicalMarkdownBlock.Paragraph -> MarkdownBlock.Paragraph(text)
    is com.agclio.domain.model.CanonicalMarkdownBlock.Alert -> MarkdownBlock.Alert(
        type = when (alertType.uppercase()) {
            "TIP" -> AlertType.TIP
            "IMPORTANT" -> AlertType.IMPORTANT
            "WARNING" -> AlertType.WARNING
            "CAUTION" -> AlertType.CAUTION
            else -> AlertType.NOTE
        },
        title = title,
        text = text,
    )
    is com.agclio.domain.model.CanonicalMarkdownBlock.Header -> MarkdownBlock.Header(level, text)
    is com.agclio.domain.model.CanonicalMarkdownBlock.Bullet -> MarkdownBlock.Bullet(indent, text)
    is com.agclio.domain.model.CanonicalMarkdownBlock.Numbered -> MarkdownBlock.Numbered(number, text, indent)
    is com.agclio.domain.model.CanonicalMarkdownBlock.Task -> MarkdownBlock.Task(isChecked, text, indent)
    is com.agclio.domain.model.CanonicalMarkdownBlock.Blockquote -> MarkdownBlock.Blockquote(text)
    is com.agclio.domain.model.CanonicalMarkdownBlock.Code -> MarkdownBlock.Code(language, code)
    is com.agclio.domain.model.CanonicalMarkdownBlock.CopyCard -> MarkdownBlock.CopyCard(title, text)
    is com.agclio.domain.model.CanonicalMarkdownBlock.Math -> MarkdownBlock.Math(latex, isDisplay)
    is com.agclio.domain.model.CanonicalMarkdownBlock.Mermaid -> MarkdownBlock.Mermaid(code)
    is com.agclio.domain.model.CanonicalMarkdownBlock.A2Ui -> MarkdownBlock.A2Ui(json, complete)
    is com.agclio.domain.model.CanonicalMarkdownBlock.McpCard -> MarkdownBlock.McpCard(json, complete)
    is com.agclio.domain.model.CanonicalMarkdownBlock.InteractiveUi -> MarkdownBlock.InteractiveUi(htmlCode, title, complete, filePath)
    is com.agclio.domain.model.CanonicalMarkdownBlock.MemoryChip -> MarkdownBlock.MemoryChip(body, complete)
    is com.agclio.domain.model.CanonicalMarkdownBlock.Image -> MarkdownBlock.Image(alt, url)
    is com.agclio.domain.model.CanonicalMarkdownBlock.Video -> MarkdownBlock.Video(alt, url)
    is com.agclio.domain.model.CanonicalMarkdownBlock.Audio -> MarkdownBlock.Audio(alt, url)
    is com.agclio.domain.model.CanonicalMarkdownBlock.YouTubeVideo -> MarkdownBlock.YouTubeVideo(videoId, originalUrl, title, customThumbnailUrl)
    is com.agclio.domain.model.CanonicalMarkdownBlock.Details -> MarkdownBlock.Details(summary, body, defaultOpen)
    is com.agclio.domain.model.CanonicalMarkdownBlock.Table -> MarkdownBlock.Table(
        headers = headers,
        rows = rows,
        alignments = alignments.map { align ->
            when (align.uppercase()) {
                "CENTER" -> TableAlignment.CENTER
                "RIGHT" -> TableAlignment.RIGHT
                else -> TableAlignment.LEFT
            }
        },
    )
    is com.agclio.domain.model.CanonicalMarkdownBlock.HorizontalRule -> MarkdownBlock.HorizontalRule
}
