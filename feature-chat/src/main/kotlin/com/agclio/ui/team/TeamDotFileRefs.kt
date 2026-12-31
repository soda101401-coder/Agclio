package com.agclio.ui.team

import com.agclio.data.files.FileKind
import com.agclio.data.files.FileKinds
import com.agclio.data.local.RustPublicServices
import com.agclio.ui.chat.parseChatSourceReference
import com.agclio.ui.chat.resolveChatFileLink
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

@Immutable
internal data class TeamDotOutputFile(
    val path: String,
    val name: String,
    val sizeBytes: Long = -1L,
    val extension: String = FileKinds.extOf(name),
    val kind: FileKind = FileKinds.of(name),
    val mimeType: String = FileKinds.mimeOf(name),
) {
    val isImage: Boolean get() = kind == FileKind.IMAGE
    val isVideo: Boolean get() = kind == FileKind.VIDEO
    val isAudio: Boolean get() = kind == FileKind.AUDIO
}

private val DOT_MD_LINK_REGEX = Regex("""!?\[[^\]\n]*]\(([^)\s]+)\)""")
private val DOT_BACKTICK_REGEX = Regex("""`([^`\n]{2,512})`""")
private val DOT_ABS_PATH_REGEX = Regex(
    """(?<![:\w/])(/(?:[A-Za-z0-9._-]+/)*[A-Za-z0-9._-]+\.[A-Za-z0-9]{1,12})(?::\d+(?::\d+)?)?(?=$|[\s,.;:!?)\]"'）】，。；：])"""
)
private val DOT_SHELL_OP_REGEX = Regex("""(\s[|&;<>]|\$\(|^\s*-)""")
private val DOT_SKIP_SCHEMES = listOf("http://", "https://", "mailto:", "conversation://", "data:", "tel:")
private val DOT_PSEUDO_FS_PREFIXES = listOf("/dev/", "/proc/", "/sys/")
private const val DOT_MAX_OUTPUT_FILES = 6
private const val DOT_OUTPUT_FILES_CACHE_SIZE = 64
private val dotOutputFilesCacheLock = Any()
private val dotOutputFilesCache = object : LinkedHashMap<Pair<String?, String>, List<TeamDotOutputFile>>(32, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<String?, String>, List<TeamDotOutputFile>>?): Boolean =
        size > DOT_OUTPUT_FILES_CACHE_SIZE
}

internal suspend fun resolveDotOutputFiles(
    text: String,
    homePath: String?,
): List<TeamDotOutputFile> = withContext(Dispatchers.IO) {
    if (text.isBlank()) return@withContext emptyList()
    val cacheKey = homePath to text
    synchronized(dotOutputFilesCacheLock) {
        dotOutputFilesCache[cacheKey]?.let { return@withContext it }
    }
    val rawCandidates = LinkedHashSet<String>()

    DOT_MD_LINK_REGEX.findAll(text).forEach { match ->
        val raw = match.groupValues[1].trim()
        if (isCandidateFileToken(raw)) rawCandidates.add(raw)
    }
    DOT_BACKTICK_REGEX.findAll(text).forEach { match ->
        val raw = match.groupValues[1].trim()
        if (isCandidateFileToken(raw) && !DOT_SHELL_OP_REGEX.containsMatchIn(raw)) {
            rawCandidates.add(raw)
        }
    }
    DOT_ABS_PATH_REGEX.findAll(text).forEach { match ->
        val raw = match.groupValues[1].trim()
        if (isCandidateFileToken(raw)) rawCandidates.add(raw)
    }

    if (rawCandidates.isEmpty()) {
        synchronized(dotOutputFilesCacheLock) {
            dotOutputFilesCache[cacheKey] = emptyList()
        }
        return@withContext emptyList()
    }

    val resolved = ArrayList<TeamDotOutputFile>(minOf(rawCandidates.size, DOT_MAX_OUTPUT_FILES))
    val seen = HashSet<String>()

    for (raw in rawCandidates) {
        if (resolved.size >= DOT_MAX_OUTPUT_FILES) break
        val normalized = normalizeCandidatePath(raw, homePath) ?: continue
        if (!seen.add(normalized)) continue
        val readable = resolveReadableFile(normalized) ?: continue
        val name = readable.name.ifBlank { normalized.substringAfterLast('/') }
        if (name.isBlank()) continue
        resolved.add(
            TeamDotOutputFile(
                path = normalized,
                name = name,
                sizeBytes = readable.length(),
            )
        )
    }
    synchronized(dotOutputFilesCacheLock) {
        dotOutputFilesCache[cacheKey] = resolved
    }
    resolved
}

private fun isCandidateFileToken(raw: String): Boolean {
    if (raw.length < 3 || raw.startsWith("#")) return false
    val lower = raw.lowercase(Locale.ROOT)
    if (DOT_SKIP_SCHEMES.any { lower.startsWith(it) }) return false
    return raw.startsWith("file://", ignoreCase = true) ||
        raw.startsWith("/") ||
        raw.startsWith("~/") ||
        raw.startsWith("./")
}

private fun normalizeCandidatePath(raw: String, homePath: String?): String? {
    val trimmed = raw
        .removePrefix("file://")
        .trim()
        .trimEnd('.', ',', ';', ')', ']', '。', '，')
    if (trimmed.isBlank() || trimmed == "/") return null
    val parsed = parseChatSourceReference(trimmed).path
    if (parsed.isBlank() || parsed == "/" || parsed.contains("/../") || parsed.endsWith("/..")) return null
    val expanded = resolveChatFileLink(parsed, workspaceUri = null, home = homePath)
    if (!expanded.startsWith("/") || expanded.length < 3) return null
    if (DOT_PSEUDO_FS_PREFIXES.any { expanded.startsWith(it) }) return null
    val fileName = expanded.substringAfterLast('/')
    if (fileName.isBlank() || fileName == "." || fileName == "..") return null
    return expanded
}

private fun resolveReadableFile(path: String): File? {
    val direct = File(path)
    if (direct.isFile && direct.canRead()) return direct
    val shared = runCatching { RustPublicServices.sharedReadableFile(path) }.getOrNull()
    if (shared != null && shared.isFile && shared.canRead()) return shared
    return null
}

internal fun formatDotFileSize(bytes: Long): String {
    if (bytes < 0L) return ""
    return when {
        bytes < 1024L -> "${bytes} B"
        bytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        bytes < 1024L * 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
        else -> String.format(Locale.US, "%.1f GB", bytes / (1024.0 * 1024.0 * 1024.0))
    }
}
