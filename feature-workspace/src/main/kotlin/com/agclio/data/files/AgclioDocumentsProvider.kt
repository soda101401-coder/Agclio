package com.agclio.data.files

import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Point
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileNotFoundException
import java.nio.file.Files
import java.util.Locale

/**
 * Exposes Agclio's shared projects directory (`filesDir/home/projects`) to Android's
 * Storage Access Framework (Files app and external editors) while keeping POSIX symlink
 * support on app-private ext4 storage and hiding all internal runtime/credential directories.
 */
class AgclioDocumentsProvider : DocumentsProvider() {

    override fun onCreate(): Boolean = true

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val ctx = requireProviderContext()
        val rootDir = exposedProjectsRoot(ctx)
        val result = MatrixCursor(projection ?: DEFAULT_ROOT_PROJECTION)
        result.newRow().apply {
            add(Root.COLUMN_ROOT_ID, ROOT_ID)
            add(Root.COLUMN_DOCUMENT_ID, ROOT_DOC_ID)
            add(Root.COLUMN_TITLE, "Agclio Projects")
            add(Root.COLUMN_SUMMARY, "Workspace projects")
            add(
                Root.COLUMN_FLAGS,
                Root.FLAG_SUPPORTS_CREATE or Root.FLAG_SUPPORTS_SEARCH or Root.FLAG_SUPPORTS_IS_CHILD
            )
            add(Root.COLUMN_AVAILABLE_BYTES, rootDir.freeSpace)
            add(Root.COLUMN_ICON, ctx.applicationInfo.icon)
        }
        return result
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        val ctx = requireProviderContext()
        val file = resolveDocumentFile(ctx, documentId)
        val result = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION)
        includeFile(result, ctx, file, documentId)
        return result
    }

    override fun queryChildDocuments(
        parentDocumentId: String,
        projection: Array<out String>?,
        sortOrder: String?
    ): Cursor {
        val ctx = requireProviderContext()
        val parent = resolveDocumentFile(ctx, parentDocumentId)
        if (!parent.isDirectory) {
            throw FileNotFoundException("Not a directory: $parentDocumentId")
        }
        val rootCanonical = exposedProjectsRoot(ctx).canonicalFile
        val result = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION)
        val children = parent.listFiles().orEmpty().sortedWith(
            compareBy<File> { !it.isDirectory }.thenBy { it.name.lowercase(Locale.ROOT) }
        )
        for (child in children) {
            if (!isWithinAllowedRoot(child, rootCanonical)) continue
            includeFile(result, ctx, child, docIdForFile(rootCanonical, child))
        }
        return result
    }

    override fun openDocument(
        documentId: String,
        mode: String,
        signal: CancellationSignal?
    ): ParcelFileDescriptor {
        val ctx = requireProviderContext()
        val file = resolveDocumentFile(ctx, documentId)
        if (file.isDirectory) {
            throw FileNotFoundException("Cannot open directory as file: $documentId")
        }
        val accessMode = ParcelFileDescriptor.parseMode(mode)
        return ParcelFileDescriptor.open(file, accessMode)
    }

    override fun createDocument(
        parentDocumentId: String,
        mimeType: String,
        displayName: String
    ): String {
        val ctx = requireProviderContext()
        val parent = resolveDocumentFile(ctx, parentDocumentId)
        if (!parent.isDirectory) {
            throw FileNotFoundException("Parent is not a directory: $parentDocumentId")
        }
        val cleanName = sanitizeDisplayName(displayName)
        val rootCanonical = exposedProjectsRoot(ctx).canonicalFile
        val target = allocateUniqueChild(parent, cleanName)
        if (!isWithinAllowedRoot(target, rootCanonical)) {
            throw SecurityException("Target escapes workspace root")
        }
        val created = if (Document.MIME_TYPE_DIR == mimeType) {
            target.mkdir()
        } else {
            target.createNewFile()
        }
        if (!created) {
            throw FileNotFoundException("Failed to create document: ${target.name}")
        }
        notifyParentChanged(ctx, parentDocumentId)
        return docIdForFile(rootCanonical, target)
    }

    override fun deleteDocument(documentId: String) {
        val ctx = requireProviderContext()
        val file = resolveDocumentFile(ctx, documentId)
        val rootCanonical = exposedProjectsRoot(ctx).canonicalFile
        if (file.canonicalFile == rootCanonical) {
            throw SecurityException("Cannot delete workspace root")
        }
        val parentDocId = file.parentFile?.let { docIdForFile(rootCanonical, it) }
        val deleted = if (file.isDirectory && !Files.isSymbolicLink(file.toPath())) {
            file.deleteRecursively()
        } else {
            file.delete()
        }
        if (!deleted) {
            throw FileNotFoundException("Failed to delete document: $documentId")
        }
        if (parentDocId != null) {
            notifyParentChanged(ctx, parentDocId)
        }
    }

    override fun renameDocument(documentId: String, displayName: String): String {
        val ctx = requireProviderContext()
        val file = resolveDocumentFile(ctx, documentId)
        val rootCanonical = exposedProjectsRoot(ctx).canonicalFile
        if (file.canonicalFile == rootCanonical) {
            throw SecurityException("Cannot rename workspace root")
        }
        val parent = file.parentFile ?: throw FileNotFoundException("Missing parent for $documentId")
        val cleanName = sanitizeDisplayName(displayName)
        val target = File(parent, cleanName)
        if (!isWithinAllowedRoot(target, rootCanonical)) {
            throw SecurityException("Rename target escapes workspace root")
        }
        if (target.exists() || Files.isSymbolicLink(target.toPath())) {
            throw FileNotFoundException("Target already exists: $cleanName")
        }
        if (!file.renameTo(target)) {
            throw FileNotFoundException("Failed to rename document to $cleanName")
        }
        notifyParentChanged(ctx, docIdForFile(rootCanonical, parent))
        return docIdForFile(rootCanonical, target)
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean {
        val ctx = requireProviderContext()
        val parent = runCatching { resolveDocumentFile(ctx, parentDocumentId).canonicalPath }.getOrNull()
            ?: return false
        val child = runCatching { resolveDocumentFile(ctx, documentId).canonicalPath }.getOrNull()
            ?: return false
        return child == parent || child.startsWith("$parent/")
    }

    override fun querySearchDocuments(
        rootId: String,
        query: String,
        projection: Array<out String>?
    ): Cursor {
        val ctx = requireProviderContext()
        val result = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION)
        if (rootId != ROOT_ID || query.isBlank()) return result
        val rootCanonical = exposedProjectsRoot(ctx).canonicalFile
        val needle = query.lowercase(Locale.ROOT)
        val visited = HashSet<String>()
        val queue = ArrayDeque<File>()
        queue.add(rootCanonical)
        var matched = 0

        while (queue.isNotEmpty() && matched < MAX_SEARCH_RESULTS) {
            val current = queue.removeFirst()
            val canonical = runCatching { current.canonicalPath }.getOrNull() ?: continue
            if (!visited.add(canonical)) continue
            if (!isPathWithinRoot(canonical, rootCanonical.path)) continue
            val children = current.listFiles() ?: continue
            for (child in children) {
                if (matched >= MAX_SEARCH_RESULTS) break
                if (!isWithinAllowedRoot(child, rootCanonical)) continue
                if (child.name.lowercase(Locale.ROOT).contains(needle)) {
                    includeFile(result, ctx, child, docIdForFile(rootCanonical, child))
                    matched++
                }
                if (child.isDirectory) {
                    queue.addLast(child)
                }
            }
        }
        return result
    }

    override fun openDocumentThumbnail(
        documentId: String,
        sizeHint: Point,
        signal: CancellationSignal?
    ): android.content.res.AssetFileDescriptor {
        val ctx = requireProviderContext()
        val file = resolveDocumentFile(ctx, documentId)
        val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        return android.content.res.AssetFileDescriptor(pfd, 0, android.content.res.AssetFileDescriptor.UNKNOWN_LENGTH)
    }

    private fun includeFile(cursor: MatrixCursor, ctx: Context, file: File, docId: String) {
        val rootCanonical = exposedProjectsRoot(ctx).canonicalFile
        val isRoot = runCatching { file.canonicalFile == rootCanonical }.getOrDefault(false)
        val mime = mimeTypeFor(file)
        var flags = 0
        if (file.isDirectory) {
            if (file.canWrite()) flags = flags or Document.FLAG_DIR_SUPPORTS_CREATE
        } else {
            if (file.canWrite()) flags = flags or Document.FLAG_SUPPORTS_WRITE
            if (mime.startsWith("image/")) flags = flags or Document.FLAG_SUPPORTS_THUMBNAIL
        }
        if (!isRoot && file.parentFile?.canWrite() == true) {
            flags = flags or Document.FLAG_SUPPORTS_DELETE or Document.FLAG_SUPPORTS_RENAME
        }

        cursor.newRow().apply {
            add(Document.COLUMN_DOCUMENT_ID, docId)
            add(Document.COLUMN_DISPLAY_NAME, if (isRoot) "Projects" else file.name)
            add(Document.COLUMN_SIZE, if (file.isDirectory) 0L else file.length())
            add(Document.COLUMN_MIME_TYPE, mime)
            add(Document.COLUMN_LAST_MODIFIED, file.lastModified())
            add(Document.COLUMN_FLAGS, flags)
        }
    }

    private fun requireProviderContext(): Context =
        context ?: throw IllegalStateException("AgclioDocumentsProvider context unavailable")

    private fun exposedProjectsRoot(ctx: Context): File {
        val root = File(ctx.filesDir.canonicalFile, EXPOSED_RELATIVE_PATH)
        if (!root.exists()) {
            root.mkdirs()
        }
        return root.canonicalFile
    }

    private fun resolveDocumentFile(ctx: Context, documentId: String): File {
        val rootCanonical = exposedProjectsRoot(ctx)
        if (documentId == ROOT_DOC_ID) return rootCanonical
        if (!documentId.startsWith(DOC_PREFIX)) {
            throw FileNotFoundException("Invalid document ID: $documentId")
        }
        val rel = documentId.removePrefix(DOC_PREFIX)
        if (rel.isEmpty() || rel.contains('\u0000')) {
            throw FileNotFoundException("Invalid relative path")
        }
        val candidate = File(rootCanonical, rel)
        if (!candidate.exists() && !Files.isSymbolicLink(candidate.toPath())) {
            throw FileNotFoundException("Document does not exist: $documentId")
        }
        if (!isWithinAllowedRoot(candidate, rootCanonical)) {
            throw SecurityException("Document escapes exposed workspace root")
        }
        return candidate
    }

    private fun docIdForFile(rootCanonical: File, file: File): String {
        val parent = file.parentFile
        val normalized = if (parent != null && Files.isSymbolicLink(file.toPath())) {
            File(parent.canonicalFile, file.name)
        } else {
            file.canonicalFile
        }
        if (normalized == rootCanonical) return ROOT_DOC_ID
        val rel = normalized.relativeTo(rootCanonical).invariantSeparatorsPath
        return "$DOC_PREFIX$rel"
    }

    private fun isWithinAllowedRoot(file: File, rootCanonical: File): Boolean {
        val canonicalPath = runCatching { file.canonicalPath }.getOrNull() ?: return false
        return isPathWithinRoot(canonicalPath, rootCanonical.path)
    }

    private fun isPathWithinRoot(canonicalPath: String, rootPath: String): Boolean =
        canonicalPath == rootPath || canonicalPath.startsWith("$rootPath/")

    private fun sanitizeDisplayName(displayName: String): String {
        val trimmed = displayName.trim()
        if (trimmed.isEmpty() || trimmed == "." || trimmed == ".." || trimmed.contains('/') || trimmed.contains('\u0000')) {
            throw IllegalArgumentException("Invalid display name")
        }
        return trimmed
    }

    private fun allocateUniqueChild(parent: File, cleanName: String): File {
        val direct = File(parent, cleanName)
        if (!direct.exists() && !Files.isSymbolicLink(direct.toPath())) return direct
        val dot = cleanName.lastIndexOf('.')
        val stem = if (dot > 0) cleanName.substring(0, dot) else cleanName
        val ext = if (dot > 0) cleanName.substring(dot) else ""
        for (i in 2..999) {
            val candidate = File(parent, "$stem ($i)$ext")
            if (!candidate.exists() && !Files.isSymbolicLink(candidate.toPath())) return candidate
        }
        throw FileNotFoundException("Could not allocate unique name for $cleanName")
    }

    private fun mimeTypeFor(file: File): String {
        if (file.isDirectory) return Document.MIME_TYPE_DIR
        val ext = file.extension.lowercase(Locale.ROOT)
        if (ext.isEmpty()) return "application/octet-stream"
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }

    private fun notifyParentChanged(ctx: Context, parentDocId: String) {
        val authority = "${ctx.packageName}.documents"
        val uri = DocumentsContract.buildChildDocumentsUri(authority, parentDocId)
        ctx.contentResolver.notifyChange(uri, null)
    }

    companion object {
        private const val ROOT_ID = "agclio_projects"
        private const val ROOT_DOC_ID = "projects:"
        private const val DOC_PREFIX = "projects:"
        private const val EXPOSED_RELATIVE_PATH = "home/projects"
        private const val MAX_SEARCH_RESULTS = 200

        private val DEFAULT_ROOT_PROJECTION = arrayOf(
            Root.COLUMN_ROOT_ID,
            Root.COLUMN_DOCUMENT_ID,
            Root.COLUMN_TITLE,
            Root.COLUMN_SUMMARY,
            Root.COLUMN_FLAGS,
            Root.COLUMN_AVAILABLE_BYTES,
            Root.COLUMN_ICON,
        )

        private val DEFAULT_DOCUMENT_PROJECTION = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_SIZE,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_LAST_MODIFIED,
            Document.COLUMN_FLAGS,
        )
    }
}
