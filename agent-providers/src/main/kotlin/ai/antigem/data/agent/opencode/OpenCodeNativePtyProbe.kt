package ai.antigem.data.agent.opencode

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.util.UUID

enum class OpenCodeNativePtyState { PASSED, EXECUTION_FAILED, UNCONFIRMED }

data class OpenCodeNativePtyReport(
    val generation: String,
    val state: OpenCodeNativePtyState,
    val exitCode: Int? = null,
    val removed: Boolean = false,
    val reason: String? = null
)

/** OpenCode v2 location-scoped native PTY contract; not an Agent tool turn.
 * Fixed, bounded, no-write command. Only remove the uniquely identified fixture. */
internal object OpenCodeNativePtyProbe {
    private const val EXPECTED_EXIT = 23

    fun request(title: String, interactive: Boolean = false): JsonObject = buildJsonObject {
        put("title", title)
        put("command", "/bin/sh")
        val argv = if (interactive) listOf("-c", "exec timeout 25 /bin/sh -c \"${'$'}1\"", "agclio",
            OpenCodeNativePtyTransport.fixture) else listOf("-c", "test -t 0 && test -t 1 && test \"${'$'}(printf agent | cat)\" = agent && exit 23; exit 9")
        put("args", JsonArray(argv.map { JsonPrimitive(it) }))
    }

    fun identity(response: JsonElement, title: String): String? {
        val data = (response as? JsonObject)?.get("data") as? JsonObject ?: return null
        if (data["title"] != JsonPrimitive(title) || data["command"] != JsonPrimitive("/bin/sh")) return null
        val id = (data["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        return id.takeIf { it.length <= 128 && it.matches(Regex("pty_[A-Za-z0-9_-]+")) }
    }

    fun exit(response: JsonElement, id: String, title: String): Int? {
        if (identity(response, title) != id) return null
        val data = (response as JsonObject)["data"] as JsonObject
        if (data["status"] != JsonPrimitive("exited")) return null
        return (data["exitCode"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
    }

    suspend fun inspect(generation: String,
        call: suspend (String, String, JsonObject?) -> JsonElement,
        transport: (suspend (String, String) -> Boolean)? = null): OpenCodeNativePtyReport {
        val title = "agclio-probe-" + UUID.randomUUID()
        var id: String? = null
        var code: Int? = null
        var locationQuery = ""
        var reason: String? = null
        var removed = false
        try {
            val created = call("POST", "/pty", request(title, transport != null))
            id = identity(created, title)
            val owned = id
            if (owned == null) {
                reason = "Native PTY creation outcome unconfirmed; not retried"
            } else {
                val directory = ((created as? JsonObject)?.get("location") as? JsonObject)
                    ?.get("directory")?.let { (it as? JsonPrimitive)?.takeIf { v -> v.isString }?.content }
                    ?.takeIf { it.startsWith("/") && '\u0000' !in it }
                if (directory != null) locationQuery = "?location%5Bdirectory%5D=" +
                    java.net.URLEncoder.encode(directory, "UTF-8")
                if (transport != null && (directory == null || !transport(owned, directory))) {
                    error("Native PTY transport not confirmed")
                }
                val deadline = System.nanoTime() + 8_000_000_000L
                code = exit(created, owned, title)
                while (code == null && System.nanoTime() < deadline) {
                    delay(200)
                    val snapshot = call("GET", "/pty/$owned$locationQuery", null)
                    if (identity(snapshot, title) != owned) {
                        reason = "Native PTY identity changed"
                        id = null // Ownership no longer verified; do not remove another session.
                        break
                    }
                    code = exit(snapshot, owned, title)
                }
                if (code == null && reason == null) reason = "Native PTY exit not confirmed"
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            reason = failure.javaClass.simpleName
        } finally {
            val owned = id
            if (owned != null) withContext(NonCancellable) {
                try {
                    val current = call("GET", "/pty/$owned$locationQuery", null)
                    if (identity(current, title) == owned) {
                        removed = call("DELETE", "/pty/$owned$locationQuery", null) == JsonNull
                    }
                } catch (_: Exception) {
                    // Generation mismatch or lost response: never retry on a replacement server.
                }
            }
        }
        val state = when {
            code == null || !removed -> OpenCodeNativePtyState.UNCONFIRMED
            code == EXPECTED_EXIT -> OpenCodeNativePtyState.PASSED
            else -> OpenCodeNativePtyState.EXECUTION_FAILED
        }
        return OpenCodeNativePtyReport(generation, state, code, removed,
            reason ?: if (id != null && !removed) "Native PTY removal not confirmed" else null)
    }
}
