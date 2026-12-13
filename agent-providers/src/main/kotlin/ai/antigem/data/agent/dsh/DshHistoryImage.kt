package ai.antigem.data.agent.dsh

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The normalized image, not originalDimensions, is what session/attachment validates. */
data class DshHistoryImage(
    val attachmentId: String,
    val mediaType: String?,
    val name: String?,
    val bytes: Long? = null,
    val width: Int? = null,
    val height: Int? = null
) {
    internal val complete get() = mediaType != null && bytes != null && width != null && height != null

    internal fun attachment(): JsonObject = buildJsonObject {
        put("attachmentId", attachmentId)
        mediaType?.takeIf(String::isNotBlank)?.let { put("mediaType", it) }
        name?.takeIf(String::isNotBlank)?.let { put("name", it) }
        if (complete) {
            put("bytes", bytes)
            put("width", width)
            put("height", height)
        }
    }

    internal fun admissible(): Boolean =
        (mediaType == null || mediaType in FORMATS) && (bytes == null || bytes in 1L..MAX_BYTES.toLong()) &&
            (width == null || width in 1..MAX_SIDE) && (height == null || height in 1..MAX_SIDE) &&
            (width == null || height == null || width.toLong() * height <= MAX_PIXELS)

    internal fun matches(size: Int, mime: String?, w: Int, h: Int): Boolean =
        mime != null && copy(bytes = size.toLong(), mediaType = mime, width = w, height = h).admissible() &&
            (bytes == null || size.toLong() == bytes) && (mediaType == null || mediaType == mime) &&
            (width == null || width == w) && (height == null || height == h)

    internal companion object {
        // DSH attachment-local defaults for normalized previews.
        const val MAX_BYTES = 4 * 1024 * 1024
        const val MAX_BASE64 = (MAX_BYTES + 2) / 3 * 4
        private const val MAX_PIXELS = 2048 * 2048
        private const val MAX_SIDE = 8192
        private val FORMATS = setOf("image/png", "image/jpeg", "image/webp", "image/gif")
    }
}
