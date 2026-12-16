package ai.antigem.data.agent.acp

import ai.antigem.data.local.RuntimeEnvironment
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.protocol.acp.AcpClient
import java.io.File
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal fun AcpChatBackend.allowsAgyEmbeddedBlobs(id: String, client: AcpClient): Boolean {
    val record = stateOrNull(id)?.transcript ?: return false
    return record.provider.id == "agy" && !record.conversation.readOnly &&
        !AuthPreferences.isRemoteEndpoint() && !AuthPreferences.currentRemoteMode &&
        client.supportsAgyEmbeddedBlobs &&
        client.capabilities.obj("promptCapabilities")?.get("embeddedContext") == JsonPrimitive(true)
}

/** Maximum total/per-file raw byte size for ACP `EmbeddedResource` binary blobs (PDF / video). */
internal const val MAX_EMBEDDED_BLOB_BYTES: Long = 10L * 1024L * 1024L

internal fun isEmbeddedBlobMime(mime: String?): Boolean {
    val normalized = mime?.trim()?.lowercase() ?: return false
    return normalized == "application/pdf" || normalized.startsWith("video/")
}

internal fun buildEmbeddedBlobResource(
    uri: String,
    mimeType: String,
    base64Blob: String,
): JsonObject = buildJsonObject {
    put("type", "resource")
    put("resource", buildJsonObject {
        put("uri", uri)
        put("mimeType", mimeType)
        put("blob", base64Blob)
    })
}

private fun encodeAttachmentUriSegment(value: String): String =
    java.net.URLEncoder.encode(value, Charsets.UTF_8.name()).replace("+", "%20")

/** Pure encoder for ACP `EmbeddedResource` with `BlobResourceContents` for PDF and video. */
internal fun encodeEmbeddedBlobResource(
    attachment: ChatAttachment,
    file: File?,
    fileUri: String?,
    maxBytes: Long = MAX_EMBEDDED_BLOB_BYTES,
): Pair<JsonObject, Long>? {
    val mime = attachment.mimeType?.trim()?.takeIf { it.isNotBlank() } ?: return null
    if (!isEmbeddedBlobMime(mime) || maxBytes <= 0L) return null
    if (attachment.path.isBlank()) {
        val rawBase64 = attachment.base64?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (rawBase64.length.toLong() > ((maxBytes + 2L) / 3L) * 4L) return null
        val decoded = runCatching { java.util.Base64.getDecoder().decode(rawBase64) }.getOrNull() ?: return null
        if (decoded.size.toLong() > maxBytes) return null
        val uri = fileUri?.takeIf { it.isNotBlank() }
            ?: "attachment://agclio/${encodeAttachmentUriSegment(attachment.id)}/${encodeAttachmentUriSegment(attachment.name)}"
        val normalized = java.util.Base64.getEncoder().encodeToString(decoded)
        return buildEmbeddedBlobResource(uri, mime, normalized) to decoded.size.toLong()
    }
    if (file == null || !file.isFile || !file.canRead()) return null
    if (file.length() > maxBytes) return null
    val uri = fileUri?.takeIf { it.isNotBlank() } ?: return null
    return runCatching {
        val bytes = file.inputStream().use { input ->
            val output = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                require(output.size().toLong() + count <= maxBytes)
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }
        val encoded = java.util.Base64.getEncoder().encodeToString(bytes)
        buildEmbeddedBlobResource(uri, mime, encoded) to bytes.size.toLong()
    }.getOrNull()
}

/** ACP embeddedContext: send user-selected PDF/video files within cap as BlobResourceContents. */
internal fun AcpChatBackend.nativeBlobResource(
    runtime: RuntimeEnvironment,
    attachment: ChatAttachment,
    remaining: Long,
): Pair<JsonObject, Long>? {
    if (!isEmbeddedBlobMime(attachment.mimeType) || remaining <= 0L) return null
    if (attachment.path.isBlank()) {
        return encodeEmbeddedBlobResource(attachment, file = null, fileUri = null, maxBytes = remaining)
    }
    val wirePath = RuntimeEnvironments.projectPathForRuntime(app, runtime, attachment.path)
    if (!wirePath.startsWith("/") || wirePath.startsWith("/@agclio-guest/")) return null
    val file = readableAttachment(runtime, attachment.path) ?: return null
    val fileUri = java.net.URI("file", "", wirePath, null).toASCIIString()
    return encodeEmbeddedBlobResource(attachment, file = file, fileUri = fileUri, maxBytes = remaining)
}
