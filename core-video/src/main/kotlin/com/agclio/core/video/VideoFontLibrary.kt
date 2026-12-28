package com.agclio.core.video

import android.content.Context
import android.graphics.Typeface
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Metadata for a user-imported local font stored inside app-private storage (`files/video_fonts/`).
 */
@Serializable
data class ImportedFont(
    val fontId: String,
    val displayName: String,
    val fileName: String,
    val filePath: String,
    val sizeBytes: Long = 0L,
    val importedAtMs: Long = 0L,
)

/**
 * Local-first custom font registry for Agclio Video Studio.
 *
 * Copies user-selected `.ttf` / `.otf` / `.ttc` files from Android SAF into app-private storage
 * so permissions never expire across restarts, validates font headers and [Typeface.createFromFile]
 * before committing, and caches decoded [Typeface] instances for both Compose preview and Media3
 * single-pass GPU export.
 */
object VideoFontLibrary {

    private const val DIR_NAME = "video_fonts"
    private const val INDEX_FILE = "index.json"
    private const val MAX_FONT_BYTES = 48L * 1024L * 1024L

    private val SUPPORTED_EXTENSIONS = setOf("ttf", "otf", "ttc")

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    private val typefaceCache = ConcurrentHashMap<String, Typeface>()
    private val indexLock = Any()

    fun fontsDir(context: Context): File = File(context.filesDir, DIR_NAME).apply { mkdirs() }

    fun listFonts(context: Context): List<ImportedFont> = synchronized(indexLock) {
        val raw = readIndexLocked(context)
        val valid = raw.filter { File(it.filePath).isFile }
        if (valid.size != raw.size) {
            writeIndexLocked(context, valid)
        }
        valid.sortedByDescending { it.importedAtMs }
    }

    fun resolveTypeface(context: Context, fontId: String?): Typeface? {
        val id = fontId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        typefaceCache[id]?.let { return it }
        val entry = synchronized(indexLock) {
            readIndexLocked(context).firstOrNull { it.fontId == id }
        } ?: return null
        val file = File(entry.filePath)
        if (!file.isFile) return null
        return runCatching {
            Typeface.createFromFile(file)?.also { typefaceCache[id] = it }
        }.getOrNull()
    }

    fun importFont(context: Context, uri: Uri): Result<ImportedFont> = runCatching {
        val dir = fontsDir(context)
        val rawName = queryDisplayName(context, uri) ?: "custom_font.ttf"
        val ext = rawName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        require(ext in SUPPORTED_EXTENSIONS) {
            "仅支持导入 .ttf、.otf 或 .ttc 格式字体文件"
        }

        val tmpFile = File(dir, "import_${System.nanoTime()}.$ext")
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var totalBytes = 0L
            val header = ByteArray(4)
            var headerRead = 0

            val input = context.contentResolver.openInputStream(uri)
                ?: throw IllegalStateException("无法读取所选字体文件")
            input.use { stream ->
                tmpFile.outputStream().use { out ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = stream.read(buf)
                        if (n <= 0) break
                        totalBytes += n
                        if (totalBytes > MAX_FONT_BYTES) {
                            throw IllegalArgumentException("字体文件超过 48 MB 上限")
                        }
                        if (headerRead < 4) {
                            val take = minOf(4 - headerRead, n)
                            System.arraycopy(buf, 0, header, headerRead, take)
                            headerRead += take
                        }
                        digest.update(buf, 0, n)
                        out.write(buf, 0, n)
                    }
                }
            }

            require(totalBytes >= 12L && isValidFontMagic(header, headerRead)) {
                "文件不是有效的 TrueType / OpenType 字体"
            }

            val loaded = runCatching { Typeface.createFromFile(tmpFile) }.getOrNull()
                ?: throw IllegalArgumentException("系统无法解析该字体文件")

            val shaHex = digest.digest().joinToString("") { "%02x".format(it) }
            val fontId = "font_${shaHex.take(12)}"
            val targetFile = File(dir, "$fontId.$ext")
            if (targetFile.exists()) {
                tmpFile.delete()
            } else if (!tmpFile.renameTo(targetFile)) {
                tmpFile.copyTo(targetFile, overwrite = true)
                tmpFile.delete()
            }

            typefaceCache[fontId] = loaded
            val displayName = cleanDisplayName(rawName)
            val entry = ImportedFont(
                fontId = fontId,
                displayName = displayName,
                fileName = rawName,
                filePath = targetFile.absolutePath,
                sizeBytes = targetFile.length(),
                importedAtMs = System.currentTimeMillis(),
            )

            synchronized(indexLock) {
                val existing = readIndexLocked(context).filterNot { it.fontId == fontId }
                writeIndexLocked(context, listOf(entry) + existing)
            }
            entry
        } catch (t: Throwable) {
            tmpFile.delete()
            throw t
        }
    }

    fun deleteFont(context: Context, fontId: String): List<ImportedFont> = synchronized(indexLock) {
        typefaceCache.remove(fontId)
        val current = readIndexLocked(context)
        val target = current.firstOrNull { it.fontId == fontId }
        if (target != null) {
            runCatching { File(target.filePath).delete() }
        }
        val remaining = current.filterNot { it.fontId == fontId }
        writeIndexLocked(context, remaining)
        remaining.sortedByDescending { it.importedAtMs }
    }

    internal fun isValidFontMagic(header: ByteArray, length: Int): Boolean {
        if (length < 4) return false
        val b0 = header[0].toInt() and 0xFF
        val b1 = header[1].toInt() and 0xFF
        val b2 = header[2].toInt() and 0xFF
        val b3 = header[3].toInt() and 0xFF
        val isTtf = b0 == 0x00 && b1 == 0x01 && b2 == 0x00 && b3 == 0x00
        val tag = String(byteArrayOf(header[0], header[1], header[2], header[3]), Charsets.US_ASCII)
        return isTtf || tag == "OTTO" || tag == "true" || tag == "ttcf"
    }

    internal fun cleanDisplayName(fileName: String): String {
        val stem = fileName.substringBeforeLast('.').trim()
        val cleaned = stem.replace('_', ' ').replace(Regex("\\s+"), " ").trim()
        return cleaned.ifEmpty { "自定义字体" }
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? {
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val name = cursor.getString(0)?.trim()
                        if (!name.isNullOrEmpty()) return name
                    }
                }
        }
        return uri.lastPathSegment?.substringAfterLast('/')?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun readIndexLocked(context: Context): List<ImportedFont> {
        val file = File(fontsDir(context), INDEX_FILE)
        if (!file.isFile) return emptyList()
        return runCatching {
            json.decodeFromString<List<ImportedFont>>(file.readText(Charsets.UTF_8))
        }.getOrDefault(emptyList())
    }

    private fun writeIndexLocked(context: Context, fonts: List<ImportedFont>) {
        val dir = fontsDir(context)
        val tmp = File(dir, "$INDEX_FILE.tmp")
        val target = File(dir, INDEX_FILE)
        tmp.writeText(json.encodeToString(fonts), Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
    }
}
