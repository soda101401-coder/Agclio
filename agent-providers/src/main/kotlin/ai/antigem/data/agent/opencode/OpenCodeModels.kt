package ai.antigem.data.agent.opencode

import ai.antigem.data.agent.safeTranscriptId
import kotlinx.serialization.json.JsonObject
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicLong

/** Whether OpenCode can be used, as the chat screen and the settings show it. */
enum class OpenCodeState(val label: String) {
    CHECKING("检查中…"),
    READY("就绪"),
    NOT_INSTALLED("未安装"),
    DISABLED("服务器上已停用"),
    OUTDATED("需要更新服务器"),
    INACTIVE("未运行"),
    OFFLINE("服务器离线"),
    ERROR("出错");

    /** Sending a message cannot work in this state. */
    val isBlocking get() = this == NOT_INSTALLED || this == DISABLED || this == OUTDATED || this == OFFLINE
}

/** One agent of OpenCode (build, plan, or the user's own). */
data class OpenCodeAgent(
    val id: String,
    val name: String,
    val description: String,
    val modelId: String? = null,
    val modelVariant: String? = null,
)

/** A provider OpenCode knows (built-in integration or a custom one). */
data class OpenCodeProviderInfo(val id: String, val name: String)

/** Minimal namespace preserving `OpenCodeTranscript.Permission`, `Form`, and ID helpers after transcript purge. */
object OpenCodeTranscript {
    data class Permission(
        val id: String,
        val sessionId: String,
        val action: String,
        val resources: List<String>,
        val save: List<String>,
        val toolCallId: String?,
        val messageId: String?,
        val metadata: JsonObject = JsonObject(emptyMap()),
    )

    class Form(
        val id: String,
        val sessionId: String,
        val title: String,
        val fields: List<JsonObject>,
        val metadata: JsonObject = JsonObject(emptyMap()),
    ) {
        val keyByPrompt = HashMap<String, String>()
        var questionKeys: List<String> = emptyList()
        val isQuestion: Boolean get() = metadata.str("kind") == "question"
        val toolCallId: String? get() = metadata.o("tool").str("id")?.takeIf { it.isNotBlank() }
    }

    fun safeId(raw: String): String = safeTranscriptId(raw)
    fun formToolId(formId: String): String = "form_" + safeId(formId)
}

/** Monotonic OpenCode-compatible ID generator (used by [OpenCodeTeamProvider]). */
object OpenCodeIds {
    private val rng = SecureRandom()
    private val lastTimestamp = AtomicLong(0L)
    private val counter = AtomicLong(0L)
    private const val ALPHABET = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"

    fun newId(prefix: String, descending: Boolean = false): String {
        val now = System.currentTimeMillis()
        val prev = lastTimestamp.get()
        val seq = if (now == prev) counter.incrementAndGet() else {
            lastTimestamp.set(now)
            counter.set(1L)
            1L
        }
        val value = (now shl 12) + seq
        val encoded = if (descending) value.inv() else value
        val hex = java.lang.Long.toUnsignedString(encoded, 16).padStart(12, '0').takeLast(12)
        val rand = buildString(14) { repeat(14) { append(ALPHABET[rng.nextInt(ALPHABET.length)]) } }
        return "${prefix}_$hex$rand"
    }
}

internal class OpenCodePromptHttpError(val status: Int, message: String) : IllegalStateException(message)

internal data class OpenCodeTeamEvent(
    val sessionId: String,
    val type: String,
    val data: JsonObject = JsonObject(emptyMap()),
)
