package com.agclio.data.local

import android.os.Bundle
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import java.io.Serializable
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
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
    const val BRIDGE_QUERY = 10
    const val BRIDGE_STOP = 11
    const val BRIDGE_ACTIVITY = 12
    const val BRIDGE_HOST_CALL = 13
    const val BRIDGE_RELEASE_ACTIVITY = 14
    const val EXIT_STOP = 15
    const val BRIDGE_STATE = 103
    const val ADMISSION_TIME = "admissionElapsedMs"
    const val BRIDGE_PAYLOAD_BYTES = 192 * 1024
    const val BRIDGE_START = "com.agclio.runtime.BRIDGE_START"
    const val MAX_PTY_INPUT = 8192
    const val MAX_PTY_CHUNK = 32768
    const val REPLY = 100
    const val SNAPSHOT = 101
    const val DNS_STATE = 102
    const val START = "com.agclio.runtime.START"
    const val NOTIFICATION_STOP = "com.agclio.runtime.STOP"
    const val MAX_COMMAND = 8192
    const val MAX_ACTIVE = 4
    const val MAX_TAIL = 4096

    fun validId(id: String?) = id != null && runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false)
    fun envelope(token: String = UUID.randomUUID().toString()) = Bundle().apply {
        putInt("version", VERSION)
        putString("token", token)
    }
}

enum class RuntimeSharedBridgePhase { IDLE, STARTING, RUNNING, STOPPING, FAILED }

/** System monotonic time; repeated background observations are not new transitions. */
internal fun runtimeBackgroundSince(foreground: Boolean, previous: Long?, now: Long): Long? =
    if (foreground) null else previous ?: now

/** Main-handler admission fence for an explicit stop, not a restriction on later user work. */
internal class RuntimeExitAdmission {
    private var stopping = false
    private var cutoff = -1L
    fun begin(now: Long) {
        stopping = true
        cutoff = maxOf(cutoff, now)
    }
    fun finish() { stopping = false }
    fun permitsStart(issuedAt: Long): Boolean = !stopping && issuedAt > cutoff
}

internal fun runtimeExitBridgeConfirmed(wasActive: Boolean, oldOwner: String?, newOwner: String?,
    phase: RuntimeSharedBridgePhase): Boolean =
    if (wasActive) oldOwner != null && newOwner == oldOwner && phase == RuntimeSharedBridgePhase.IDLE
    else phase == RuntimeSharedBridgePhase.IDLE || phase == RuntimeSharedBridgePhase.FAILED


internal fun runtimeBridgeNeedsWake(
    phase: RuntimeSharedBridgePhase, foreground: Boolean, nativeIdleConfirmed: Boolean,
): Boolean = when (phase) {
    RuntimeSharedBridgePhase.STARTING, RuntimeSharedBridgePhase.STOPPING -> true
    RuntimeSharedBridgePhase.RUNNING -> !foreground && !nativeIdleConfirmed
    RuntimeSharedBridgePhase.IDLE, RuntimeSharedBridgePhase.FAILED -> false
}


/** Private same-UID reattach metadata. The app API session credential is
 * ephemeral; the Bridge's host-control credential never leaves the owner. */
class RuntimeSharedBridgeConnection internal constructor(
    val serviceGeneration: String,
    val ownerRequest: String?,
    val phase: RuntimeSharedBridgePhase,
    val baseUrl: String?,
    val authHeaderName: String?,
    val bridgeGeneration: String?,
    val error: String?,
    val capabilities: List<String>,
    val unixSocketPath: String? = null,
)

/** Binder disconnect (null) is unknown. Keep this predicate identical for
 * both observation and the post-listener retirement check. */
internal fun observedBridgeOwnerExit(expected: RuntimeSharedBridgeConnection?, observed: RuntimeSharedBridgeConnection?): Boolean =
    observed?.let {
        it.serviceGeneration != expected?.serviceGeneration || it.ownerRequest != expected?.ownerRequest ||
            it.phase == RuntimeSharedBridgePhase.IDLE || it.phase == RuntimeSharedBridgePhase.FAILED
    } ?: false

/** Detach only ends the listener; the caller still checks actual owner exit before cleanup. */
internal suspend fun awaitSharedBridgeExit(expected: RuntimeSharedBridgeConnection?,
    owner: StateFlow<RuntimeSharedBridgeConnection?>, detached: StateFlow<Boolean>) {
    combine(owner, detached) { observed, closing -> closing || observedBridgeOwnerExit(expected, observed) }
        .first { it }
}

enum class RuntimeHostKind { COMMAND, ANDROID_PTY, LINUX_PTY, TERMUX, SSH, TERMUX_PTY }

enum class RuntimeHostPhase {
    STARTING, RUNNING, STOPPING, EXITED, NONZERO, CANCELLED, FAILED, LOST, UNKNOWN;
    val active get() = this == STARTING || this == RUNNING || this == STOPPING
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
    val startedAt: Long = System.currentTimeMillis(),
    val packageAction: String? = null,
    val packageName: String? = null,
    val runOwned: Boolean = false,
    val runProfile: String? = null,
    val finishedAt: Long? = null
) : Serializable

data class RuntimeHostSnapshot(
    val generation: String,
    val servicePid: Int,
    val foreground: Boolean,
    val wakeHeld: Boolean,
    val activeCount: Int,
    val sessions: List<RuntimeHostSession>
) : Serializable

/** Deduplicate launches throughout a service generation, independently of active concurrency. */
internal class RuntimeHostRequests {
    private val accepted = HashSet<String>()
    fun claim(id: String): Boolean = accepted.add(id)
    fun contains(id: String) = id in accepted
}

/** Bounded tail by characters; never accumulate a full transcript or one unbounded line. */
internal class RuntimeHostTail(private val limit: Int = RuntimeHostProtocol.MAX_TAIL) {
    init { require(limit > 0) }
    private val value = StringBuilder()
    private val decoder = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPLACE)
        .onUnmappableCharacter(CodingErrorAction.REPLACE)
    private var decoded = CharBuffer.allocate(0)
    private var pending = ByteArray(0)
    private var finished = false

    fun append(text: String) {
        value.append(text)
        trim()
    }

    private fun trim() {
        if (value.length > limit) {
            var cut = value.length - limit
            // Keep the retained suffix on a Unicode code point boundary.
            if (Character.isHighSurrogate(value[cut - 1]) && Character.isLowSurrogate(value[cut])) cut++
            value.delete(0, cut)
        }
    }

    /** Only retain an incomplete UTF-8 sequence between reads, not the full byte stream. */
    fun append(bytes: ByteArray, count: Int) {
        require(count in 0..bytes.size)
        check(!finished)
        val input = if (pending.isEmpty()) {
            ByteBuffer.wrap(bytes, 0, count)
        } else {
            val combined = pending.copyOf(pending.size + count)
            bytes.copyInto(combined, destinationOffset = pending.size, endIndex = count)
            ByteBuffer.wrap(combined)
        }
        decode(input, end = false)
    }

    fun finish() {
        if (finished) return
        finished = true
        decode(ByteBuffer.wrap(pending), end = true)
    }

    private fun decode(input: ByteBuffer, end: Boolean) {
        // UTF-8 never produces more UTF-16 units than the number of input bytes.
        val required = input.remaining().coerceAtLeast(1)
        if (decoded.capacity() < required) decoded = CharBuffer.allocate(required)
        decoded.clear()
        decoder.decode(input, decoded, end).let { check(it.isUnderflow) }
        if (end) decoder.flush(decoded).let { check(it.isUnderflow) }
        pending = ByteArray(input.remaining()).also { input.get(it) }
        value.append(decoded.array(), 0, decoded.position())
        trim()
    }

    override fun toString() = value.toString()
}
