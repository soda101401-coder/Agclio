package ai.antigem.data.files

import android.content.Context
import ai.antigem.data.remote.PromptExpansion
import ai.antigem.domain.model.ChatAttachment
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.Base64

/**
 * Files attached to a chat message by path, the same way for every agent. The agent never receives the file itself: the
 * message carries a hidden list of paths (a [PromptExpansion.hidden] block, so the chat never shows it) and the agent
 * opens the files in place with its own tools. The list is read back from the agent's history to show the files as
 * cards again.
 *
 * Persistent phone copies are deduplicated by SHA-256 content hash under `filesDir/chat_attachments/blobs/` and
 * reference-counted per chat in `chat_uploads` preferences; the underlying file is reclaimed once the last referencing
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
        if (ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint()) "$UPLOADS_DIR/$id"
        else ai.antigem.data.local.RustPublicServices.chatUploadFolder(id, runtimeId)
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
    private fun blobFile(context: Context, blobName: String): File {
        require(BLOB_NAME.matches(blobName))
        return File(blobsDir(context), blobName)
    }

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
            val hex = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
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

    private fun digest(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)).digestHex()

    // Persist the digest of the same padded, unwrapped Base64 used for native echo matching.
    private fun digestBase64Payload(input: InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        Base64.getEncoder().wrap(DigestOutputStream(OutputStream.nullOutputStream(), digest)).use { input.copyTo(it) }
        return digest.digest().digestHex()
    }

    private fun ByteArray.digestHex(): String = toHexString()

    private fun messageHash(agent: String, messageId: String): String = digest("$agent:$messageId")
    private fun messageFile(context: Context, hash: String) = File(context.filesDir, "$LOCAL_ROOT/$MESSAGES_SUBDIR/$hash.json")
    private val messageSerializer = kotlinx.serialization.builtins.ListSerializer(MessageCopy.serializer())

    /** The native message identity, not a file path or a guessed filename, links a chat to its original attachments. */
    fun rememberMessage(context: Context, chatId: String, agent: String, messageId: String, attachments: List<ChatAttachment>) {
        if (chatId.isBlank() || messageId.isBlank()) return
        try {
            val copies = attachments.filter { !it.reference && localKey(context, it) != null }
            if (copies.isEmpty()) return
            val hash = messageHash(agent, messageId)
            val records = copies.map { att ->
                val payloadDigest = att.base64?.takeIf { it.isNotBlank() }?.let(::digest)
                    ?: localFile(context, att)?.takeIf { it.isFile && it.canRead() && it.length() <= 32L * 1024 * 1024 }
                        ?.let { local ->
                            runCatching {
                                local.inputStream().use(::digestBase64Payload)
                            }.getOrNull()
                        }
                MessageCopy(att.copy(base64 = null), payloadDigest)
            }
            val encoded = recordJson.encodeToString(messageSerializer, records).toByteArray(Charsets.UTF_8)
            val keys = copies.mapNotNull { att -> localKey(context, att)?.let { it to att.id } }
            synchronized(this) {
                val file = messageFile(context, hash)
                file.parentFile?.mkdirs()
                val atomic = android.util.AtomicFile(file)
                val stream = atomic.startWrite()
                try {
                    stream.write(encoded)
                    atomic.finishWrite(stream)
                } catch (failure: Exception) {
                    atomic.failWrite(stream)
                    throw failure
                }
                rememberKeys(context, chatId, keys.map { it.first }.toSet() + (MESSAGE_PREFIX + hash))
            }
            keys.forEach { (key, holderId) -> releaseDraftHold(key, holderId) }
        } catch (failure: Exception) {
            android.util.Log.w("AttachedFiles", "Could not associate native message attachments", failure)
        }
    }

    /** Release a confirmed withdrawn message for an owner that retains files only via rememberMessage.
     * Other message records and other owners still protect shared originals. Never delete daemon files.
     */
    @Synchronized
    fun releaseMessageCopies(context: Context, chatId: String, agent: String, messageId: String) {
        if (chatId.isBlank() || messageId.isBlank()) return
        val prefs = index(context)
        val keys = prefs.getStringSet(chatId, emptySet()).orEmpty()
        val messageKey = MESSAGE_PREFIX + messageHash(agent, messageId)
        if (messageKey !in keys) return
        fun records(key: String): List<MessageCopy> {
            val hash = key.removePrefix(MESSAGE_PREFIX)
            require(MESSAGE_HASH.matches(hash))
            return android.util.AtomicFile(messageFile(context, hash)).openRead().bufferedReader(Charsets.UTF_8)
                .use { recordJson.decodeFromString(messageSerializer, it.readText()) }
        }
        try {
            val candidates = records(messageKey).mapNotNull { localKey(context, it.attachment) }.toSet()
            val remaining = keys - messageKey
            val stillUsed = remaining.filter { it.startsWith(MESSAGE_PREFIX) }
                .flatMap { key -> records(key).mapNotNull { localKey(context, it.attachment) } }.toSet()
            val released = candidates - stillUsed
            prefs.edit().putStringSet(chatId, remaining - released).commit()
            deleteLocalCopies(context, (released + messageKey).toList())
        } catch (failure: Exception) {
            // An unreadable record might still own the same file. Leave the originals intact.
            android.util.Log.w("AttachedFiles", "Could not release withdrawn message attachments", failure)
        }
    }

    /** Reuse native data when it matches the sent payload; the original file stays available to the Android UI. */
    fun restoreMessage(
        context: Context?,
        chatId: String,
        agent: String,
        messageId: String?,
        text: String,
        native: List<ChatAttachment>,
        inlineTextInPrompt: Boolean = false,
    ): Pair<String, List<ChatAttachment>> {
        if (context == null || messageId.isNullOrBlank() || chatId.isBlank()) return text to native
        return try {
            val hash = messageHash(agent, messageId)
            val copies = synchronized(this) {
                if (MESSAGE_PREFIX + hash !in index(context).getStringSet(chatId, emptySet()).orEmpty())
                    return text to native
                // AtomicFile recovery and writes share the existing ownership lock.
                val file = android.util.AtomicFile(messageFile(context, hash))
                recordJson.decodeFromString(
                    messageSerializer,
                    file.openRead().bufferedReader(Charsets.UTF_8).use { it.readText() },
                )
            }
            val remaining = native.toMutableList()
        val payloadHashes = if (copies.size > 1) java.util.IdentityHashMap<String, String>() else null
            var display = text
            fun normalizedName(name: String): String = name.trim().substringAfterLast('/').lowercase()
            fun isGenericName(name: String): Boolean {
                val n = normalizedName(name)
                return n.isEmpty() || n == "image" || n == "attachment" || n == "voice note" || n.startsWith("attachment_")
            }
            val restored = copies.map { record ->
                val attachment = record.attachment
                val original = localFile(context, attachment)
                val byHash = if (record.payloadHash == null) -1 else remaining.indexOfFirst {
                    it.isImage == attachment.isImage && it.isAudio == attachment.isAudio &&
                        it.base64?.let { payload ->
                            payloadHashes?.getOrPut(payload) { digest(payload) } ?: digest(payload)
                        } == record.payloadHash
                }
                val match = when {
                    byHash >= 0 -> byHash
                    !isGenericName(attachment.name) -> remaining.indexOfFirst {
                        it.isImage == attachment.isImage && it.isAudio == attachment.isAudio &&
                            (normalizedName(it.name) == normalizedName(attachment.name) ||
                                (it.path.isNotBlank() && normalizedName(it.path) == normalizedName(attachment.name)))
                    }
                    else -> -1
                }.let { idx ->
                    if (idx >= 0) idx
                    else remaining.indexOfFirst {
                        it.isImage == attachment.isImage && it.isAudio == attachment.isAudio &&
                            (it.base64.isNullOrBlank() || record.payloadHash == null ||
                                (attachment.isImage && copies.count { c -> c.attachment.isImage } == native.count { n -> n.isImage }))
                    }
                }
                val matchedNative = if (match >= 0) remaining.removeAt(match) else null
                val nativePayload = matchedNative?.base64
                val localPayload = if (nativePayload == null && original != null && isInlineTextMime(attachment.mimeType.orEmpty())) {
                    original.inputStream().use(::readInlineText)?.let { java.util.Base64.getEncoder().encodeToString(it) }
                        ?.takeIf { digest(it) == record.payloadHash }
                } else null
                // Preserve the attachment identity even if the phone copy is gone. Replay can
                // then reject incomplete input rather than silently dropping that attachment.
                val result = attachment.copy(base64 = nativePayload ?: localPayload)
                if (inlineTextInPrompt) decodeInlineText(result)?.let { body ->
                    display = stripInlineBlock(display, "Attached file: ${attachment.name}\n$body", first = agent == "claude")
                }
                result
            }
            display to (restored + remaining)
        } catch (failure: Exception) {
            android.util.Log.w("AttachedFiles", "Could not restore native message attachments", failure)
            text to native
        }
    }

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
        if (hasDraftHold(key)) return
        if (index(context).all.values.any { key in (it as? Set<*>).orEmpty() }) return
        if (key.startsWith(BLOB_PREFIX)) {
            val blobName = key.removePrefix(BLOB_PREFIX)
            if (BLOB_NAME.matches(blobName)) blobFile(context, blobName).delete()
        } else if (key.startsWith(LOCAL_PREFIX)) {
            localDirectory(context, attachment.id).deleteRecursively()
        }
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

    /** Local copies are deleted on the phone; compatibility copies still use the existing file service. */
    private fun deleteLocalCopies(context: Context, copies: List<String>): List<String> = copies.filter { key ->
        when {
            key.startsWith(MESSAGE_PREFIX) -> {
                val hash = key.removePrefix(MESSAGE_PREFIX)
                if (MESSAGE_HASH.matches(hash)) synchronized(this) {
                    if (index(context).all.values.none { key in (it as? Set<*>).orEmpty() })
                        android.util.AtomicFile(messageFile(context, hash)).delete()
                }
                false
            }
            key.startsWith(BLOB_PREFIX) -> {
                val blobName = key.removePrefix(BLOB_PREFIX)
                if (BLOB_NAME.matches(blobName)) synchronized(this) {
                    if (!hasDraftHold(key) && index(context).all.values.none { key in (it as? Set<*>).orEmpty() })
                        blobFile(context, blobName).delete()
                }
                false
            }
            key.startsWith(LOCAL_PREFIX) -> {
                val id = key.removePrefix(LOCAL_PREFIX)
                if (LOCAL_ID.matches(id)) synchronized(this) {
                    if (!hasDraftHold(key) && index(context).all.values.none { key in (it as? Set<*>).orEmpty() })
                        localDirectory(context, id).deleteRecursively()
                }
                false
            }
            else -> true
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
        val referenced = buildSet {
            for (value in index(context).all.values) {
                for (key in (value as? Set<*>).orEmpty()) if (key is String) add(key)
            }
            addAll(activeDraftKeys())
        }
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

    fun mimeOf(name: String): String {
        val ext = name.substringAfterLast('/').substringAfterLast('.', "").lowercase()
        return android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: OCTET
    }

    // ---- which chat uses which copies, so deleting a chat deletes its copies (never the user's own files) ----

    private fun index(context: Context) = context.getSharedPreferences("chat_uploads", Context.MODE_PRIVATE)

    /** Remembers the copies [refs] use under chat [chatId]. */
    @Synchronized
    fun rememberCopies(context: Context, chatId: String, refs: List<Ref>, attachments: List<ChatAttachment> = emptyList()) {
        val attachmentKeys = attachments.mapNotNull { att -> localKey(context, att)?.let { it to att.id } }
        val folders = (refs.mapNotNull { uploadFolderOf(it.path) } + attachmentKeys.map { it.first }).toSet()
        rememberKeys(context, chatId, folders)
        attachmentKeys.forEach { (key, holderId) -> releaseDraftHold(key, holderId) }
    }

    private fun rememberKeys(context: Context, chatId: String, keys: Set<String>) {
        if (keys.isEmpty() || chatId.isBlank()) return
        val prefs = index(context)
        val existing = prefs.getStringSet(chatId, emptySet()).orEmpty()
        if (keys.all { it in existing }) return
        prefs.edit().putStringSet(chatId, existing + keys).apply()
    }

    /** A chat got its final id (a new Codex chat's temporary id is replaced once its thread exists). */
    @Synchronized
    fun moveCopies(context: Context, fromId: String, toId: String) {
        if (fromId == toId) return
        val prefs = index(context)
        val folders = prefs.getStringSet(fromId, null) ?: return
        prefs.edit().remove(fromId).putStringSet(toId, prefs.getStringSet(toId, emptySet()).orEmpty() + folders).apply()
    }

    /** Copy the ownership index when a native fork inherits the message history. */
    @Synchronized
    fun shareCopies(context: Context, fromId: String, toId: String) {
        if (fromId == toId) return
        val prefs = index(context)
        val folders = prefs.getStringSet(fromId, null) ?: return
        prefs.edit().putStringSet(toId, prefs.getStringSet(toId, emptySet()).orEmpty() + folders).apply()
    }

    /** Run only after the owning backend has confirmed deletion. */
    suspend fun deleteChatCopies(context: Context, chatId: String, connection: String): Unit =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val remote = deleteLocalCopies(context, takeCopiesOf(context, chatId))
            if (remote.isNotEmpty()) FileExplorerApi.deleteScoped(remote, connection)
            Unit
        }

    /** Forgets chat [chatId] and returns its copies that no other chat still uses: the ones to delete. */
    @Synchronized
    fun takeCopiesOf(context: Context, chatId: String): List<String> {
        val prefs = index(context)
        val folders = prefs.getStringSet(chatId, null) ?: return emptyList()
        prefs.edit().remove(chatId).commit()
        // Subtract shared keys from this chat rather than materializing everyone else's attachments.
        val unshared = LinkedHashSet<Any?>(folders)
        if (unshared.isEmpty()) return emptyList()
        for ((id, value) in prefs.all) {
            if (id == chatId || value !is Set<*>) continue
            unshared.removeAll(value)
            if (unshared.isEmpty()) return emptyList()
        }
        return folders.filter {
            it in unshared && (
                isUploadCopy("$it/") ||
                    it.startsWith(BLOB_PREFIX) ||
                    it.startsWith(LOCAL_PREFIX) ||
                    it.startsWith(MESSAGE_PREFIX)
                )
        }
    }
}
