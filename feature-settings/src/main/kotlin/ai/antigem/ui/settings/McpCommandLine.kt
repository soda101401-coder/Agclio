package ai.antigem.ui.settings

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

// Editor syntax groups arguments with quotes; it does not run a shell or interpret backslashes.
internal fun formatMcpCommand(args: List<String>): String = args.joinToString(" ") { arg ->
    if (arg.isEmpty() || arg.any { it.isWhitespace() || it == '\'' || it == '"' }) {
        "'" + arg.replace("'", "'\"'\"'") + "'"
    } else arg
}

internal fun splitMcpCommand(text: String): List<String> {
    val out = mutableListOf<String>()
    val cur = StringBuilder()
    var quote: Char? = null
    var started = false
    for (c in text.trim()) {
        when {
            quote != null && c == quote -> quote = null
            quote == null && (c == '"' || c == '\'') -> { quote = c; started = true }
            quote == null && c.isWhitespace() -> if (started) { out.add(cur.toString()); cur.setLength(0); started = false }
            else -> { cur.append(c); started = true }
        }
    }
    if (started) out.add(cur.toString())
    return out
}

// An empty field clears its map; malformed nonblank lines must not silently do the same.
internal fun parseMcpFieldLines(text: String, separator: Char): Map<String, String>? =
    text.lineSequence().filter { it.isNotBlank() }.associate { line ->
        val split = line.indexOf(separator)
        if (split <= 0) return null
        val name = line.substring(0, split).trim()
        if (name.isEmpty()) return null
        name to line.substring(split + 1).trim()
    }

internal fun formatMcpFieldLines(map: Map<String, String>, separator: String = ": "): String =
    map.entries.joinToString("\n") { "${it.key}$separator${it.value}" }

internal fun jsonObjectStringMap(obj: JsonObject?, key: String): Map<String, String> =
    (obj?.get(key) as? JsonObject)?.entries?.mapNotNull { (k, v) ->
        (v as? JsonPrimitive)?.contentOrNull?.let { k to it }
    }?.toMap().orEmpty()
