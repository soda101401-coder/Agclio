package ai.antigem.data.agent.agy

import kotlinx.serialization.json.*

/** Patches a single JSON/JSONC member, retaining unrelated source bytes.
 * Rejects ambiguous duplicate keys and does not silently delete comments inside
 * a replaced value. No native discovery or permission semantics are inferred.
 */
internal object AgyConfigPatch {
    private data class Member(val key: String, val start: Int, val value: Node, val comma: Int?)
    private data class Node(val start: Int, val end: Int, val members: List<Member>? = null)

    private class Scanner(val source: String) {
        var at = 0
        val comments = mutableListOf<IntRange>()
        fun trivia() {
            while (at < source.length) {
                when {
                    source[at].isWhitespace() -> at++
                    source.startsWith("//", at) -> {
                        val start = at
                        while (at < source.length && source[at] != '\n') at++
                        comments += start until at
                    }
                    source.startsWith("/*", at) -> {
                        val start = at
                        val end = source.indexOf("*/", at + 2)
                        require(end >= 0)
                        at = end + 2
                        comments += start until at
                    }
                    else -> return
                }
            }
        }
        fun take(c: Char): Boolean {
            trivia()
            if (source.getOrNull(at) != c) return false
            at++
            return true
        }
        fun string(): String {
            trivia()
            val start = at
            require(source.getOrNull(at++) == '"')
            while (at < source.length) {
                when (source[at++]) {
                    '\\' -> { require(at < source.length); at++ }
                    '"' -> return Json.parseToJsonElement(source.substring(start, at)).jsonPrimitive.content
                }
            }
            error("Unterminated string")
        }
        fun node(depth: Int = 0): Node {
            require(depth <= 64) { "配置嵌套过深。" }
            trivia()
            val start = at
            if (take('{')) {
                val members = mutableListOf<Member>()
                if (!take('}')) {
                    while (true) {
                        trivia()
                        val keyStart = at
                        val key = string()
                        require(members.none { it.key == key }) { "配置存在重复键，请在原生编辑器处理。" }
                        require(take(':'))
                        val value = node(depth + 1)
                        trivia()
                        val comma = at.takeIf { take(',') }
                        members += Member(key, keyStart, value, comma)
                        if (take('}')) break
                        require(comma != null)
                    }
                }
                return Node(start, at, members)
            }
            if (take('[')) {
                if (!take(']')) while (true) {
                    node(depth + 1)
                    if (take(']')) break
                    require(take(','))
                    if (take(']')) break
                }
            } else if (source.getOrNull(at) == '"') string()
            else {
                while (at < source.length && !source[at].isWhitespace() &&
                    source[at] !in ",]}" && !source.startsWith("//", at) && !source.startsWith("/*", at)) at++
                require(at > start)
            }
            return Node(start, at)
        }
    }

    fun change(kind: AgyNativeConfigKind, source: String, path: List<String>, value: JsonElement?): String {
        require(path.isNotEmpty())
        validateNativeAgyConfig(kind, source)
        val scanner = Scanner(source)
        var node = scanner.node()
        scanner.trivia()
        require(scanner.at == source.length)
        for ((i, key) in path.withIndex()) {
            val members = requireNotNull(node.members) { "目标不是对象。" }
            val member = members.firstOrNull { it.key == key }
            if (i < path.lastIndex && member != null) {
                node = member.value
                continue
            }
            val next = if (i < path.lastIndex) {
                if (value == null) return source
                var nested: JsonElement = value
                for (name in path.drop(i + 1).asReversed()) nested = JsonObject(mapOf(name to nested))
                nested
            } else value
            val changed = if (member != null) {
                val start = if (next == null) member.start else member.value.start
                val end = member.value.end
                require(scanner.comments.none { it.first in start until end }) {
                    "目标内有注释，请使用原生编辑器保留注释后修改。"
                }
                if (next != null) source.replaceRange(start, end, next.toString())
                else {
                    // Remove the member and one delimiter, not adjacent comments.
                    val index = members.indexOf(member)
                    val comma = member.comma ?: members.getOrNull(index - 1)?.comma
                    if (comma == null) source.removeRange(start, end)
                    else if (comma >= end) source.removeRange(comma, comma + 1).removeRange(start, end)
                    else source.removeRange(start, end).removeRange(comma, comma + 1)
                }
            } else {
                if (next == null) return source
                val last = members.lastOrNull()
                val insertion = last?.value?.end ?: node.start + 1
                val field = JsonPrimitive(key).toString() + ": " + next.toString()
                // Insert before existing trailing comments/comma, leaving them intact.
                source.replaceRange(insertion, insertion, (if (last == null) "" else ",") + "\n  " + field)
            }
            validateNativeAgyConfig(kind, changed)
            return changed
        }
        error("Missing patch target")
    }
}
