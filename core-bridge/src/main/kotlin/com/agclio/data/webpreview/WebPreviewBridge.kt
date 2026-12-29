package com.agclio.data.webpreview

import org.json.JSONArray

/** Compatibility session plus stateless developer preview text formatting. */
object WebPreviewBridge : WebPreviewSession() {
    const val MAX_TABS = WebPreviewSession.MAX_TABS
    const val MAX_BATCH_STEPS = WebPreviewSession.MAX_BATCH_STEPS

    private val ANSI_ESCAPE = Regex("""\u001B\[[0-9;?]*[A-Za-z]""")
    private val DEV_URL_REGEX = Regex(
        """https?://(?:localhost|127\.0\.0\.1|0\.0\.0\.0|\[::1\]):(\d{2,5})(?:/[^\s"'<>)\]]*)?""",
        RegexOption.IGNORE_CASE
    )
    fun formatPickedListForChat(items: List<PickedElementInfo>): String {
        if (items.isEmpty()) return ""
        return buildString {
            val url = items.firstOrNull { it.url.isNotBlank() }?.url.orEmpty()
            if (items.size == 1) {
                appendLine("Web Preview selected element:")
            } else {
                appendLine("Web Preview selected elements (${items.size}):")
            }
            if (url.isNotBlank()) appendLine("- URL: $url")
            items.forEachIndexed { idx, item ->
                val prefix = if (items.size > 1) "#${idx + 1} " else ""
                val intentTag = item.intent?.let { " [$it]" }.orEmpty()
                appendLine("- ${prefix}Selector: `${item.selector}` (`<${item.tag}>`)$intentTag")
                item.sourceHeadline()?.let { src ->
                    val fw = item.framework?.let { " [$it]" }.orEmpty()
                    appendLine("  - Source$fw: $src")
                }
                if (item.note.isNotBlank()) appendLine("  - Note: \"${item.note}\"")
                if (item.text.isNotBlank()) appendLine("  - Text: \"${item.text}\"")
                if (item.rectSummary.isNotBlank()) appendLine("  - Box: ${item.rectSummary}")
                if (item.stylesSummary.isNotBlank()) appendLine("  - Styles: ${item.stylesSummary}")
            }
        }.trimEnd()
    }

    fun extractDevUrls(transcript: String): List<String> {
        if (transcript.isBlank()) return emptyList()
        val clean = ANSI_ESCAPE.replace(transcript, "")
        val seen = LinkedHashSet<String>()
        DEV_URL_REGEX.findAll(clean).forEach { m ->
            val raw = m.value.trimEnd('.', ',', ';', ')')
            val port = m.groupValues[1].toIntOrNull() ?: return@forEach
            if (port in 1024..65535) {
                val normalized = raw
                    .replace("://0.0.0.0:", "://localhost:", ignoreCase = true)
                    .replace("://[::1]:", "://localhost:", ignoreCase = true)
                seen.add(normalized)
            }
        }
        return seen.toList()
    }

    fun formatConsoleForChat(logs: JSONArray, url: String): String = buildString {
        appendLine("Web Preview console errors ($url):")
        for (i in 0 until logs.length()) {
            val item = logs.optJSONObject(i) ?: continue
            appendLine("- [${item.optString("level", "log")}] ${item.optString("text")}")
        }
    }.trimEnd()
}
