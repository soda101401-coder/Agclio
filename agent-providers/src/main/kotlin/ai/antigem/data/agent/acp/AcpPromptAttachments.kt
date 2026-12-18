package ai.antigem.data.agent.acp

import ai.antigem.data.local.RuntimeEnvironment
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.protocol.acp.AcpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArrayBuilder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal data class PreparedPromptAttachments(
    val prepared: List<ChatAttachment>,
    val embedded: List<JsonObject?>,
)

/** Native prompt content is shared by ordinary sends and in-flight steering. */
internal suspend fun AcpChatBackend.preparePromptAttachments(
    id: String,
    client: AcpClient,
    runtime: RuntimeEnvironment,
    attachments: List<ChatAttachment>,
): PreparedPromptAttachments {
    val allowEmbeddedBlobs = allowsAgyEmbeddedBlobs(id, client)
    val prepared = withContext(Dispatchers.IO) {
        attachments.map { prepareAttachment(runtime, it, client.capabilities, allowEmbeddedBlobs) }
    }
    val embedded = if (client.capabilities.obj("promptCapabilities")?.get("embeddedContext") == JsonPrimitive(true)) {
        withContext(Dispatchers.IO) {
            var remaining = 1024 * 1024
            var remainingBlob = MAX_EMBEDDED_BLOB_BYTES
            // Reserve the existing inline budget for pathless inputs first; referenced files
            // can still be read by the CLI if the remaining embedded budget is exhausted.
            val blocks = MutableList<JsonObject?>(prepared.size) { null }
            for (index in prepared.indices.sortedBy { prepared[it].path.isNotBlank() }) {
                val block = nativeTextResource(runtime, prepared[index], remaining)
                if (block != null) {
                    remaining -= block.second
                    blocks[index] = block.first
                } else if (allowEmbeddedBlobs) {
                    nativeBlobResource(runtime, prepared[index], remainingBlob)?.let { (resource, size) ->
                        blocks[index] = resource
                        remainingBlob -= size
                    }
                }
            }
            blocks
        }
    } else List(prepared.size) { null }
    return PreparedPromptAttachments(prepared, embedded)
}

internal fun AcpChatBackend.addPromptAttachmentBlocks(
    blocks: JsonArrayBuilder,
    client: AcpClient,
    runtime: RuntimeEnvironment,
    prepared: List<ChatAttachment>,
    embedded: List<JsonObject?>,
) {
    val promptCapabilities = client.capabilities.obj("promptCapabilities")
    for ((index, attachment) in prepared.withIndex()) {
        val mime = attachment.mimeType
        val type = when {
            (attachment.isImage || attachment.mimeType?.startsWith("image/") == true) &&
                promptCapabilities?.get("image") == JsonPrimitive(true) -> "image"
            (attachment.isAudio || attachment.mimeType?.startsWith("audio/") == true) &&
                promptCapabilities?.get("audio") == JsonPrimitive(true) -> "audio"
            else -> null
        }
        if (type != null && mime != null && !attachment.base64.isNullOrBlank()) {
            blocks.add(buildJsonObject {
                put("type", type)
                put("mimeType", mime)
                put("data", attachment.base64)
            })
        } else if (embedded[index] != null) {
            blocks.add(checkNotNull(embedded[index]))
        } else if (attachment.path.isNotBlank()) {
            val wirePath = RuntimeEnvironments.projectPathForRuntime(app, runtime, attachment.path)
            // ACP v1 resource links are baseline prompt content.
            if (wirePath.startsWith("/") && !wirePath.startsWith("/@agclio-guest/")) {
                blocks.add(openCodeAcpFileResource(wirePath, attachment.name,
                    if (attachment.isImage) ai.antigem.data.files.AttachedFiles.mimeOf(attachment.path) else mime))
            } else {
                blocks.add(buildJsonObject {
                    put("type", "text")
                    put("text", "附件：${attachment.name} ($wirePath)")
                })
            }
        } else {
            error("无法读取附件：${attachment.name}")
        }
    }
}
