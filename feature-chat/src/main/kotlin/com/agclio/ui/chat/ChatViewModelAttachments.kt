package com.agclio.ui.chat

import com.agclio.core.resources.R
import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.lifecycle.viewModelScope
import com.agclio.data.remote.PromptExpansion
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.ChatAttachment
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import android.util.Log
import java.util.UUID

/** Optional inline text budget; larger picks still use the normal file reference path. */
internal fun inlineTextAttachmentFits(attachments: List<ChatAttachment>, newBytes: Int): Boolean =
    attachments.filter {
        !it.reference && com.agclio.data.files.AttachedFiles.isInlineTextMime(it.mimeType.orEmpty())
    }.sumOf { it.size } + newBytes <= 1024 * 1024

internal fun ChatViewModel.editableAttachments(): List<ChatAttachment> =
    _attachments.value.filterNot { it.id in reservedAttachmentIds.value }

internal fun ChatViewModel.reserveAttachments(ids: Set<String>): Boolean {
    while (true) {
        val reserved = reservedAttachmentIds.value
        if (ids.any { it in reserved }) return false
        if (reservedAttachmentIds.compareAndSet(reserved, reserved + ids)) return true
    }
}

internal fun ChatViewModel.releaseAttachments(ids: Set<String>) {
    reservedAttachmentIds.update { it - ids }
}

/** Restore only verified copies from a positively unsent, exact-scope pending editor intent. */
internal fun ChatViewModel.restorePendingDraftAttachments(scope: String) {
    val origin = currentSendOrigin()
    val focus = attachmentFocus()
    val pending = draftStore.claimRestorableAttachments(scope)
    if (pending.isEmpty()) return
    val app = getApplication<Application>()
    val editorScope = com.agclio.data.local.RustPublicServices.editorConnectionScope()
    fun sameOwner() = attachmentFocus() == focus && origin.matchesSendOwner(currentSendOrigin()) &&
        scope == composerDraftScope(origin.conversationId?.ifBlank { "new" } ?: "new") &&
        com.agclio.data.local.RustPublicServices.editorConnectionScope() == editorScope
    viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
        var restored = false
        try {
            prepareAttachments(focus) {
                val originals = pending.flatMap { it.attachments }.distinctBy { it.id }
                val prepared = withContext(Dispatchers.IO) {
                    originals.mapNotNull { attachment ->
                        if (!sameOwner()) return@mapNotNull null
                        try {
                            val ready = if (attachment.reference) {
                                val stat = attachment.path.takeIf { it.isNotBlank() }?.let {
                                    com.agclio.data.files.FileExplorerApi.stat(it, editorScope).getOrNull()
                                }
                                attachment.takeIf { stat?.let { file -> file.readable && !file.isDir } == true }
                            } else com.agclio.data.files.AttachedFiles.prepareForSend(app, attachment)
                            if (ready != null) {
                                // Reacquire the existing local draft hold before exposing a restored chip.
                                com.agclio.data.files.AttachedFiles.prepareHostResourceKeys(app, listOf(ready), remote = false)
                            }
                            ready
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (_: Exception) { null }
                    }
                }
                if (sameOwner()) {
                    _attachments.update { current -> (prepared + current).distinctBy { it.id } }
                    restored = true
                    if (prepared.size != originals.size) {
                        agentUiHooks.onErrorMessage(app.getString(R.string.chat_send_unavailable))
                    }
                }
            }
        } finally {
            if (!restored) draftStore.releaseAttachmentClaims(pending.map { it.id })
        }
    }
}

internal fun ChatViewModel.attachmentScopeKey(conversationId: String?): String? =
    conversationId?.takeIf { it.isNotBlank() }?.let { composerDraftScope(it) }

internal fun ChatViewModel.saveCurrentAttachments() {
    val key = attachmentScopeKey(store.currentConversation.value?.id) ?: return
    val current = _attachments.value
    if (current.isEmpty()) _conversationAttachments.remove(key)
    else _conversationAttachments[key] = current
}


internal fun ChatViewModel.restoreAttachmentsFor(conversationId: String?) {
    attachmentFocusVersion++
    attachmentPreparations = 0
    _isUploadingAttachment.value = false
    val restored = attachmentScopeKey(conversationId)?.let { _conversationAttachments.remove(it) }.orEmpty()
    _attachments.value = restored
}


internal fun ChatViewModel.attachmentFocus(): Pair<String?, Long> = store.currentConversation.value?.id to attachmentFocusVersion


internal fun ChatViewModel.notifyAttachmentFocusChanged() {
    com.agclio.ui.components.AppToastHelper.showToast(
        "会话已切换，未完成的附件准备已取消，请在目标会话中重新选择。",
        com.agclio.ui.components.ChatToastType.INFO
    )
}


internal suspend fun ChatViewModel.prepareAttachments(focus: Pair<String?, Long>, block: suspend () -> Unit) {
    if (attachmentFocus() != focus) return
    attachmentPreparations++
    _isUploadingAttachment.value = true
    try {
        block()
    } finally {
        if (attachmentFocusVersion == focus.second) {
            attachmentPreparations--
            _isUploadingAttachment.value = attachmentPreparations > 0
        }
    }
}

// Uploads may finish after the user has switched away from the owning conversation.

internal fun ChatViewModel.updatePreparedAttachment(id: String, transform: (ChatAttachment) -> ChatAttachment?) {
    fun update(list: List<ChatAttachment>): List<ChatAttachment> =
        if (list.any { it.id == id }) list.mapNotNull { if (it.id == id) transform(it) else it } else list
    _attachments.update(::update)
    for ((conversationId, list) in _conversationAttachments) {
        val updated = update(list)
        if (updated !== list) {
            if (updated.isEmpty()) _conversationAttachments.remove(conversationId)
            else _conversationAttachments[conversationId] = updated
        }
    }
}

/**
 * Android's picker. An image becomes a shrunk copy the model sees directly; any other file is streamed (never read
 * into memory) to the bridge machine and the agent gets its path there.
 */

internal fun ChatViewModel.addAttachmentsFromUrisImpl(
    uris: List<android.net.Uri>, context: android.content.Context,
    sameDestination: () -> Boolean = { true },
) {
    if (uris.isEmpty()) return
    val appContext = context.applicationContext
    val focus = attachmentFocus()
    viewModelScope.launch {
        prepareAttachments(focus) {
            // Each URI publishes its own completed chips (or the copy placeholder)
            // before processing the next URI, so local and streamed entries cannot
            // overtake one another. Upload receipts still update in place by ID.
            for (uri in uris) {
                if (attachmentFocus() != focus || !sameDestination()) break
                addFromUri(uri, appContext, focus, sameDestination)
            }
            if (attachmentFocus() != focus || !sameDestination()) notifyAttachmentFocusChanged()
        }
    }
}


internal fun ChatViewModel.newAttachmentId() = "att_${UUID.randomUUID()}"


internal suspend fun ChatViewModel.addFromUri(uri: android.net.Uri, context: android.content.Context, focus: Pair<String?, Long>,
    sameDestination: () -> Boolean = { true },
) {
    var fileName = "attachment_${System.currentTimeMillis()}"
    try {
        val contentResolver = context.contentResolver
        var fileSize = 0L
        val mimeType = withContext(Dispatchers.IO) {
            contentResolver.query(uri, null, null, null, null)?.use {
                if (it.moveToFirst()) {
                    val nameIndex = it.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    val sizeIndex = it.getColumnIndex(android.provider.OpenableColumns.SIZE)
                    if (nameIndex >= 0) fileName = it.getString(nameIndex) ?: fileName
                    if (sizeIndex >= 0 && !it.isNull(sizeIndex)) fileSize = it.getLong(sizeIndex)
                }
            }
            val ext = fileName.substringAfterLast('.', "").lowercase()
            contentResolver.getType(uri)
                ?: android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                ?: "application/octet-stream"
        }

        if (attachmentFocus() != focus || !sameDestination()) return

        if (mimeType.startsWith("image/")) {
            val shrunkList = withContext(Dispatchers.IO) {
                com.agclio.data.files.ImageShrinker.fromUriBatch(context, uri, mimeType, fileSize)
            }
            if (attachmentFocus() != focus || !sameDestination()) return
            if (shrunkList.isNotEmpty()) {
                // Use negotiated native image input; stage only when capability is unavailable.
                if (isAcpActive && focus.first == null) {
                    val encodedList = withContext(Dispatchers.IO) {
                        shrunkList.map { android.util.Base64.encodeToString(it.bytes, android.util.Base64.NO_WRAP) }
                    }
                    if (attachmentFocus() != focus || !sameDestination()) return
                    val tiled = shrunkList.size > 1
                    shrunkList.forEachIndexed { idx, shrunk ->
                        val itemName = com.agclio.data.files.ImageShrinker.nameForTile(fileName, shrunk, idx, shrunkList.size)
                        val itemSize = if (tiled) shrunk.bytes.size.toLong() else fileSize
                        startCopy(
                            uri = uri,
                            context = context,
                            fileName = itemName,
                            fileSize = itemSize,
                            mimeType = shrunk.mimeType,
                            image = shrunk,
                            imageBase64 = encodedList[idx],
                            bytesOverride = if (tiled) shrunk.bytes else null,
                        )
                    }
                    return
                }
                val savedList = withContext(Dispatchers.IO) {
                    val tiled = shrunkList.size > 1
                    shrunkList.mapIndexed { idx, shrunk ->
                        val itemName = com.agclio.data.files.ImageShrinker.nameForTile(fileName, shrunk, idx, shrunkList.size)
                        val attachment = ChatAttachment(
                            id = newAttachmentId(),
                            name = itemName,
                            path = "",
                            isImage = true,
                            localUri = if (tiled) null else uri.toString(),
                            size = shrunk.bytes.size.toLong(),
                            mimeType = shrunk.mimeType,
                            base64 = android.util.Base64.encodeToString(shrunk.bytes, android.util.Base64.NO_WRAP)
                        )
                        val stream = if (tiled) shrunk.bytes.inputStream()
                            else contentResolver.openInputStream(uri) ?: error("无法读取原始图片。")
                        com.agclio.data.files.AttachedFiles.saveLocal(context, attachment, stream, if (tiled) itemName else fileName)
                    }
                }
                if (attachmentFocus() == focus && sameDestination()) {
                    _attachments.update { it + savedList }
                } else {
                    withContext(Dispatchers.IO) {
                        savedList.forEach { com.agclio.data.files.AttachedFiles.discardLocal(context, it) }
                    }
                }
                return
            }
            // an image Android cannot decode (e.g. multi-page TIFF) goes to the agent as a file
        }
        val isDshActive = !isAcpActive &&
            (store.currentConversation.value?.agent ?: newChatAgent.value) == AgentKind.DSH
        if (isDshActive) {
            val limit = 50L * 1024 * 1024
            val agentLabel = com.agclio.domain.model.AgentNames.chat(com.agclio.domain.model.AgentKind.DSH)
            require(fileSize <= limit) { "$agentLabel 文件不能超过 50 MB：$fileName" }
            val attachment = ChatAttachment(id = newAttachmentId(), name = fileName, path = "",
                size = fileSize, mimeType = mimeType)
            val saved = withContext(Dispatchers.IO) {
                com.agclio.data.files.AttachedFiles.saveLocal(context, attachment,
                    contentResolver.openInputStream(uri) ?: error("无法读取附件。"), maxBytes = limit)
            }
            if (attachmentFocus() == focus && sameDestination()) {
                _attachments.update { it + saved }
            } else {
                withContext(Dispatchers.IO) { com.agclio.data.files.AttachedFiles.discardLocal(context, saved) }
            }
            return
        }
        val origin = currentSendOrigin()
        // DSH staged copies are handled above; the other native routes accept small text.
        val directText = !origin.cloud &&
            com.agclio.data.files.AttachedFiles.isInlineTextMime(mimeType) &&
            if (isAcpActive) origin.conversationId != null
            else origin.agent != null
        if (directText && fileSize <= com.agclio.data.files.AttachedFiles.INLINE_TEXT_BYTES) {
            val bytes = withContext(Dispatchers.IO) {
                contentResolver.openInputStream(uri)?.use { com.agclio.data.files.AttachedFiles.readInlineText(it) }
            }
            if (attachmentFocus() != focus || !sameDestination()) return
            // Other chips can finish while this URI is being read. They do not change
            // the destination or make this independently selected file stale.
            if (bytes != null && origin.matchesSendOwner(currentSendOrigin()) &&
                inlineTextAttachmentFits(_attachments.value, bytes.size)) {
                val saved = withContext(Dispatchers.IO) {
                    val attachment = ChatAttachment(
                        id = newAttachmentId(), name = fileName, path = "",
                        size = bytes.size.toLong(), mimeType = mimeType,
                        base64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
                    )
                    com.agclio.data.files.AttachedFiles.saveLocal(context, attachment, bytes.inputStream())
                }
                fun stillOwnsPick() = attachmentFocus() == focus && sameDestination() &&
                    origin.matchesSendOwner(currentSendOrigin())
                if (stillOwnsPick() && inlineTextAttachmentFits(_attachments.value, bytes.size)) {
                    // Main-dispatcher check and publication are contiguous. Another
                    // attachment may have consumed the budget while saveLocal ran in IO.
                    _attachments.update { it + saved }
                } else {
                    withContext(Dispatchers.IO) { com.agclio.data.files.AttachedFiles.discardLocal(context, saved) }
                    if (stillOwnsPick()) {
                        // Do not drop the user's selected file: use the existing
                        // referenced-file upload with the bytes already read.
                        startCopy(uri, context, fileName, bytes.size.toLong(), mimeType, bytesOverride = bytes)
                    }
                }
                return
            }
            if (!origin.matchesSendOwner(currentSendOrigin())) return
        }
        val budget = com.agclio.data.files.AttachedFiles.nativeMediaInlineBudget(
            _attachments.value
        )
        if (com.agclio.data.files.AttachedFiles.isNativeMediaMime(mimeType) && fileSize <= minOf(budget, com.agclio.data.files.AttachedFiles.NATIVE_MEDIA_INLINE_BYTES) && budget > 0) {
            val media = withContext(Dispatchers.IO) {
                try {
                    contentResolver.openInputStream(uri)?.use {
                        com.agclio.data.files.AttachedFiles.readInlineNativeMedia(it, mimeType, budget)
                    }?.let { bytes -> bytes to android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP) }
                } catch (_: java.io.IOException) {
                    null // The existing file upload remains the authoritative reference.
                } catch (_: SecurityException) {
                    null
                }
            }
            if (attachmentFocus() != focus || !sameDestination()) return
            if (media != null) {
                // Upload exactly the bytes supplied as the native media payload.
                startCopy(uri, context, fileName, media.first.size.toLong(), mimeType,
                    bytesOverride = media.first, mediaBase64 = media.second)
                return
            }
        }
        startCopy(uri, context, fileName, fileSize, mimeType)
    } catch (t: Throwable) {
        if (t is kotlinx.coroutines.CancellationException) throw t
        Log.e("ChatViewModel", "Failed to add attachment from uri $uri: ${t.message}")
        com.agclio.ui.components.AppToastHelper.showToast(
            getApplication<Application>().getString(R.string.main_ui_could_not_attach, fileName, t.message?.takeIf { it.isNotBlank() } ?: getApplication<Application>().getString(R.string.main_ui_unknown_error)),
            com.agclio.ui.components.ChatToastType.ERROR
        )
    }
}

/** Streams a picked file to [AttachedFiles.UPLOADS_DIR] on the bridge machine; its chip shows the progress. */

internal fun ChatViewModel.startCopy(uri: android.net.Uri, context: android.content.Context, fileName: String, fileSize: Long, mimeType: String,
    image: com.agclio.data.files.ImageShrinker.Shrunk? = null,
    imageBase64: String? = null,
    bytesOverride: ByteArray? = null,
    mediaBase64: String? = null) {
    val id = newAttachmentId()
    val connection = com.agclio.data.local.RustPublicServices.editorConnectionScope()
    val folder = com.agclio.data.files.AttachedFiles.newUploadFolder(
        UUID.randomUUID().toString().replace("-", "").take(16), currentSendOrigin().localRuntimeId)
    if (connection != com.agclio.data.local.RustPublicServices.editorConnectionScope())
        throw java.io.IOException("附件所属连接已切换，请重新选择。")
    val sharedUpload = !folder.startsWith(com.agclio.data.files.AttachedFiles.UPLOADS_DIR + "/")
    val safeName = fileName.map { c -> if (c == '/' || c == '\\' || c == '\u0060' || c.isISOControl()) '_' else c }
        .joinToString("").trim().take(80).let { if (it.isBlank() || it == "." || it == "..") "attachment" else it }
    val copyAtt = ChatAttachment(
        id = id,
        name = fileName,
        path = "",
        localUri = if (bytesOverride != null && mediaBase64 == null) null else uri.toString(),
        size = fileSize,
        mimeType = image?.mimeType ?: mimeType,
        isImage = image != null,
        base64 = mediaBase64 ?: imageBase64 ?: image?.let { android.util.Base64.encodeToString(it.bytes, android.util.Base64.NO_WRAP) },
        reference = true
    )
    _attachments.update { it + copyAtt }
    uploadFolders[id] = folder to connection
    _attachmentProgress.update { it + (id to if (fileSize > 0L) 0f else -1f) }
    val job = viewModelScope.launch {
        suspend fun cleanupFailedUpload(reason: String?) {
            updatePreparedAttachment(id) { null }
            uploadFolders.remove(id)?.let { (dir, scope) ->
                runCatching { com.agclio.data.files.FileExplorerApi.deleteScoped(listOf(dir), scope) }
            }
            com.agclio.ui.components.AppToastHelper.showToast(
                context.getString(
                    R.string.main_ui_could_not_copy_to_the_agent_s,
                    fileName,
                    reason?.takeIf { it.isNotBlank() } ?: context.getString(R.string.main_ui_unknown_error)
                ),
                com.agclio.ui.components.ChatToastType.ERROR
            )
        }
        try {
            var sentTotal = 0L
            var lastPercent = -1
            val result = com.agclio.data.files.FileExplorerApi.uploadScoped(
                input = { bytesOverride?.inputStream() ?: context.contentResolver.openInputStream(uri) ?: throw java.io.IOException("无法读取该文件") },
                length = -1,
                targetPath = "$folder/$safeName",
                conflict = if (sharedUpload) "fail" else "rename",
                scope = connection,
                marker = null
            ) { sent ->
                sentTotal = sent
                if (fileSize > 0) {
                    val percent = (sent * 100 / fileSize).toInt().coerceIn(0, 100)
                    if (percent != lastPercent) {
                        lastPercent = percent
                        _attachmentProgress.update { m -> if (id in m) m + (id to percent / 100f) else m }
                    }
                }
            }
            // Rust returns its host path; the prompt must contain the
            // selected runtime's path. Reserved uploads use conflict=fail.
            val path = result.path?.let { if (sharedUpload) "$folder/$safeName" else it }
            if (result.ok && !path.isNullOrBlank() &&
                connection == com.agclio.data.local.RustPublicServices.editorConnectionScope()) {
                com.agclio.data.files.AttachedFiles.uploadFolderOf(path)?.let { actual ->
                    uploadFolders.computeIfPresent(id) { _, _ -> actual to connection }
                }
                val size = sentTotal
                updatePreparedAttachment(id) { it.copy(path = path, size = size) }
            } else if (isActive) {
                cleanupFailedUpload(result.error)
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (isActive) cleanupFailedUpload(failure.message)
        }
    }
    uploadJobs[id] = job
    job.invokeOnCompletion {
        uploadJobs.remove(id)
        _attachmentProgress.update { it - id }
    }
}

/**
 * Files picked in the app's Files screen: they are already on the agent's machine, so nothing is copied and the
 * agent opens the originals. An image also goes to the model as a shrunk copy, so the model sees it right away.
 */

internal fun ChatViewModel.addExplorerFilesImpl(entries: List<com.agclio.data.files.ExplorerEntry>) {
    val files = entries.filter { !it.isDir }
    if (files.isEmpty()) return
    val focus = attachmentFocus()
    viewModelScope.launch {
        prepareAttachments(focus) {
            val batch = mutableListOf<ChatAttachment>()
            val existingPaths = _attachments.value.filter { it.reference }.mapTo(hashSetOf()) { it.path }
            for (e in files) {
                if (attachmentFocus() != focus) break
                if (!existingPaths.add(e.path)) continue
                val mime = com.agclio.data.files.AttachedFiles.mimeOf(e.name)
                var att = ChatAttachment(
                    id = newAttachmentId(),
                    name = e.name,
                    path = e.path,
                    size = e.size,
                    mimeType = mime,
                    url = com.agclio.data.files.FileExplorerApi.rawUrl(e.path),
                    reference = true
                )
                if (mime.startsWith("image/")) {
                    val shrunkList = try {
                        shrinkBridgeImageBatch(e, mime)
                    } catch (t: Throwable) {
                        if (t is kotlinx.coroutines.CancellationException) throw t
                        Log.w("ChatViewModel", "Could not prepare ${e.path} as an image: ${t.message}")
                        emptyList()
                    }
                    if (shrunkList.size == 1) {
                        val shrunk = shrunkList[0]
                        val encoded = withContext(Dispatchers.IO) {
                            android.util.Base64.encodeToString(shrunk.bytes, android.util.Base64.NO_WRAP)
                        }
                        att = att.copy(isImage = true, mimeType = shrunk.mimeType, base64 = encoded)
                    } else if (shrunkList.size > 1) {
                        val encodedList = withContext(Dispatchers.IO) {
                            shrunkList.map { android.util.Base64.encodeToString(it.bytes, android.util.Base64.NO_WRAP) }
                        }
                        if (attachmentFocus() != focus) break
                        shrunkList.forEachIndexed { idx, tile ->
                            val tileName = com.agclio.data.files.ImageShrinker.nameForTile(e.name, tile, idx, shrunkList.size)
                            if (idx == 0) {
                                // Keep a single bridge-file reference with its original size; clear rawUrl so preview shows this tile.
                                batch.add(
                                    att.copy(
                                        name = tileName,
                                        url = null,
                                        isImage = true,
                                        mimeType = tile.mimeType,
                                        base64 = encodedList[idx],
                                    )
                                )
                            } else {
                                batch.add(
                                    ChatAttachment(
                                        id = newAttachmentId(),
                                        name = tileName,
                                        path = "",
                                        isImage = true,
                                        size = tile.bytes.size.toLong(),
                                        mimeType = tile.mimeType,
                                        base64 = encodedList[idx],
                                        reference = false,
                                    )
                                )
                            }
                        }
                        continue
                    }
                }
                if (attachmentFocus() != focus) break
                batch.add(att)
            }
            if (batch.isNotEmpty() && attachmentFocus() == focus) {
                _attachments.update { it + batch }
            }
            if (attachmentFocus() != focus) notifyAttachmentFocusChanged()
        }
    }
}


/** The shrunk copy of an image on the bridge machine: read in place when this phone can, else downloaded (streamed) first. */
internal suspend fun ChatViewModel.shrinkBridgeImageBatch(e: com.agclio.data.files.ExplorerEntry, mime: String): List<com.agclio.data.files.ImageShrinker.Shrunk> =
    withContext(Dispatchers.IO) {
        val api = com.agclio.data.files.FileExplorerApi
        if (api.isLocallyReadable(e.path)) return@withContext com.agclio.data.files.ImageShrinker.fromFileBatch(java.io.File(e.path), mime)
        if (e.size > ChatViewModel.MAX_IMAGE_DOWNLOAD_BYTES) return@withContext emptyList()
        val dir = java.io.File(getApplication<Application>().cacheDir, "attach-images").apply { mkdirs() }
        val tmp = java.io.File(dir, UUID.randomUUID().toString())
        try {
            if (!api.download(e.path, tmp).ok) emptyList() else com.agclio.data.files.ImageShrinker.fromFileBatch(tmp, mime)
        } finally {
            tmp.delete()
        }
    }

/** Editing a sent message puts its files back as chips. */

internal fun ChatViewModel.restoreAttachedFiles(raw: String) {
    val refs = com.agclio.data.files.AttachedFiles.parse(raw)
    if (refs.isEmpty()) return
    addExplorerFiles(refs.map { com.agclio.data.files.ExplorerEntry(name = it.path.trimEnd('/').substringAfterLast('/'), path = it.path, isDir = false, size = it.size) })
}

/** The text of a sent message as the user typed it (no hidden instructions, no file list). */

internal fun ChatViewModel.editableText(raw: String): String =
    PromptExpansion.collapse(com.agclio.data.files.AttachedFiles.extract(raw, "edit").first)


/** Release only the chips whose native or durable queue receipt has taken ownership. */
internal fun ChatViewModel.finishDirectSubmission(origin: ChatViewModel.SendOrigin, boundId: String?, sourceAgent: String) {
    val sentIds = origin.attachmentIds
    if (sentIds.isEmpty()) return
    val now = currentSendOrigin()
    val id = now.conversationId ?: "new"
    val ownerScope = when (now.conversationId) {
        origin.conversationId -> pendingInputScope(origin, id, sourceAgent)
        boundId -> pendingInputScope(origin.copy(draftSessionId = null, pendingIsDraft = false), id, sourceAgent)
        else -> null
    }
    if (ownerScope != null && ownerScope == pendingInputScope(now, id, newChatAgent.value.name)) {
        _attachments.update { it.filterNot { attachment -> attachment.id in sentIds } }
    }
    // A receipt may arrive after navigation. The parked draft uses its original/native ID;
    // consume only the frozen chip IDs, leaving other drafts and subsequent picks alone.
    for (ownerId in listOfNotNull(origin.conversationId, boundId).distinct()) {
        val ownerKey = attachmentScopeKey(ownerId) ?: ownerId
        _conversationAttachments.computeIfPresent(ownerKey) { _, parked ->
            parked.filterNot { it.id in sentIds }.takeIf { it.isNotEmpty() }
        }
    }
    uploadFolders.keys.removeAll(sentIds)
    releaseAttachments(sentIds)
}

internal fun ChatViewModel.removeAttachmentImpl(attachmentId: String) {
    if (attachmentId in reservedAttachmentIds.value) return
    val target = _attachments.value.find { it.id == attachmentId }
    _attachments.value = _attachments.value.filter { it.id != attachmentId }
    if (target != null) discardAttachment(target)
}

/**
 * An attachment removed before it was sent: its copy stops and what the app made for it is deleted. A file the user
 * picked in Files is their own and is never touched.
 */

internal fun ChatViewModel.discardAttachment(target: ChatAttachment) {
    if (target.id in reservedAttachmentIds.value) return
    val job = uploadJobs.remove(target.id)
    job?.cancel()
    if (!target.localUri.isNullOrBlank()) viewModelScope.launch(Dispatchers.IO) {
        com.agclio.data.files.AttachedFiles.discardLocal(getApplication(), target)
    }
    if (target.reference) {
        val (folder, connection) = uploadFolders.remove(target.id) ?: return
        val delete: () -> Unit = { viewModelScope.launch(Dispatchers.IO) {
            com.agclio.data.files.FileExplorerApi.deleteScoped(listOf(folder), connection)
        } }
        // a running copy is removed once it has stopped (the bridge drops the partial file itself)
        if (job != null) job.invokeOnCompletion { delete() } else delete()
        return
    }
    if (target.path.isNotBlank() && !target.path.startsWith("content://") && !target.path.startsWith("/data/")) {
        viewModelScope.launch(Dispatchers.IO) {
            agyHubClient.deleteMediaArtifact(target.path)
        }
    }
}
