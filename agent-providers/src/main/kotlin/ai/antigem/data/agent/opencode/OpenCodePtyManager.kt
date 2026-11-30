package ai.antigem.data.agent.opencode

import kotlinx.serialization.json.*
import java.util.UUID
import ai.antigem.data.local.ExternalPtyTransport
import okhttp3.WebSocket
import okhttp3.WebSocketListener

data class OpenCodePtyInfo(
    val id: String,
    val title: String,
    val cwd: String,
    val running: Boolean,
    val pid: Int,
    val exitCode: Int?
)

/** One location on one existing server generation. No command retries or fallback.
 * Native PTYs are not Agent shell tasks or experimental persistent PTYs. */
class OpenCodePtyManager internal constructor(
    val directory: String,
    val generation: String,
    private val connect: (suspend (String, WebSocketListener) -> WebSocket)? = null,
    private val call: suspend (String, String, JsonObject?) -> JsonElement
) {
    suspend fun list(): List<OpenCodePtyInfo> =
        OpenCodePtyProtocol.list(call("GET", "/pty", null), directory)

    suspend fun create(): OpenCodePtyInfo {
        // The official server chooses its configured shell. Do not add a
        // wrapper, prompt, environment override or alternate executor.
        val title = "Agclio " + UUID.randomUUID().toString().take(8)
        val entry = OpenCodePtyProtocol.single(call("POST", "/pty", buildJsonObject {
            put("title", title)
        }), directory)
        check(entry.title == title) { "Native PTY creation outcome unconfirmed" }
        return entry
    }

    /** Attach only to this exact native PTY. Disposing the renderer never removes it. */
    fun transport(expected: OpenCodePtyInfo): ExternalPtyTransport {
        val connector = checkNotNull(connect)
        return OpenCodePtyAttachment(
            inspect = { inspect(expected) },
            connect = { listener -> connector(OpenCodePtyProtocol.id(expected.id), listener) },
            resizeNative = { rows, cols ->
                val path = checkedPath(expected)
                val result = OpenCodePtyProtocol.single(call("PUT", path, buildJsonObject {
                    put("size", buildJsonObject { put("rows", rows); put("cols", cols) })
                }), directory)
                check(result.id == expected.id && result.pid == expected.pid && result.cwd == expected.cwd)
            }
        )
    }

    suspend fun rename(expected: OpenCodePtyInfo, title: String): OpenCodePtyInfo {
        require(title.isNotBlank() && title.length <= 128 && title.none(Char::isISOControl))
        val path = checkedPath(expected)
        val result = OpenCodePtyProtocol.single(call("PUT", path, buildJsonObject { put("title", title) }), directory)
        check(result.id == expected.id && result.title == title) { "Native PTY update outcome unconfirmed" }
        return result
    }

    suspend fun remove(expected: OpenCodePtyInfo) {
        val path = checkedPath(expected)
        check(call("DELETE", path, null) == JsonNull) { "Native PTY removal outcome unconfirmed" }
    }

    private suspend fun inspect(expected: OpenCodePtyInfo): OpenCodePtyInfo {
        val path = "/pty/" + OpenCodePtyProtocol.id(expected.id)
        val current = OpenCodePtyProtocol.single(call("GET", path, null), directory)
        check(current.id == expected.id && current.pid == expected.pid && current.cwd == expected.cwd) {
            "Native PTY identity changed"
        }
        return current
    }

    private suspend fun checkedPath(expected: OpenCodePtyInfo): String {
        inspect(expected)
        return "/pty/" + OpenCodePtyProtocol.id(expected.id)
    }
}

internal object OpenCodePtyProtocol {
    fun id(value: String): String = value.also { require(it.matches(Regex("pty_[A-Za-z0-9_-]{1,124}"))) }
    private fun JsonElement?.string(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun JsonElement?.int(): Int? = (this as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
    fun directory(value: JsonElement): String =
        ((value as? JsonObject)?.get("location") as? JsonObject)?.get("directory").string()
            ?.takeIf { it.startsWith("/") && '\u0000' !in it } ?: error("Native PTY location missing")

    private fun data(value: JsonElement, directory: String): JsonElement {
        check(directory(value) == directory) { "Native PTY location changed" }
        return (value as JsonObject).getValue("data")
    }

    fun ticket(value: JsonElement, directory: String): String =
        (data(value, directory) as? JsonObject)?.get("ticket").string()
            ?.takeIf { it.isNotBlank() && it.length <= 4096 && it.none(Char::isISOControl) }
            ?: error("Native PTY ticket missing")

    fun single(value: JsonElement, directory: String): OpenCodePtyInfo = info(data(value, directory))
    fun list(value: JsonElement, directory: String): List<OpenCodePtyInfo> {
        val rows = data(value, directory) as? JsonArray ?: error("Native PTY inventory missing")
        require(rows.size <= 1024) { "Native PTY inventory exceeds display limit" }
        val entries = rows.map(::info)
        check(entries.map { it.id }.distinct().size == entries.size) { "Duplicate native PTY identity" }
        return entries
    }

    private fun info(value: JsonElement): OpenCodePtyInfo {
        val row = value as? JsonObject ?: error("Invalid native PTY record")
        val id = id(row["id"].string() ?: error("Missing PTY ID"))
        val title = row["title"].string()?.take(512) ?: error("Missing PTY title")
        val cwd = row["cwd"].string()?.takeIf { it.startsWith("/") && '\u0000' !in it } ?: error("Missing PTY cwd")
        val pid = row["pid"].int()?.takeIf { it >= 0 } ?: error("Missing PTY pid")
        val running = when (row["status"].string()) {
            "running" -> true
            "exited" -> false
            else -> error("Unknown PTY state")
        }
        val exitCode = row["exitCode"].int()?.takeIf { it >= 0 }
        return OpenCodePtyInfo(id, title, cwd, running, pid, exitCode.takeUnless { running })
    }
}
