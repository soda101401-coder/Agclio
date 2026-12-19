package ai.antigem.data.agent

import android.app.LocaleManager
import android.content.Context
import android.os.Build
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.StructuredBlock
import java.util.Locale
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

private val unsafeTranscriptId = Regex("[^A-Za-z0-9_-]")

internal fun safeTranscriptId(raw: String): String = raw.replace(unsafeTranscriptId, "_")

internal fun renderTodoChecklist(input: JsonObject): String =
    (input["todos"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.joinToString("\n") { todo ->
        val mark = when ((todo["status"] as? JsonPrimitive)?.contentOrNull) {
            "completed" -> "☑"
            "in_progress" -> "◐"
            else -> "☐"
        }
        "$mark ${(todo["content"] as? JsonPrimitive)?.contentOrNull.orEmpty()}"
    }

/** Effective app display language used to align auto-generated conversation titles with Settings. */
internal enum class AppTitleLanguage {
    ZH_HANS,
    EN,
}

internal fun resolveAppTitleLanguage(context: Context? = null): AppTitleLanguage {
    val appTag = if (context != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        runCatching {
            context.getSystemService(LocaleManager::class.java)
                ?.applicationLocales
                ?.takeIf { !it.isEmpty }
                ?.get(0)
                ?.language
        }.getOrNull()
    } else null
    val effectiveLang = appTag
        ?: context?.resources?.configuration?.locales?.takeIf { !it.isEmpty }?.get(0)?.language
        ?: Locale.getDefault().language
    return if (effectiveLang.equals("zh", ignoreCase = true)) AppTitleLanguage.ZH_HANS else AppTitleLanguage.EN
}

internal fun containsCjk(text: String): Boolean = text.any { ch ->
    val code = ch.code
    code in 0x4E00..0x9FFF || code in 0x3400..0x4DBF
}

internal fun titleMatchesAppLanguage(title: String, language: AppTitleLanguage): Boolean {
    val trimmed = title.trim()
    if (trimmed.isBlank()) return false
    return when (language) {
        AppTitleLanguage.ZH_HANS -> containsCjk(trimmed)
        AppTitleLanguage.EN -> !containsCjk(trimmed)
    }
}

internal fun fallbackFirstMessageTitle(raw: String, maxChars: Int = 24): String? {
    val cleaned = ai.antigem.data.remote.PromptExpansion.cleanTitle(raw)
        .replace(Regex("""```[\s\S]*?```"""), " ")
        .replace("`", "")
        .lineSequence()
        .map { it.trim() }
        .firstOrNull { it.isNotBlank() }
        ?.replace(Regex("""\s+"""), " ")
        ?.trim()
        ?.takeIf { it.isNotBlank() }
        ?: return null
    return if (cleaned.length > maxChars) cleaned.take(maxChars).trimEnd() + "…" else cleaned
}

/** Visible first-message text and file names for an agent's own title-generation request. */
internal fun titleSubject(raw: String, language: AppTitleLanguage = AppTitleLanguage.EN): String {
    val typed = ai.antigem.data.remote.PromptExpansion.cleanTitle(raw).trim()
    val files = ai.antigem.data.files.AttachedFiles.parse(raw).map { it.path.substringAfterLast('/') }
    val filesPrefix = if (language == AppTitleLanguage.ZH_HANS) "附件：" else "Attached files: "
    return listOfNotNull(
        typed.takeIf { it.isNotBlank() },
        files.takeIf { it.isNotEmpty() }?.let { filesPrefix + it.joinToString(", ") }
    ).joinToString("\n")
}

internal fun buildCodexTitlePrompt(subject: String, language: AppTitleLanguage, maxBytes: Int = 960): String {
    val prefix = when (language) {
        AppTitleLanguage.ZH_HANS ->
            "请用简体中文为下面这段对话生成一个简短的单行标题（不超过16个汉字）。" +
                "仅保留必要的代码、文件名或专有名词，不要加引号、Markdown 或句尾标点，不要回答请求。\n\n用户消息：\n"
        AppTitleLanguage.EN ->
            "Generate a concise, single-line English task title of at most 36 characters and under five words where possible. " +
                "Start with an imperative verb. Capitalize only the first word unless proper nouns, acronyms, " +
                "or code terms require otherwise. Preserve ticket references exactly. Write in English. " +
                "Do not use quotes, markdown, or trailing punctuation. Do not answer the request.\n\nUser prompt:\n"
    }
    val room = (maxBytes - prefix.toByteArray().size).coerceAtLeast(0)
    val sb = StringBuilder()
    var used = 0
    for (ch in subject.trim()) {
        val n = ch.toString().toByteArray().size
        if (used + n > room) break
        sb.append(ch)
        used += n
    }
    return prefix + sb
}

internal fun buildOpenCodeTitlePrompt(
    subject: String,
    language: AppTitleLanguage,
    existingTitle: String? = null,
): String = when (language) {
    AppTitleLanguage.ZH_HANS -> buildString {
        append("请用简体中文为这个历史会话起一个简短标题（6到16个汉字，仅输出标题本身，单行，不要加引号或句尾标点，不要回答请求）。\n\n首条消息：\n")
        append(subject)
        existingTitle?.trim()?.takeIf { it.isNotBlank() }?.let {
            append("\n\n参考英文标题：")
            append(it)
        }
    }
    AppTitleLanguage.EN -> buildString {
        append("Name this conversation in English for a list of past chats: reply with a concise English title of three to five words and ")
        append("nothing else (one line, no quotes, no trailing period). Name the subject; do not answer the request.\n\nFirst message:\n")
        append(subject)
        existingTitle?.trim()?.takeIf { it.isNotBlank() }?.let {
            append("\n\nExisting title: ")
            append(it)
        }
    }
}

internal fun buildClaudeTitleDescription(
    typed: String,
    files: List<String>,
    language: AppTitleLanguage,
): String {
    val directive = when (language) {
        AppTitleLanguage.ZH_HANS -> "请用简体中文生成简短会话标题（不超过16个汉字）："
        AppTitleLanguage.EN -> "Generate a concise session title in English:"
    }
    val filesPrefix = if (language == AppTitleLanguage.ZH_HANS) "附件：" else "Attached files: "
    return listOfNotNull(
        directive,
        typed.takeIf { it.isNotBlank() },
        files.takeIf { it.isNotEmpty() }?.let { filesPrefix + it.joinToString(", ") }
    ).joinToString("\n")
}

internal fun transcriptAttachmentSuffix(names: List<String>): String =
    names.takeIf { it.isNotEmpty() }?.let { "\n\n📎 " + it.joinToString(", ") }.orEmpty()

/** The native event keeps its ID and turn ownership while sharing the same summary projection. */
internal fun transcriptCompactionMessage(
    conversationId: String, eventId: String, content: String, timestamp: Long,
    summary: String = content.ifBlank { "上下文已压缩" },
    status: ExecutionState = ExecutionState.SUCCESS, nativeTurnId: String? = null,
): ChatMessage = ChatMessage(
    id = eventId, conversationId = conversationId, role = MessageRole.SUMMARY,
    content = content, contextSummary = content, createdAt = timestamp,
    structuredBlocks = listOf(StructuredBlock.CompactionEvent(
        id = safeTranscriptId(eventId), sequence = 0, timestampMs = timestamp,
        status = status, nativeEventId = eventId, summary = summary,
    )),
    nativeTurnId = nativeTurnId, nativeEventId = eventId,
)
