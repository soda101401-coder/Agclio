package com.agclio.data.files

import android.content.Context
import com.agclio.data.remote.PromptExpansion
import com.agclio.domain.model.ChatAttachment
import com.agclio.domain.util.sha256Hex
import com.agclio.domain.util.toHexString
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.DigestOutputStream
import java.util.Base64

/**
 * Shared attachment identity: real MIME, native file paths and optional inline bytes. Native protocol adapters
 * deliver supported media directly; other files keep the hidden [PromptExpansion.hidden] path list for the
 * agent's own tools. History can recover these paths for the existing file cards.
 *
 * Persistent phone copies are deduplicated by SHA-256 content hash under `filesDir/chat_attachments/blobs/` and
 * reference-counted by the native Rust session resource index; the underlying file is reclaimed once the last referencing
 * chat is deleted or withdrawn. Legacy per-attachment folders (`att_<uuid>/`) remain readable and reclaimable.
 *
 * Files picked in the app's Files screen are used where they are. Files from Android's picker are first streamed to
 * [UPLOADS_DIR] on the bridge machine (see ChatViewModel), because the agent cannot open a phone `content://` uri.
 */
object AttachedFiles {
    /** Where files from Android's picker are copied on the bridge machine, one folder per file: `<id>/<name>`. */
    const val UPLOADS_DIR = "~/.agclio/uploads"

    /** Legacy servers retain their HOME path; Rust uses the shared mount. */
    fun newUploadFolder(id: String, runtimeId: String? = null): String =
        if (com.agclio.data.preferences.AuthPreferences.isRemoteEndpoint()) "$UPLOADS_DIR/$id"
        else com.agclio.data.local.RustPublicServices.chatUploadFolder(id, runtimeId)
            ?: throw java.io.IOException("附件所属运行环境不可用。")

    private const val UPLOADS_MARK = "/.agclio/uploads/"
    private const val OCTET = "application/octet-stream"
    private const val ORIGINAL_NOTE = "full-size original of an image attached above"
    internal const val LOCAL_ROOT = "chat_attachments"
    internal const val BLOBS_SUBDIR = "blobs"
    internal const val MESSAGES_SUBDIR = "messages"
    internal const val LOCAL_PREFIX = "app-attachment:"
    internal const val BLOB_PREFIX = "app-blob:"
    internal const val MESSAGE_PREFIX = "app-message:"
    const val ORPHAN_GRACE_PERIOD_MS = 10L * 60 * 1000
    private val MESSAGE_HASH = Regex("[0-9a-f]{64}")
    internal val BLOB_NAME = Regex("[0-9a-f]{64}(\\.[a-z0-9]{1,16})?")
    private val EXT_SAFE = Regex("[a-z0-9]{1,16}")
    private val recordJson = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }

    /** In-memory draft references (`blob/local key -> attachment IDs`) preventing duplicate-draft mis-deletion and orphan GC. */
    private val draftLock = Any()
    private val draftHolds = mutableMapOf<String, MutableSet<String>>()

    internal fun acquireDraftHold(key: String, holderId: String) = synchronized(draftLock) {
        if (key.isBlank() || holderId.isBlank()) return@synchronized
        draftHolds.getOrPut(key) { mutableSetOf() }.add(holderId)
    }

    internal fun releaseDraftHold(key: String, holderId: String): Boolean = synchronized(draftLock) {
        val holders = draftHolds[key] ?: return@synchronized true
        holders.remove(holderId)
        if (holders.isEmpty()) {
            draftHolds.remove(key)
            return@synchronized true
        }
        false
    }

    internal fun hasDraftHold(key: String): Boolean = synchronized(draftLock) { !draftHolds[key].isNullOrEmpty() }

    internal fun activeDraftKeys(): Set<String> = synchronized(draftLock) { draftHolds.keys.toSet() }

    internal fun clearDraftHoldsForTest() = synchronized(draftLock) {
        draftHolds.clear()
    }

    @kotlinx.serialization.Serializable
    private data class MessageCopy(val attachment: ChatAttachment, val payloadHash: String?)

    internal val LOCAL_ID = Regex("att_[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

    data class OrphanReport(
        val fileCount: Int,
        val totalBytes: Long,
        val targets: List<File>,
    )

    private fun safeName(name: String): String =
        name.map { if (it == '/' || it == '\\' || it.isISOControl()) '_' else it }
            .joinToString("").trim().take(160).let { if (it.isBlank() || it == "." || it == "..") "attachment" else it }

    internal fun safeExtension(name: String): String {
        val raw = safeName(name).substringAfterLast('.', "").lowercase()
        return if (EXT_SAFE.matches(raw)) raw else ""
    }

    internal fun rootDir(context: Context): File = File(context.filesDir, LOCAL_ROOT)
    private fun blobsDir(context: Context): File = File(rootDir(context), BLOBS_SUBDIR)

    private fun localDirectory(context: Context, id: String): File {
        require(LOCAL_ID.matches(id))
        return File(rootDir(context), id)
    }

    internal fun saveBlobToDir(
        blobsDir: File,
        source: java.io.InputStream,
        originalName: String,
        maxBytes: Long = Long.MAX_VALUE,
    ): File {
        check(blobsDir.mkdirs() || blobsDir.isDirectory) { "无法创建附件目录。" }
        val partial = File.createTempFile("blob-", ".part", blobsDir)
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        var total = 0L
        try {
            source.use { input ->
                partial.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        require(total <= maxBytes) { "附件超过允许的大小：$originalName" }
                        digest.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                    }
                    output.flush()
                }
            }
            val hex = digest.digest().toHexString()
            val ext = safeExtension(originalName)
            val blobName = if (ext.isNotEmpty()) "$hex.$ext" else hex
            val target = File(blobsDir, blobName)
            if (target.isFile && target.length() == total) {
                partial.delete()
                return target
            }
            if (!moveAtomic(partial, target)) {
                throw java.io.IOException("无法保存去重附件：$blobName")
            }
            return target
        } catch (failure: Throwable) {
            partial.delete()
            throw failure
        }
    }

    private fun moveAtomic(source: File, target: File): Boolean {
        runCatching {
            java.nio.file.Files.move(
                source.toPath(),
                target.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
            )
            return true
        }
        return source.renameTo(target)
    }

    /** Save a picked attachment for chat preview with SHA-256 content deduplication. */
    @Synchronized
    fun saveLocal(
        context: Context,
        attachment: ChatAttachment,
        source: java.io.InputStream,
        originalName: String = attachment.name,
        maxBytes: Long = Long.MAX_VALUE,
    ): ChatAttachment {
        val file = saveBlobToDir(blobsDir(context), source, originalName, maxBytes)
        acquireDraftHold(BLOB_PREFIX + file.name, attachment.id)
        val uri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        return attachment.copy(
            localUri = uri.toString(),
            size = if (attachment.base64.isNullOrBlank()) file.length() else attachment.size,
        )
    }

    private fun blobFileOf(context: Context, attachment: ChatAttachment): File? {
        val uriStr = attachment.localUri ?: return null
        val segment = runCatching { android.net.Uri.parse(uriStr).lastPathSegment }.getOrNull() ?: return null
        if (!BLOB_NAME.matches(segment)) return null
        val candidate = File(blobsDir(context), segment)
        if (!candidate.isFile) return null
        val ownedUri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", candidate)
        return candidate.takeIf { ownedUri.toString() == uriStr }
    }

    private fun legacyLocalFile(context: Context, attachment: ChatAttachment): File? {
        if (!LOCAL_ID.matches(attachment.id)) return null
        val uri = attachment.localUri ?: return null
        val dir = localDirectory(context, attachment.id)
        val file = dir.listFiles()?.singleOrNull { it.isFile } ?: return null
        val ownedUri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        return file.takeIf { ownedUri.toString() == uri }
    }

    private fun localFile(context: Context, attachment: ChatAttachment): File? =
        blobFileOf(context, attachment) ?: legacyLocalFile(context, attachment)

    private fun localKey(context: Context, attachment: ChatAttachment): String? {
        blobFileOf(context, attachment)?.let { return BLOB_PREFIX + it.name }
        legacyLocalFile(context, attachment)?.let { return LOCAL_PREFIX + attachment.id }
        return null
    }

    private fun digest(value: String): String = sha256Hex(value)

    private val messageSerializer = kotlinx.serialization.builtins.ListSerializer(MessageCopy.serializer())

    /** Only remove the exact generated text block, at a message-block boundary. */
    internal fun stripInlineBlock(text: String, block: String, first: Boolean = false): String {
        val start = if (first) text.indexOf(block) else text.lastIndexOf(block)
        if (start < 0 || (start > 0 && text[start - 1] != '\n')) return text
        val end = start + block.length
        if (end < text.length && text[end] != '\n') return text
        return (text.substring(0, start).trimEnd('\n') + "\n" + text.substring(end).trimStart('\n')).trim('\n')
    }

    /** Re-encode an original only when editing/resending needs the payload and native history omitted it. */
    fun prepareForSend(context: Context, attachment: ChatAttachment): ChatAttachment? {
        if (attachment.reference || !attachment.base64.isNullOrBlank()) return attachment
        val file = localFile(context, attachment) ?: return null
        if (attachment.isImage) {
            val uri = android.net.Uri.parse(attachment.localUri ?: return null)
            val originalMime = context.contentResolver.getType(uri) ?: mimeOf(file.name)
            val shrunk = ImageShrinker.fromUri(context, uri, originalMime, file.length()) ?: return null
            return attachment.copy(
                name = ImageShrinker.nameFor(file.name, shrunk),
                mimeType = shrunk.mimeType,
                size = shrunk.bytes.size.toLong(),
                base64 = java.util.Base64.getEncoder().encodeToString(shrunk.bytes),
            )
        }
        if (isNativeMediaMime(effectiveMime(attachment.name, attachment.mimeType))) {
            val hydrated = nativeMediaForSend(context, listOf(attachment)).single()
            return hydrated.takeIf { !it.base64.isNullOrBlank() }
        }
        if (!isInlineTextMime(attachment.mimeType.orEmpty())) return null
        val bytes = file.inputStream().use(::readInlineText) ?: return null
        return attachment.copy(size = bytes.size.toLong(), base64 = java.util.Base64.getEncoder().encodeToString(bytes))
    }

    fun stripInlineText(text: String, attachments: List<ChatAttachment>, first: Boolean = false): String =
        attachments.fold(text) { display, attachment ->
            decodeInlineText(attachment)?.let {
                stripInlineBlock(display, "Attached file: ${attachment.name}\n$it", first)
            } ?: display
        }

    /** A draft can share a previously sent attachment when edited; never remove a retained copy. */
    @Synchronized
    fun discardLocal(context: Context, attachment: ChatAttachment) {
        val key = localKey(context, attachment) ?: return
        releaseDraftHold(key, attachment.id)
        // Host GC uses durable Rust references and grace, never UI dismissal as ownership proof.

    }

    /** Historical native inline payloads need no second persistent copy; materialize only on preview. */
    fun previewUri(context: Context, attachment: ChatAttachment): android.net.Uri? {
        val existing = attachment.localUri?.takeIf { it.startsWith("content://") }?.let(android.net.Uri::parse)
        if (existing != null && runCatching {
                context.contentResolver.openInputStream(existing)?.use { true } == true
            }.getOrDefault(false)) return existing
        val encoded = attachment.base64?.takeIf { it.isNotBlank() } ?: return null
        val root = File(context.cacheDir, "attachment-preview")
        val folder = File(root, digest(encoded))
        val file = File(folder, safeName(attachment.name))
        if (!file.isFile) {
            check(folder.mkdirs() || folder.isDirectory)
            val partial = File.createTempFile("attachment-", ".part", folder)
            try {
                java.util.Base64.getDecoder().wrap(encoded.byteInputStream(Charsets.US_ASCII)).use { input ->
                    partial.outputStream().use { output -> input.copyTo(output) }
                }
                android.system.Os.rename(partial.absolutePath, file.absolutePath)
            } finally {
                partial.delete()
            }
        }
        CacheJanitor.touch(file)
        CacheJanitor.trim(root)
        return androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    }

    /** Android physical cache only, created after a user opens a scoped Rust attachment. */
    internal suspend fun cacheResourcePreview(
        context: Context,
        attachment: ChatAttachment,
        write: suspend (OutputStream) -> Unit,
    ): ChatAttachment = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val root=File(context.cacheDir,"attachment-preview")
        check(root.mkdirs()||root.isDirectory)
        val ext=safeExtension(attachment.name).ifBlank {
            when(attachment.mimeType){
                "image/jpeg"->"jpg"; "image/png"->"png"; "image/gif"->"gif"; "image/webp"->"webp"
                "audio/wav"->"wav"; "audio/mpeg"->"mp3"; "audio/ogg"->"ogg"
                "application/pdf"->"pdf"; "text/plain"->"txt"; else->"bin"
            }
        }
        val file=File.createTempFile("rust-preview-",".$ext",root)
        try {
            file.outputStream().use { write(it) }
            CacheJanitor.touch(file)
            CacheJanitor.trim(root)
            val uri=androidx.core.content.FileProvider.getUriForFile(context,"${context.packageName}.fileprovider",file)
            attachment.copy(localUri=uri.toString(),size=file.length())
        } catch(failure:Throwable) {
            file.delete()
            throw failure
        }
    }

    /** Total persistent attachment storage bytes (blobs, legacy copies, and message association records). */
    fun persistentBytes(context: Context): Long = directorySize(rootDir(context))

    /**
     * Scans `filesDir/chat_attachments` for unreferenced orphan files left behind by crashes,
     * failed sends, or abandoned drafts. Files modified within [gracePeriodMs] are spared so
     * active drafts or in-flight uploads are never touched.
     */
    @Synchronized
    fun scanOrphans(context: Context, gracePeriodMs: Long = ORPHAN_GRACE_PERIOD_MS): OrphanReport {
        check(!File(rootDir(context), "gc-blocked").exists()) { "Unconfirmed attachment ownership; retaining physical files" }
        val referenced = resourceCommand(context, org.json.JSONObject().put("op", "references")) + activeDraftKeys()
        return scanOrphansInDirectory(rootDir(context), referenced, System.currentTimeMillis(), gracePeriodMs)
    }

    /** Reclaims confirmed unreferenced orphan files and returns the actually reclaimed report. */
    @Synchronized
    fun pruneOrphans(context: Context, gracePeriodMs: Long = ORPHAN_GRACE_PERIOD_MS): OrphanReport {
        val report = scanOrphans(context, gracePeriodMs)
        var removedCount = 0
        var removedBytes = 0L
        val removed = mutableListOf<File>()
        report.targets.forEach { target ->
            val size = directorySize(target)
            val ok = if (target.isDirectory) target.deleteRecursively() else target.delete()
            if (ok) {
                removedCount++
                removedBytes += size
                removed += target
            }
        }
        return OrphanReport(removedCount, removedBytes, removed)
    }

    internal fun scanOrphansInDirectory(
        root: File,
        referencedKeys: Set<String>,
        nowMs: Long = System.currentTimeMillis(),
        gracePeriodMs: Long = ORPHAN_GRACE_PERIOD_MS,
    ): OrphanReport {
        if (!root.isDirectory) return OrphanReport(0, 0L, emptyList())
        val orphans = mutableListOf<File>()
        var totalBytes = 0L

        fun isPastGrace(file: File): Boolean {
            val latest = latestModified(file)
            return latest == 0L || (nowMs - latest) >= gracePeriodMs
        }

        // 1. Content-addressed blobs and abandoned .part files
        val blobs = File(root, BLOBS_SUBDIR)
        if (blobs.isDirectory) {
            blobs.listFiles().orEmpty().forEach { entry ->
                if (!entry.isFile) return@forEach
                val isAbandonedPart = entry.name.endsWith(".part") && isPastGrace(entry)
                val isUnreferencedBlob = BLOB_NAME.matches(entry.name) &&
                    (BLOB_PREFIX + entry.name) !in referencedKeys &&
                    isPastGrace(entry)
                if (isAbandonedPart || isUnreferencedBlob) {
                    orphans += entry
                    totalBytes += entry.length()
                }
            }
        }

        // 2. Message association records
        val messages = File(root, MESSAGES_SUBDIR)
        if (messages.isDirectory) {
            messages.listFiles().orEmpty().forEach { entry ->
                if (!entry.isFile) return@forEach
                val baseHash = entry.name.removeSuffix(".json").removeSuffix(".new").removeSuffix(".bak")
                val isOrphanMsg = MESSAGE_HASH.matches(baseHash) &&
                    (MESSAGE_PREFIX + baseHash) !in referencedKeys &&
                    isPastGrace(entry)
                if (isOrphanMsg) {
                    orphans += entry
                    totalBytes += entry.length()
                }
            }
        }

        // 3. Legacy per-attachment directories (att_<uuid>)
        root.listFiles().orEmpty().forEach { entry ->
            if (entry.isDirectory && LOCAL_ID.matches(entry.name)) {
                if ((LOCAL_PREFIX + entry.name) !in referencedKeys && isPastGrace(entry)) {
                    orphans += entry
                    totalBytes += directorySize(entry)
                }
            }
        }

        return OrphanReport(orphans.size, totalBytes, orphans)
    }

    private fun latestModified(file: File): Long {
        if (!file.exists()) return 0L
        if (file.isFile) return file.lastModified()
        var latest = file.lastModified()
        runCatching {
            file.walkTopDown().forEach { entry ->
                val m = entry.lastModified()
                if (m > latest) latest = m
            }
        }
        return latest
    }

    private fun directorySize(root: File): Long {
        if (!root.exists()) return 0L
        if (root.isFile) return root.length()
        var total = 0L
        runCatching {
            root.walkTopDown().forEach { f ->
                if (f.isFile && !java.nio.file.Files.isSymbolicLink(f.toPath())) total += f.length()
            }
        }
        return total
    }


    // A bounded optional inline copy uses the same native attachment contract.
    // Oversize media retains its physical CLI file reference; never reject it here.
    const val NATIVE_MEDIA_INLINE_BYTES = 20 * 1024 * 1024
    private const val NATIVE_MEDIA_PROMPT_BYTES = 30 * 1024 * 1024

    fun isNativeMediaMime(mime: String): Boolean =
        mime.startsWith("audio/") || mime.startsWith("video/") || mime == "application/pdf"

    fun nativeMediaInlineBudget(attachments: List<ChatAttachment>): Int =
        (NATIVE_MEDIA_PROMPT_BYTES.toLong() - attachments.sumOf {
            (it.base64?.length?.toLong() ?: 0L) * 3 / 4
        }).coerceIn(0L, NATIVE_MEDIA_PROMPT_BYTES.toLong()).toInt()

    fun readInlineNativeMedia(input: InputStream, mime: String, remaining: Int): ByteArray? {
        if (!isNativeMediaMime(mime) || remaining <= 0) return null
        val limit = minOf(remaining, NATIVE_MEDIA_INLINE_BYTES)
        return input.readNBytes(limit + 1).takeIf { it.isNotEmpty() && it.size <= limit }
    }

    /** The host can reopen an immutable APP-owned attachment blob. Keep its native
     * path, MIME, and reference identity alongside optional bounded inline bytes. */
    fun nativeMediaForSend(context: Context, attachments: List<ChatAttachment>): List<ChatAttachment> {
        var remaining = nativeMediaInlineBudget(attachments)
        return attachments.map { attachment ->
            val mime = effectiveMime(attachment.name, attachment.mimeType)
            val normalized = if (attachment.mimeType == mime) attachment else attachment.copy(mimeType = mime)
            if (remaining <= 0 || !isNativeMediaMime(mime) || !attachment.base64.isNullOrBlank()) {
                return@map normalized
            }
            val file = localFile(context, normalized)?.takeIf { it.length() in 1L..minOf(remaining, NATIVE_MEDIA_INLINE_BYTES).toLong() }
                ?: return@map normalized
            val bytes = runCatching { file.inputStream().use { readInlineNativeMedia(it, mime, remaining) } }
                .getOrNull() ?: return@map normalized
            remaining -= bytes.size
            normalized.copy(base64 = Base64.getEncoder().encodeToString(bytes))
        }
    }

    // Inline text is a bounded message input, not a document parsing service.
    const val INLINE_TEXT_BYTES = 200_000
    fun isInlineTextMime(mime: String): Boolean = mime.startsWith("text/") ||
        mime in setOf("application/json", "application/xml", "application/yaml",
            "application/x-yaml", "application/javascript")

    fun readInlineText(input: java.io.InputStream): ByteArray? {
        val bytes = input.readNBytes(INLINE_TEXT_BYTES + 1)
        return bytes.takeIf { it.isNotEmpty() && it.size <= INLINE_TEXT_BYTES && decodeUtf8(it) != null }
    }

    fun decodeInlineText(attachment: ChatAttachment): String? {
        if (attachment.reference || !isInlineTextMime(attachment.mimeType.orEmpty())) return null
        val encoded = attachment.base64 ?: return null
        if (encoded.length > ((INLINE_TEXT_BYTES + 2) / 3) * 4) return null
        return runCatching {
            java.util.Base64.getDecoder().decode(encoded).takeIf { it.size <= INLINE_TEXT_BYTES }?.let(::decodeUtf8)
        }.getOrNull()
    }

    private fun decodeUtf8(bytes: ByteArray): String? = runCatching {
        Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()
            .takeUnless { it.contains('\u0000') }
    }.getOrNull()

    class Ref(val path: String, val mimeType: String, val size: Long, val originalOfImage: Boolean = false)

    private val BLOCK = Regex("""\s*<attached-files>\n([\s\S]*?)\n?</attached-files>\s*""")

    // `- `path` (mime, N bytes[, note])`; chats from before had `- /path (mime, N bytes)` (Claude only)
    private val LINE = Regex("""^- (?:`(.+)`|(/.+)) \(([^,()]+), (\d+) bytes(?:, ([^()]*))?\)$""")

    /** The hidden part of a message that hands [refs] to the agent. */
    fun block(refs: List<Ref>): String = PromptExpansion.hidden(buildString {
        append("(Hidden note added by the Agclio app: it is not part of the user's message and the user does not see it. ")
        append("Never quote it, and never use it or its tags for a chat title or summary.)\n")
        append("The user attached these files. They are already on this machine: open them in place with your tools. ")
        append("Do not copy them unless the task really needs a copy.\n")
        append("NEVER modify, move, rename, overwrite or delete these original files, no matter what. ")
        append("If the task needs changes, write the result to a new file and tell the user where it is.\n")
        append("For large files, read them in parts or use tools like head, grep, unzip -l or pdftotext instead of loading the whole file.\n")
        append("<attached-files>\n")
        for (r in refs) {
            val mime = r.mimeType.replace(Regex("[,()]"), "").trim().ifBlank { OCTET }
            append("- `").append(r.path).append("` (").append(mime).append(", ").append(r.size).append(" bytes")
            if (r.originalOfImage) append(", ").append(ORIGINAL_NOTE)
            append(")\n")
        }
        append("</attached-files>")
    })

    /** The files of [atts] the agent gets by path (images picked in Files also go to the model as a shrunk copy). */
    fun refsOf(atts: List<ChatAttachment>): List<Ref> = atts.filter { it.reference && it.path.isNotBlank() }.map { a ->
        val shrunkImage = a.isImage && !a.base64.isNullOrBlank()
        // a shrunk image's own type is the copy's (JPEG); the list names the original file
        val mime = if (shrunkImage) mimeOf(a.path) else a.mimeType.orEmpty()
        Ref(a.path, mime, a.size, originalOfImage = shrunkImage)
    }

    /** Every file listed in [text]. */
    fun parse(text: String): List<Ref> {
        if (!text.contains("<attached-files>")) return emptyList()
        return BLOCK.findAll(text).flatMap { it.groupValues[1].lines() }.mapNotNull { line ->
            LINE.find(line.trim())?.let { m ->
                val path = m.groupValues[1].ifBlank { m.groupValues[2] }
                Ref(path, m.groupValues[3].trim(), m.groupValues[4].toLongOrNull() ?: 0, m.groupValues[5].contains(ORIGINAL_NOTE))
            }
        }.toList()
    }

    /** [text] without its file lists, and the files to show as cards (an image's original is already shown as the image). */
    fun extract(text: String, idPrefix: String): Pair<String, List<ChatAttachment>> {
        if (!text.contains("<attached-files>")) return text to emptyList()
        val cards = parse(text).filter { !it.originalOfImage }.mapIndexed { i, r -> toChatAttachment(r, "${idPrefix}_file_$i") }
        return BLOCK.replace(text, "\n\n").trim() to cards
    }

    fun toChatAttachment(ref: Ref, id: String) = ChatAttachment(
        id = id,
        name = ref.path.trimEnd('/').substringAfterLast('/'),
        path = ref.path,
        // a card that opens the file, not an inline picture (it can be any size or format)
        isImage = false,
        size = ref.size,
        mimeType = ref.mimeType,
        url = FileExplorerApi.rawUrl(ref.path),
        reference = true,
    )

    /** True for a copy the app made in [UPLOADS_DIR] (deleted with its chat), false for the user's own files. */
    fun isUploadCopy(path: String): Boolean = path.contains(UPLOADS_MARK)

    /** The copy's own folder (`…/uploads/<id>`), or null for anything that is not a copy. */
    fun uploadFolderOf(path: String): String? {
        if (!isUploadCopy(path)) return null
        val rest = path.substringAfter(UPLOADS_MARK)
        val id = rest.substringBefore('/')
        if (id.isBlank() || id == rest) return null
        return path.substringBefore(UPLOADS_MARK) + UPLOADS_MARK + id
    }

    /** Content providers often return a generic MIME for video or audio. Never replace a specific declared type. */
    fun effectiveMime(name: String, declared: String?): String =
        declared?.trim()?.lowercase()?.takeIf { it.isNotBlank() && it != OCTET && it != "*/*" }
            ?: mimeOf(name)

    fun mimeOf(name: String): String {
        val ext = name.substringAfterLast('/').substringAfterLast('.', "").lowercase()
        return android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: OCTET
    }

    data class ResourceOwner(val host: String, val profile: String, val provider: String, val conversationId: String) {
        fun json() = org.json.JSONObject().put("host",host).put("profile",profile).put("provider",provider).put("conversationId",conversationId)
    }
    fun teamResourceOwner(id:String, group:Boolean)=ResourceOwner("local","product",if(group)"team-group" else "team-solo",id)
    private fun resourceCommand(context:Context,command:org.json.JSONObject):Set<String>{
        // These mutations only need durable success. Keep the full response for
        // orphan collection and legacy-reference reconciliation.
        if (command.optString("op") in setOf("stage", "abort", "replace")) command.put("ackOnly", true)
        val prefs=context.getSharedPreferences("chat_uploads",Context.MODE_PRIVATE)
        val legacy=command.optJSONObject("legacy")?:org.json.JSONObject();val old=prefs.all
        old.forEach { (id,raw)->if(raw is Set<*> && raw.all {it is String}) legacy.put(id,org.json.JSONArray(raw)) }
        if(legacy.length()>0)command.put("legacy",legacy)
        val input=File.createTempFile("resource-in-",".json",context.cacheDir);val output=File.createTempFile("resource-out-",".json",context.cacheDir)
        try {
            input.writeText(command.toString());val exe=com.agclio.data.local.RustLocalBridge.componentExecutable(context)
            val process=ProcessBuilder(exe.absolutePath,"attachment-index-v1",context.filesDir.absolutePath).redirectInput(input).redirectOutput(output).redirectError(File("/dev/null")).start()
            try{check(process.waitFor(15,java.util.concurrent.TimeUnit.SECONDS)&&process.exitValue()==0){"Rust attachment index unavailable"}}finally{if(process.isAlive)process.destroyForcibly()}
            check(output.length() in 1..(32L*1024*1024));val receipt=org.json.JSONObject(output.readText());check(receipt.optBoolean("success",false));val array=receipt.getJSONArray("references");val result=(0 until array.length()).map{array.getString(it)}.toSet()
            if(old.isNotEmpty()){val editor=prefs.edit();old.forEach{(id,raw)->if(raw is Set<*> && raw.all{it is String} && prefs.all[id]==raw)editor.remove(id)};check(editor.commit())}
            return result
        }finally{input.delete();output.delete()}
    }
    private fun resourceKeys(context:Context,attachments:List<ChatAttachment>,refs:List<Ref> = refsOf(attachments)):Set<String> = attachments.mapNotNull{localKey(context,it)}.toSet()+refs.map{ref->uploadFolderOf(ref.path)?.let{"upload:$it"}?:"external:${ref.path}"}
    // Only host-validated opaque physical keys, never Android file/URI paths. Remote CLI host cannot read these.
    @Synchronized fun prepareHostResourceKeys(context:Context,attachments:List<ChatAttachment>,remote:Boolean):List<String>{
        val physical=attachments.mapNotNull{a->localKey(context,a)?.also{acquireDraftHold(it,a.id)}}.distinct()
        if(remote && physical.isNotEmpty()){
            // Local bridge is disabled in global remote mode. Preserve physical copies once per actual attachment send.
            // No fabricated remote account owner. Existing Rust migration namespace safely retains these until reconciliation.
            val legacy=org.json.JSONObject().put("remote-physical:${digest(physical.sorted().joinToString("\n"))}",org.json.JSONArray(physical))
            runCatching{resourceCommand(context,org.json.JSONObject().put("op","references").put("legacy",legacy))}.onFailure{
                val marker=File(rootDir(context),"gc-blocked");marker.parentFile?.mkdirs();runCatching{marker.writeText("Unconfirmed remote resource ownership")}
                android.util.Log.e("AgclioResources","Retaining physical remote attachments; ownership receipt unavailable",it)
            }
            return emptyList()
        }
        return physical
    }
    /** Team messages already retain their selected APP blobs; hand the existing physical keys to native send. */
    fun existingNativeMediaResourceKeys(context:Context,attachments:List<ChatAttachment>):List<String> =
        attachments.filter { isNativeMediaMime(effectiveMime(it.name, it.mimeType)) }.mapNotNull { localKey(context,it) }.distinct()
    @Synchronized fun acceptedHostCopies(context:Context,attachments:List<ChatAttachment>){attachments.forEach{a->localKey(context,a)?.let{releaseDraftHold(it,a.id)}}}
    @Synchronized fun stageCopies(context:Context,owner:ResourceOwner,txn:String,attachments:List<ChatAttachment>){resourceCommand(context,org.json.JSONObject().put("op","stage").put("txn",txn).put("owner",owner.copy(conversationId=txn).json()).put("keys",org.json.JSONArray(resourceKeys(context,attachments))))}
    /** Durable ownership for an explicitly queued native intent. Do not enqueue
     * mutable external references and never promise to recover a missing copy. */
    @Synchronized fun stageOutboxCopies(context:Context,owner:ResourceOwner,txn:String,attachments:List<ChatAttachment>):List<String> {
        check(attachments.none { it.reference }) { "Offline attachments require a stable uploaded copy" }
        val physical=attachments.mapNotNull { attachment ->
            val key=localKey(context,attachment)
            check(key!=null || !attachment.base64.isNullOrBlank()) { "Offline attachment copy unavailable" }
            key
        }.distinct()
        if(physical.isNotEmpty()) {
            resourceCommand(context,org.json.JSONObject().put("op","stage").put("txn",txn)
                .put("owner",owner.copy(conversationId=txn).json()).put("keys",org.json.JSONArray(physical)))
        }
        return physical
    }
    @Synchronized fun releaseOutboxCopies(context:Context,txn:String) {
        resourceCommand(context,org.json.JSONObject().put("op","abort").put("txn",txn))
    }
    @Synchronized fun replaceCopies(context:Context,owner:ResourceOwner,txn:String,attachments:List<ChatAttachment>){resourceCommand(context,org.json.JSONObject().put("op","replace").put("txn",txn).put("owner",owner.json()));acceptedHostCopies(context,attachments)}
}
