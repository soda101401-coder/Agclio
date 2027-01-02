package com.agclio.data.local

import java.io.File
import java.io.IOException

/** A denied phone link can be retried with the user's own selection; never send it to Linux. */
class ChatDocumentRequired internal constructor(val displayName: String, internal val phonePath: String?) :
    IOException("无法直接读取该文件，请在系统文件选择器中重新选择。") {
    constructor(displayName: String) : this(displayName, null)
}

/** Private application storage is not itself a share root. Accept only leaf documents in user-facing stores. */
internal fun isChatDirectFile(file: File, files: File, cache: File): Boolean {
    val path = file.toPath()
    if (!path.isAbsolute || path != path.normalize()) return false
    val relative = sequenceOf(files to listOf("chat_attachments/blobs"),
        cache to listOf("attachment-preview", "claude-attachments", "explorer_open", "bridge-media", "web-preview"))
    for ((dir, roots) in relative) {
        val base = dir.canonicalFile.toPath()
        val alias = listOf(dir.absoluteFile.toPath(), base).firstOrNull { path.startsWith(it) } ?: continue
        val child = alias.relativize(path)
        if (roots.none { child.startsWith(it) }) return false
        val expected = base.resolve(child).toFile()
        return expected.canonicalFile == expected && expected.isFile && expected.canRead()
    }
    return false
}

internal fun chatPhoneFile(file: File, storage: File = File("/storage"), sdcard: File = File("/sdcard")): String? {
    val path = file.toPath()
    val root = listOf(storage, sdcard).firstOrNull { path.startsWith(it.toPath()) } ?: return null
    val expected = root.canonicalFile.toPath().resolve(root.toPath().relativize(path)).toFile()
    if (path != path.normalize() || expected.canonicalFile != expected) throw ChatDocumentRequired(file.name)
    if (!expected.canRead() || (!expected.isFile && !expected.isDirectory))
        throw ChatDocumentRequired(file.name, expected.path)
    return expected.path
}

/** Resolve the same authorized primary-storage mount used by the local Linux CLI. */
internal fun chatPrimaryStorageFile(path: String, mapping: PrimaryStorageMapping?): String {
    val file = mapping?.hostPath(path) ?: throw ChatDocumentRequired(File(path).name)
    if (!file.canRead() || (!file.isFile && !file.isDirectory))
        throw ChatDocumentRequired(file.name, file.path)
    return file.path
}
