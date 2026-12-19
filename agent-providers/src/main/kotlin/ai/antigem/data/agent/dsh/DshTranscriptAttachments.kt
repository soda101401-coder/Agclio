package ai.antigem.data.agent.dsh

import ai.antigem.domain.model.ChatAttachment
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

internal fun DshTranscript.extractPartsByType(parts: JsonArray?, targetType: String): String {
    if (parts == null) return ""
    return buildString {
        for (el in parts) {
            val obj = el as? JsonObject ?: continue
            if (obj.str("type") == targetType) {
                obj.str("text")?.takeIf { it.isNotEmpty() }?.let(::append)
            }
        }
    }
}

internal fun DshTranscript.countAttachments(parts: JsonArray?): Int {
    if (parts == null) return 0
    var count = 0
    for (el in parts) {
        val type = (el as? JsonObject)?.str("type")
        if (type == "image" || type == "file") count++
    }
    return count
}

internal fun DshTranscript.extractAttachments(parts: JsonArray?, seq: Int): List<ChatAttachment> {
    if (parts == null) return emptyList()
    val list = ArrayList<ChatAttachment>()
    for ((idx, el) in parts.withIndex()) {
        val obj = el as? JsonObject ?: continue
        when (obj.str("type")) {
            "image" -> {
                val att = (obj["attachment"] as? JsonObject) ?: obj
                val attId = att.str("attachmentId") ?: obj.str("attachmentId") ?: "dsh-img-$seq-$idx"
                val name = (att.str("name") ?: obj.str("name"))?.takeIf { it.isNotBlank() } ?: "image.png"
                val mediaType = att.str("mediaType") ?: obj.str("mediaType") ?: "image/png"
                val cachedPath = resolveCachedImagePath(attId).orEmpty()
                list += ChatAttachment(
                    id = attId,
                    name = name,
                    path = cachedPath,
                    isImage = true,
                    localUri = cachedPath.takeIf { it.isNotBlank() }?.let { "file://$it" },
                    size = att.long("bytes") ?: obj.long("bytes") ?: 0L,
                    mimeType = mediaType,
                    base64 = obj.str("data") ?: att.str("data")
                )
            }
            "file" -> {
                val att = (obj["attachment"] as? JsonObject) ?: obj
                val attId = att.str("attachmentId")
                    ?: obj.str("attachmentId")
                    ?: obj.str("receiptId")
                    ?: "dsh-file-$seq-$idx"
                val name = (att.str("name") ?: obj.str("name"))?.takeIf { it.isNotBlank() } ?: "file"
                list += ChatAttachment(
                    id = attId,
                    name = name,
                    path = "",
                    isImage = false,
                    size = att.long("bytes") ?: obj.long("bytes") ?: 0L,
                    mimeType = att.str("mediaType") ?: obj.str("mediaType")
                )
            }
        }
    }
    return list
}

internal fun DshTranscript.missingImageRefsImpl(): List<DshHistoryImage> {
    val refs = ArrayList<DshHistoryImage>()
    val seen = HashSet<String>()
    for (event in durableEvents.values) {
        if (event.str("type") != "user/message") continue
        val data = (event["data"] as? JsonObject) ?: event
        val parts = (data["content"] as? JsonArray)
            ?: ((data["message"] as? JsonObject)?.get("content") as? JsonArray)
            ?: continue
        for (el in parts) {
            val obj = el as? JsonObject ?: continue
            if (obj.str("type") != "image") continue
            val att = (obj["attachment"] as? JsonObject) ?: obj
            val attId = (att.str("attachmentId") ?: obj.str("attachmentId"))?.takeIf { it.isNotBlank() } ?: continue
            if (!(obj.str("data") ?: att.str("data")).isNullOrBlank()) continue
            if (!resolveCachedImagePath(attId).isNullOrBlank()) continue
            if (seen.add(attId)) {
                refs += DshHistoryImage(
                    attachmentId = attId,
                    mediaType = att.str("mediaType") ?: obj.str("mediaType"),
                    name = att.str("name") ?: obj.str("name"),
                    bytes = att.long("bytes"),
                    width = att.int("width"),
                    height = att.int("height")
                )
            }
        }
    }
    return refs
}
