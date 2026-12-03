package ai.antigem.data.agent.opencode

import kotlinx.serialization.json.*
import okio.ByteString

/** Official v2 PTY cursor metadata in NUL-prefixed binary frames. */
internal object OpenCodeNativePtyTransport {
    fun cursor(bytes: ByteString): Long? {
        if (bytes.size < 2 || bytes.size > 1024 || bytes[0] != 0.toByte()) return null
        val obj = runCatching { Json.parseToJsonElement(bytes.substring(1).utf8()) }.getOrNull() as? JsonObject
        return (obj?.get("cursor") as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it >= 0 }
    }
}
