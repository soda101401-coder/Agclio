package ai.antigem.data.remote

/** Lightweight agent availability record exposed to external local MCP clients. */
data class ExternalMcpAgentInfo(
    val id: String,
    val name: String,
    val ready: Boolean,
    val status: String,
    val isDefault: Boolean
)

/** Lightweight conversation summary exposed by `agclio_list_sessions`. */
data class ExternalMcpSessionSummary(
    val sessionId: String,
    val title: String,
    val agent: String,
    val status: String,
    val updatedAt: Long,
    val preview: String
)

/** Detailed session snapshot exposed by `agclio_get_session`. */
data class ExternalMcpSessionDetail(
    val sessionId: String,
    val title: String,
    val agent: String,
    val status: String,
    val phase: String,
    val latestReply: String? = null,
    val pendingPrompt: String? = null,
    val updatedAt: Long = 0L,
    val error: String? = null
)

/** Result of dispatching a prompt via `agclio_run_agent`. */
data class ExternalMcpRunResult(
    val sessionId: String,
    val agent: String,
    val status: String,
    val reply: String? = null,
    val pendingPrompt: String? = null,
    val error: String? = null
)

/** Result of cancelling an active run via `agclio_stop_session`. */
data class ExternalMcpStopResult(
    val sessionId: String,
    val stopped: Boolean,
    val message: String
)

/**
 * Dependency-inversion bridge between `core-bridge`'s [ExternalMcpGateway] and the app's
 * real Agent execution/conversation layer. Implemented in `:app` and registered on startup.
 */
interface ExternalMcpAgentBridge {
    fun listAgents(): List<ExternalMcpAgentInfo>
    fun listSessions(limit: Int): List<ExternalMcpSessionSummary>
    fun getSession(sessionId: String): ExternalMcpSessionDetail?
    fun runAgent(
        prompt: String,
        agent: String? = null,
        sessionId: String? = null,
        waitSeconds: Int = 10
    ): ExternalMcpRunResult
    fun stopSession(sessionId: String): ExternalMcpStopResult
}
