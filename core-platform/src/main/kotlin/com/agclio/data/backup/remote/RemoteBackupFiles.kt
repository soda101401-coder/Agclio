package com.agclio.data.backup.remote

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.zip.GZIPInputStream

/** Remote object names are data, never local paths. Preserve legitimate names exactly. */
object RemoteBackupFiles {
    fun isBasename(name: String): Boolean = name.isNotBlank() &&
        name != "." && name != ".." && name.none { it == '/' || it == '\\' || it.isISOControl() }

    fun requireBasename(name: String): String {
        require(isBasename(name)) { "无效远端备份文件名" }
        return name
    }

    fun expectsEncryption(name: String): Boolean = name.endsWith(".agclbk", ignoreCase = true)

    private val namedUpload = Regex("^agclio-[0-9]{8}-[0-9]{6}-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}--(.+)$")
    private val legacyUpload = Regex("^agclio-[0-9]{8}-[0-9]{6}\\.tar\\.gz$")

    /** Retain the provider's real basename; a unique outer prefix prevents same-name backup overwrites. */
    fun encryptedUploadName(displayName: String?, source: File): String {
        val original = displayName?.takeIf(::isBasename) ?: "unnamed${detectedSuffix(source)}"
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        return requireBasename("agclio-$stamp-${UUID.randomUUID()}--$original.agclbk")
    }

    /** New objects show their original filename, while operations retain the full native object ID. */
    fun displayName(remoteName: String): String = encodedOriginalName(remoteName) ?: remoteName

    private fun encodedOriginalName(remoteName: String): String? = if (expectsEncryption(remoteName))
        namedUpload.matchEntire(remoteName.dropLast(".agclbk".length))?.groupValues?.get(1)?.takeIf(::isBasename)
    else null

    /**
     * New encrypted uploads encode their actual original name after the unique separator.
     * Legacy uploads used a fixed tar.gz label for any content; infer only those old names from
     * the decrypted bytes, never change the bytes or reinterpret a legitimate user-supplied name.
     */
    fun restoredName(remoteName: String, plaintext: File, encrypted: Boolean): String {
        requireBasename(remoteName)
        if (!encrypted) return remoteName
        val decoded = if (expectsEncryption(remoteName)) remoteName.dropLast(".agclbk".length) else remoteName
        encodedOriginalName(remoteName)?.let { return it }
        if (legacyUpload.matches(decoded)) return decoded.removeSuffix(".tar.gz") + detectedSuffix(plaintext)
        return decoded.takeIf(::isBasename) ?: "restored.bin"
    }

    private fun detectedSuffix(file: File): String {
        val prefix = file.inputStream().buffered().use { it.readNBytes(512) }
        if (prefix.size >= 4 && prefix[0] == 0x50.toByte() && prefix[1] == 0x4b.toByte() &&
            (prefix[2].toInt() to prefix[3].toInt()) in setOf(3 to 4, 5 to 6, 7 to 8)) return ".zip"
        if (prefix.size >= 3 && prefix[0] == 0x1f.toByte() && prefix[1] == 0x8b.toByte() && prefix[2] == 8.toByte()) {
            return try {
                val header = file.inputStream().buffered().use { input ->
                    GZIPInputStream(input).use { it.readNBytes(512) }
                }
                if (header.size == 512 && header.copyOfRange(257, 262).contentEquals("ustar".toByteArray(Charsets.US_ASCII)))
                    ".tar.gz" else ".gz"
            } catch (_: IOException) {
                ".bin"
            }
        }
        return ".bin"
    }

    /** Choose a free local sibling. Publishing below must still refuse an existing target. */
    fun restoreTarget(directory: File, remoteName: String): File {
        requireBasename(remoteName)
        val decoded = if (expectsEncryption(remoteName)) remoteName.dropLast(".agclbk".length) else remoteName
        val name = decoded.takeIf(::isBasename) ?: "restored.bin"
        return restoreTargetForPlainName(directory, name)
    }

    /** The name has already been decoded; never strip another legitimate .agclbk suffix. */
    fun restoreTargetForPlainName(directory: File, name: String): File {
        requireBasename(name)
        val root = directory.canonicalFile
        check(root.isDirectory || root.mkdirs()) { "无法创建备份下载目录" }
        val dot = if (name.endsWith(".tar.gz", ignoreCase = true) && name.length > ".tar.gz".length)
            name.length - ".tar.gz".length else name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        val stem = name.take(dot)
        val suffix = name.drop(dot)
        var attempt = 0
        while (true) {
            val candidate = File(root, if (attempt == 0) name else "$stem ($attempt)$suffix")
            if (!Files.exists(candidate.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                check(candidate.canonicalFile.parentFile == root) { "备份文件路径超出下载目录" }
                return candidate
            }
            attempt++
        }
    }

    /** Decrypt/copy to a private scratch file first, then publish to a free local sibling. */
    fun publishNewFile(target: File, write: (File) -> Unit): File {
        val parent = checkNotNull(target.parentFile).canonicalFile
        check(parent.isDirectory || parent.mkdirs()) { "无法创建备份下载目录" }
        check(target.canonicalFile.parentFile == parent) { "备份文件路径超出下载目录" }
        val staged = File.createTempFile(".backup-", ".part", parent)
        try {
            write(staged)
            // No REPLACE_EXISTING: an existing local file must never be overwritten.
            Files.move(staged.toPath(), target.toPath())
            return target
        } finally {
            staged.delete()
        }
    }
}
