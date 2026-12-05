package ai.antigem.data.agent

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import ai.antigem.data.agent.openai.SiwcException
import ai.antigem.data.agent.openai.SiwcInputLimits
import ai.antigem.data.files.ImageShrinker
import ai.antigem.data.files.AttachedFiles
import ai.antigem.domain.model.ChatAttachment
import java.util.Base64

internal fun prepareSiwcAttachment(context: Context, uri: Uri): ChatAttachment {
    val resolver = context.contentResolver
    var name = "attachment"
    var size = -1L
    resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use {
        if (it.moveToFirst()) {
            val nameIndex = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            val sizeIndex = it.getColumnIndex(OpenableColumns.SIZE)
            if (nameIndex >= 0 && !it.isNull(nameIndex)) name = it.getString(nameIndex)
            if (sizeIndex >= 0 && !it.isNull(sizeIndex)) size = it.getLong(sizeIndex)
        }
    }
    name = name.substringAfterLast('/').substringAfterLast('\\').replace("\u0000", "").take(180)
    val mime = resolver.getType(uri).orEmpty().lowercase()
    if (mime.startsWith("image/")) {
        // Copy the selected original once. Both the preview and the submitted payload then
        // come from the same durable bytes, even if the external provider revokes access.
        val original = AttachedFiles.saveLocal(context,
            ChatAttachment(id = "att_${java.util.UUID.randomUUID()}", name = name,
                path = "", isImage = true, mimeType = mime, size = size),
            resolver.openInputStream(uri) ?: throw SiwcException("attachment_read_failed"), name)
        try {
            // Keep the existing scaled-decoder behavior, including animated-image conversion.
            val shrunk = ImageShrinker.fromUri(context, Uri.parse(requireNotNull(original.localUri)), mime, -1L)
                ?: throw SiwcException("unsupported_attachment")
            if (shrunk.bytes.isEmpty() || shrunk.bytes.size > SiwcInputLimits.MAX_ATTACHMENT_BYTES)
                throw SiwcException("attachment_too_large")
            return original.copy(name = ImageShrinker.nameFor(name, shrunk),
                size = shrunk.bytes.size.toLong(), mimeType = shrunk.mimeType,
                base64 = Base64.getEncoder().encodeToString(shrunk.bytes))
        } catch (failure: Throwable) {
            AttachedFiles.discardLocal(context, original)
            throw failure
        }
    }
    val type = SiwcInputLimits.documentMime(name) ?: throw SiwcException("unsupported_attachment")
    if (size > SiwcInputLimits.MAX_ATTACHMENT_BYTES) throw SiwcException("attachment_too_large")
    val bytes = resolver.openInputStream(uri)?.use { it.readNBytes(SiwcInputLimits.MAX_ATTACHMENT_BYTES + 1) }
        ?: throw SiwcException("attachment_read_failed")
    if (bytes.isEmpty() || bytes.size > SiwcInputLimits.MAX_ATTACHMENT_BYTES)
        throw SiwcException("attachment_too_large")
    val attachment = ChatAttachment(id = "att_${java.util.UUID.randomUUID()}",
        name = name, path = "", size = bytes.size.toLong(),
        mimeType = type, base64 = Base64.getEncoder().encodeToString(bytes))
    return AttachedFiles.saveLocal(context, attachment, bytes.inputStream())
}
