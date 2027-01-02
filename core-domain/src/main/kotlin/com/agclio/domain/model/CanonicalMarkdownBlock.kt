package com.agclio.domain.model

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonClassDiscriminator

/**
 * Cross-platform canonical Markdown block projected by Rust `session_runtime::markdown_blocks`.
 * Consumed directly by UI feeds without running client-side CommonMark/regex parsing.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
@JsonClassDiscriminator("kind")
sealed interface CanonicalMarkdownBlock {
    @Serializable
    @SerialName("paragraph")
    data class Paragraph(val text: String) : CanonicalMarkdownBlock

    @Serializable
    @SerialName("alert")
    data class Alert(
        val alertType: String,
        val title: String? = null,
        val text: String,
    ) : CanonicalMarkdownBlock

    @Serializable
    @SerialName("header")
    data class Header(val level: Int, val text: String) : CanonicalMarkdownBlock

    @Serializable
    @SerialName("bullet")
    data class Bullet(val indent: Int = 0, val text: String) : CanonicalMarkdownBlock

    @Serializable
    @SerialName("numbered")
    data class Numbered(
        val number: String,
        val text: String,
        val indent: Int = 0,
    ) : CanonicalMarkdownBlock

    @Serializable
    @SerialName("task")
    data class Task(
        val isChecked: Boolean,
        val text: String,
        val indent: Int = 0,
    ) : CanonicalMarkdownBlock

    @Serializable
    @SerialName("blockquote")
    data class Blockquote(val text: String) : CanonicalMarkdownBlock

    @Serializable
    @SerialName("code")
    data class Code(val language: String, val code: String) : CanonicalMarkdownBlock

    @Serializable
    @SerialName("copyCard")
    data class CopyCard(val title: String? = null, val text: String) : CanonicalMarkdownBlock

    @Serializable
    @SerialName("math")
    data class Math(val latex: String, val isDisplay: Boolean = true) : CanonicalMarkdownBlock

    @Serializable
    @SerialName("mermaid")
    data class Mermaid(val code: String) : CanonicalMarkdownBlock

    @Serializable
    @SerialName("a2Ui")
    data class A2Ui(val json: String, val complete: Boolean) : CanonicalMarkdownBlock

    @Serializable
    @SerialName("mcpCard")
    data class McpCard(val json: String, val complete: Boolean) : CanonicalMarkdownBlock

    @Serializable
    @SerialName("interactiveUi")
    data class InteractiveUi(
        val htmlCode: String,
        val title: String = "交互式应用",
        val complete: Boolean = true,
        val filePath: String? = null,
    ) : CanonicalMarkdownBlock

    @Serializable
    @SerialName("memoryChip")
    data class MemoryChip(val body: String, val complete: Boolean) : CanonicalMarkdownBlock

    @Serializable
    @SerialName("image")
    data class Image(val alt: String, val url: String) : CanonicalMarkdownBlock

    @Serializable
    @SerialName("video")
    data class Video(val alt: String, val url: String) : CanonicalMarkdownBlock

    @Serializable
    @SerialName("audio")
    data class Audio(val alt: String, val url: String) : CanonicalMarkdownBlock

    @Serializable
    @SerialName("youTubeVideo")
    data class YouTubeVideo(
        val videoId: String,
        val originalUrl: String,
        val title: String? = null,
        val customThumbnailUrl: String? = null,
    ) : CanonicalMarkdownBlock

    @Serializable
    @SerialName("details")
    data class Details(
        val summary: String,
        val body: String,
        val defaultOpen: Boolean = false,
    ) : CanonicalMarkdownBlock

    @Serializable
    @SerialName("table")
    data class Table(
        val headers: List<String>,
        val rows: List<List<String>>,
        val alignments: List<String>,
    ) : CanonicalMarkdownBlock

    @Serializable
    @SerialName("horizontalRule")
    data object HorizontalRule : CanonicalMarkdownBlock
}

/**
 * Incremental Block Diff patch attached to streaming `SessionEventEnvelope`s.
 * Keeps `keepPrefix` immutable leading blocks and replaces only the mutable tail.
 */
@Serializable
data class MarkdownBlockPatch(
    val messageId: String,
    val blockIndex: Int,
    val keepPrefix: Int,
    val tail: List<CanonicalMarkdownBlock> = emptyList(),
    val additionalPatches: List<MarkdownBlockPatch> = emptyList(),
)
