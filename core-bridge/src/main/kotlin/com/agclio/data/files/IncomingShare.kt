package com.agclio.data.files

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.regex.Pattern

/** One file (or a shared piece of text) another app sent to AntiGem. */
data class IncomingItem(
    val uri: Uri?,
    val name: String,
    val mime: String,
    val size: Long,
    /** Set for plain text shared without a file (e.g. code copied from a chat app). */
    val text: String? = null
) {
    val kind: FileKind get() = if (text != null) FileKinds.of(name).takeIf { it.isTextual } ?: FileKind.TEXT else FileKinds.of(name).let {
        // a name without a known extension but a text MIME type is still text
        if (it == FileKind.BINARY && (mime.startsWith("text/") || mime.contains("json") || mime.contains("xml") || mime.contains("javascript"))) FileKind.TEXT else it
    }
}

/** Files shared to the app wait here until the user decides what to do with them (open in the IDE, save to a folder). */
object IncomingShare {
    // Consume a blank run once even when it is not followed by a code prefix.
    private val textCodeBoundary = Pattern.compile(
        """(?:^|\n)\s*+(fun |def |class |import |#include|function |const |let |package |public |<\?php|<html)?"""
    )

    private val deliveryScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val deliveryOrder = Mutex()

    private val batches = IncomingShareQueue()
    val pending: StateFlow<IncomingShareBatch?> = batches.pending

    fun consume(batchId: String) = batches.consume(batchId)

    /** Resolve providers off-main, without reordering deliveries or tying them to Activity recreation. */
    fun receive(context: Context, intent: Intent?, openConversation: (Uri) -> Unit) {
        val action = intent?.action
        if (intent == null || (action != Intent.ACTION_VIEW && action != Intent.ACTION_SEND &&
                action != Intent.ACTION_SEND_MULTIPLE)) return
        // Links (OAuth callbacks, web pages) are not files.
        val uris = urisOf(intent).filter { it.scheme == "content" || it.scheme == "file" }
        val text = if (uris.isEmpty() && action == Intent.ACTION_SEND) {
            intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.takeUnless { it.isBlank() }
        } else null
        if (uris.isEmpty() && text == null) return
        val subject = if (text != null) intent.getStringExtra(Intent.EXTRA_SUBJECT) else null
        val mime = intent.type
        val app = context.applicationContext
        deliveryScope.launch {
            deliveryOrder.withLock {
                val (items, archive) = withContext(Dispatchers.IO) {
                    val items = if (text == null) uris.map { describe(app, it, mime) }
                    else listOf(textItem(text, subject))
                    items to items.singleOrNull()?.takeIf { isConversationFile(app, it) }?.uri
                }
                if (archive != null) openConversation(archive)
                else batches.enqueue(items)
            }
        }
    }

    private fun isConversationFile(context: Context, item: IncomingItem): Boolean {
        val uri = item.uri ?: return false
        if (item.name.endsWith(".antigem", ignoreCase = true)) return true
        // An exported trajectory can arrive without the .antigem extension.
        if (item.kind != FileKind.DATA && item.kind != FileKind.TEXT && item.kind != FileKind.BINARY) return false
        val header = try {
            context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use {
                val chars = CharArray(150)
                val read = it.read(chars, 0, chars.size)
                if (read > 0) String(chars, 0, read) else ""
            }.orEmpty()
        } catch (_: Exception) {
            ""
        }
        return header.contains("\"antigem_trajectory\"")
    }

    /** Uris carried by a VIEW / SEND / SEND_MULTIPLE intent. */
    private fun urisOf(intent: Intent): List<Uri> = when (intent.action) {
        Intent.ACTION_VIEW -> listOfNotNull(intent.data)
        Intent.ACTION_SEND -> listOfNotNull(
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        )
        Intent.ACTION_SEND_MULTIPLE -> (
            intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
        ).orEmpty()
        else -> emptyList()
    }

    private fun describe(context: Context, uri: Uri, intentMime: String?): IncomingItem {
        var name: String? = null
        var size = -1L
        if (uri.scheme == "content") {
            runCatching {
                context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        c.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let { name = c.getString(it) }
                        c.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 && !c.isNull(it) }?.let { size = c.getLong(it) }
                    }
                }
            }
        } else if (uri.scheme == "file") {
            uri.path?.let { p -> java.io.File(p).let { f -> name = f.name; if (f.isFile) size = f.length() } }
        }
        val mime = runCatching { context.contentResolver.getType(uri) }.getOrNull() ?: intentMime ?: ""
        val fallbackName = uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "shared-file"
        var finalName = (name ?: fallbackName).replace('/', '_')
        // add an extension from the MIME type when the name has none, so the file opens with the right app later
        if (!finalName.contains('.') && mime.isNotBlank()) {
            android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)?.let { finalName = "$finalName.$it" }
        }
        return IncomingItem(uri, finalName, mime, size)
    }

    private fun looksLikeCode(text: String): Boolean {
        val matches = textCodeBoundary.matcher(text)
        while (matches.find()) {
            if (matches.start(1) >= 0) return true
        }
        return false
    }

    private fun textItem(text: String, subject: String?): IncomingItem {
        val looksLikeCode = looksLikeCode(text)
        val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
        val base = subject?.trim()?.replace(Regex("[^A-Za-z0-9._-]+"), "-")?.trim('-')?.take(40)?.ifBlank { null } ?: "shared-$stamp"
        val name = if (base.contains('.')) base else "$base.${if (looksLikeCode) "txt" else "md"}"
        return IncomingItem(uri = null, name = name, mime = "text/plain", size = text.toByteArray().size.toLong(), text = text)
    }
}

/** Separate deliveries can contain identical files; only the current batch ID can dismiss it. */
data class IncomingShareBatch(val id: String, val items: List<IncomingItem>)

internal class IncomingShareQueue {
    private val waiting = ArrayDeque<IncomingShareBatch>()
    private val _pending = MutableStateFlow<IncomingShareBatch?>(null)
    val pending = _pending.asStateFlow()

    @Synchronized
    fun enqueue(items: List<IncomingItem>) {
        waiting.addLast(IncomingShareBatch(java.util.UUID.randomUUID().toString(), items.toList()))
        _pending.value = waiting.first()
    }

    @Synchronized
    fun consume(batchId: String) {
        if (waiting.firstOrNull()?.id != batchId) return
        waiting.removeFirst()
        _pending.value = waiting.firstOrNull()
    }
}

/** Requests for an open explorer to jump to a folder (e.g. "Show in Files" after saving). Key = explorer state key. */
object ExplorerNav {
    private val _request = MutableStateFlow<Pair<String, String>?>(null)
    val request: StateFlow<Pair<String, String>?> = _request.asStateFlow()

    fun open(stateKey: String, path: String) {
        _request.value = stateKey to path
    }

    fun consume() {
        _request.value = null
    }
}
