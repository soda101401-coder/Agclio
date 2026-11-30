package ai.antigem.data.local

import android.os.Bundle
import java.io.Serializable
import java.util.UUID

/** Private, versioned Messenger control plane. Start Intent is the Android
 * foreground lifecycle handoff; it carries the same generation/request ID.
 * No command/output streaming through Binder. */
internal object RuntimeHostProtocol {
    const val VERSION = 2
    const val REGISTER = 1
    const val QUERY = 2
    const val STOP = 3
    const val STOP_ALL = 4
    const val DNS = 5
    const val UNREGISTER = 6
    const val PTY_READ = 7
    const val PTY_WRITE = 8
    const val PTY_RESIZE = 9
    const val MAX_PTY_INPUT = 8192
    const val MAX_PTY_CHUNK = 32768
    const val REPLY = 100
    const val SNAPSHOT = 101
    const val DNS_STATE = 102
    const val START = "ai.antigem.runtime.START"
    const val NOTIFICATION_STOP = "ai.antigem.runtime.STOP"
    const val MAX_COMMAND = 8192
    const val MAX_ACTIVE = 4
    const val MAX_REQUESTS = 256
    const val MAX_TAIL = 4096

    fun validId(id: String?) = id != null && runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false)
    fun envelope(token: String = UUID.randomUUID().toString()) = Bundle().apply {
        putInt("version", VERSION)
        putString("token", token)
    }
}

enum class RuntimeHostKind { COMMAND, ANDROID_PTY, LINUX_PTY, TERMUX, SSH }

enum class RuntimeHostPhase {
    STARTING, RUNNING, STOPPING, EXITED, NONZERO, CANCELLED, FAILED, LOST, UNKNOWN;
    val active get() = this in setOf(STARTING, RUNNING, STOPPING)
}

/** No interpretation of 128+n as signal: stdio exit code alone is ambiguous. */
data class RuntimeHostSession(
    val requestId: String,
    val generation: String,
    val environment: String,
    val executor: String,
    val servicePid: Int,
    val phase: RuntimeHostPhase,
    val executionId: String? = null,
    val exitCode: Int? = null,
    val outputTail: String = "",
    val detail: String? = null,
    val kind: RuntimeHostKind = RuntimeHostKind.COMMAND,
    val rows: Int = 24,
    val cols: Int = 80,
    val startedAt: Long = System.currentTimeMillis()
) : Serializable

data class RuntimeHostSnapshot(
    val generation: String,
    val servicePid: Int,
    val foreground: Boolean,
    val wakeHeld: Boolean,
    val activeCount: Int,
    val sessions: List<RuntimeHostSession>
) : Serializable

/** Never evict accepted IDs within a generation; refuse when full. */
internal class RuntimeHostRequests(private val capacity: Int = RuntimeHostProtocol.MAX_REQUESTS) {
    private val accepted = LinkedHashSet<String>()
    fun claim(id: String): Boolean = accepted.size < capacity && accepted.add(id)
    fun contains(id: String) = id in accepted
}

/** Bounded tail by characters; never accumulate a full transcript or one unbounded line. */
internal class RuntimeHostTail(private val limit: Int = RuntimeHostProtocol.MAX_TAIL) {
    private val value = StringBuilder()
    fun append(text: String) {
        value.append(text.takeLast(limit))
        if (value.length > limit) value.delete(0, value.length - limit)
    }
    override fun toString() = value.toString()
}
