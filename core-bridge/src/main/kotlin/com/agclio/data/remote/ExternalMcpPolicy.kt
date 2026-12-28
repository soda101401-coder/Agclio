package com.agclio.data.remote

import java.util.ArrayDeque

/** Risk tier assigned to every tool exposed by [ExternalMcpGateway]. */
enum class ExternalMcpTier {
    READ_ONLY,
    AGENT_DRIVE,
    PHONE_READ,
    PHONE_ACT,
    APP_FUNCTIONS
}

/** Final outcome recorded for an incoming external MCP tool call. */
enum class ExternalMcpDecision {
    ALLOWED,
    DENIED,
    RATE_LIMITED,
    TIMEOUT,
    ERROR
}

/** Single entry in the bounded in-memory MCP audit ring buffer. */
data class ExternalMcpAuditEntry(
    val timestampMs: Long,
    val remoteIp: String,
    val tool: String,
    val tier: ExternalMcpTier,
    val decision: ExternalMcpDecision,
    val durationMs: Long,
    val summary: String = "",
    val sequence: Long = 0
)

/**
 * Tool classification and 200-entry thread-safe audit ring buffer for [ExternalMcpGateway].
 */
object ExternalMcpPolicy {
    private val phoneReadTools = setOf(
        "android_get_ui_tree",
        "android_screenshot",
        "android_get_status",
        "android_list_apps",
        "android_wait_for"
    )

    fun classifyTool(toolName: String): ExternalMcpTier = when {
        toolName == "agclio_run_agent" || toolName == "agclio_stop_session" -> ExternalMcpTier.AGENT_DRIVE
        toolName == "app_functions_list" -> ExternalMcpTier.READ_ONLY
        toolName == "app_functions_execute" -> ExternalMcpTier.APP_FUNCTIONS
        toolName in phoneReadTools -> ExternalMcpTier.PHONE_READ
        toolName.startsWith("android_") -> ExternalMcpTier.PHONE_ACT
        else -> ExternalMcpTier.READ_ONLY
    }

    /**
     * Determines whether a tool call requires an interactive Android notification approval
     * (unless covered by an active 10-minute same-tier grant).
     */
    fun requiresRuntimeApproval(tier: ExternalMcpTier, isRemoteLanClient: Boolean): Boolean = when (tier) {
        ExternalMcpTier.READ_ONLY -> false
        ExternalMcpTier.PHONE_READ -> isRemoteLanClient
        ExternalMcpTier.AGENT_DRIVE,
        ExternalMcpTier.PHONE_ACT,
        ExternalMcpTier.APP_FUNCTIONS -> true
    }
}

/** Bounded thread-safe ring buffer holding the most recent MCP calls (newest first). */
class ExternalMcpAuditLog(private val capacity: Int = DEFAULT_CAPACITY) {
    private val entries = ArrayDeque<ExternalMcpAuditEntry>(capacity)
    private var nextSequence = 0L

    @Synchronized
    fun record(entry: ExternalMcpAuditEntry) {
        if (entries.size >= capacity) {
            entries.removeFirst()
        }
        entries.addLast(entry.copy(sequence = ++nextSequence))
    }

    @Synchronized
    fun snapshot(): List<ExternalMcpAuditEntry> = entries.toList().asReversed()

    @Synchronized
    fun clear() {
        entries.clear()
    }

    companion object {
        const val DEFAULT_CAPACITY = 200
    }
}
