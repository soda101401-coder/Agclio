package ai.antigem.ui.chat

import java.io.IOException
import java.net.URLDecoder

internal data class ChatSourceReference(val path: String, val line: Int? = null, val column: Int = 1)

private val SOURCE_LINE_FRAGMENT = Regex("""#L(\d+)(?:-L\d+)?$""", RegexOption.IGNORE_CASE)
private val SOURCE_LINE_SUFFIX = Regex(""":(\d+)(?::(\d+))?$""")
private val INVALID_ESCAPE = Regex("%(?![A-Fa-f0-9]{2})")

/** File paths use percent encoding, not HTML form encoding: a literal '+' stays a '+'. */
private fun decodePath(path: String): String =
    URLDecoder.decode(INVALID_ESCAPE.replace(path, "%25").replace("+", "%2B"), "UTF-8")

internal fun parseChatSourceReference(raw: String): ChatSourceReference {
    val value = if (raw.startsWith("file://", true)) raw.substring(7) else raw
    val match = SOURCE_LINE_FRAGMENT.find(value) ?: SOURCE_LINE_SUFFIX.find(value)
    val path = match?.let { value.substring(0, it.range.first) } ?: value
    val line = match?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it > 0 }
    val column = match?.groupValues?.getOrNull(2)?.toIntOrNull()?.coerceAtLeast(1) ?: 1
    return ChatSourceReference(decodePath(path), line, column)
}

internal fun chatBaseDirectory(raw: String?): String? =
    raw?.takeIf { it.isNotBlank() }?.let { if (it.startsWith("file://", true)) decodePath(it.substring(7)) else it }

internal fun resolveChatFileLink(path: String, workspaceUri: String?, home: String? = null): String {
    if (path.startsWith("/") || path.isBlank()) return path
    if (path == "~" && home != null) return home
    val homeRelative = home != null && path.startsWith("~/")
    val base = chatBaseDirectory(if (homeRelative) home else workspaceUri) ?: return path
    if (!base.startsWith("/")) throw IOException("无法确定文件目录，请提供完整路径。")
    val relative = if (homeRelative) path.removePrefix("~/") else path
    val parts = ArrayDeque(base.split('/').filter { it.isNotEmpty() })
    for (seg in relative.split('/')) {
        when (seg) {
            "", "." -> {}
            ".." -> if (parts.isNotEmpty()) parts.removeLast()
            else -> parts.addLast(seg)
        }
    }
    return "/" + parts.joinToString("/")
}

/** /workspace is a per-session bind, not the rootfs placeholder or the currently edited project. */
internal fun mapChatWorkspace(path: String, binding: String?): String {
    if (path != "/workspace" && !path.startsWith("/workspace/")) return path
    val root = chatBaseDirectory(binding)?.trimEnd('/')?.takeIf { it.startsWith("/") }
    if (root == null || ".." in path.split('/') || root == "/workspace" || root.startsWith("/workspace/")) {
        throw IOException("无法定位原工作区，请在这条会话中重新选择目录。")
    }
    return root + path.removePrefix("/workspace")
}

internal fun uniqueChatMatch(directory: String, query: String, paths: List<String>): String? {
    val root = directory.trimEnd('/') + "/"
    val suffix = "/" + query.trimEnd('/')
    val matches = paths.map { it.trimEnd('/') }.distinct().filter {
        it.startsWith(root) && ".." !in it.split('/') && it.endsWith(suffix, ignoreCase = true)
    }
    val best = matches.filter { it.endsWith(suffix) }.ifEmpty { matches }
    if (best.size > 1) throw IOException("工作区里有多个同名文件，请使用包含目录的完整路径。")
    return best.singleOrNull()
}

internal fun canOpenChatDocument(authority: String, packageName: String, owned: Boolean, hasReadGrant: Boolean): Boolean =
    authority.isNotBlank() && !owned && hasReadGrant &&
        !authority.substringAfterLast('@').equals("$packageName.fileprovider", ignoreCase = true)
