package com.agclio.data.backup.remote

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/** Remote object names are data, never local paths. Preserve legitimate names exactly. */
object RemoteBackupFiles {
    fun isBasename(name: String): Boolean = name.isNotBlank() &&
        name != "." && name != ".." && name.none { it == '/' || it == '\\' || it.isISOControl() }

    fun requireBasename(name: String): String {
        require(isBasename(name)) { "无效远端备份文件名" }
        return name
    }

    fun expectsEncryption(name: String): Boolean = name.endsWith(".agclbk", ignoreCase = true)

    /** Choose a free local sibling. Publishing below must still refuse an existing target. */
    fun restoreTarget(directory: File, remoteName: String): File {
        requireBasename(remoteName)
        val decoded = if (expectsEncryption(remoteName)) remoteName.dropLast(".agclbk".length) else remoteName
        val name = decoded.takeIf(::isBasename) ?: "restored.bin"
        val root = directory.canonicalFile
        check(root.isDirectory || root.mkdirs()) { "无法创建备份下载目录" }
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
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
