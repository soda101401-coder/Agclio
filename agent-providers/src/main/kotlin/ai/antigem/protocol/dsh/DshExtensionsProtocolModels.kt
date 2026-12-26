package ai.antigem.protocol.dsh

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject

// ── Plugin Manager & Market Models ──────────────────────────────────────────

data class DshPluginBundle(
    val name: String,
    val version: String? = null,
    val title: String? = null,
    val description: String? = null,
    val official: Boolean = false,
    val optional: Boolean = false,
    val installed: Boolean = false,
    val enabled: Boolean = false,
    val removable: Boolean = false,
    val source: String? = null,
    val updateMode: String? = null,
    val readOnlyReason: String? = null,
    val errorMessage: String? = null
) {
    val displayTitle: String get() = title?.takeIf { it.isNotBlank() } ?: name.substringAfterLast("/")
}

data class DshPluginEntry(
    val entryId: String,
    val rowId: String? = null,
    val moduleName: String? = null,
    val enabled: Boolean = false,
    val phase: String? = null,
    val diagnostic: String? = null
)

data class DshPluginOperationResult(
    val applied: Boolean,
    val restartRequired: Boolean = false,
    val restartReason: String? = null,
    val errorCode: String? = null,
    val errorMessage: String? = null
)

data class DshPluginRegistries(
    val configured: String? = null,
    val official: String = "https://registry.npmjs.org/",
    val mirror: String = "https://registry.npmmirror.com/"
)

data class DshMarketIndexSummary(
    val url: String,
    val title: String? = null,
    val description: String? = null,
    val error: String? = null
)

data class DshMarketPlugin(
    val name: String,
    val title: String? = null,
    val description: String? = null,
    val latestVersion: String? = null,
    val installSpec: String,
    val installRegistry: String? = null,
    val installationStatus: String = "not-installed",
    val installedVersion: String? = null,
    val compatible: Boolean = true
) {
    val displayTitle: String get() = title?.takeIf { it.isNotBlank() } ?: name.substringAfterLast("/")
}

// ── MCP Manager & Settings Models ───────────────────────────────────────────

data class DshMcpServerView(
    val name: String,
    val configured: Boolean = true,
    val state: String = "unknown",
    val lastError: String? = null,
    val toolCount: Int? = null,
    val authorizationUrl: String? = null,
    val authorizationState: String? = null
) {
    val isConnected: Boolean get() = state.equals("connected", ignoreCase = true) || state.equals("ready", ignoreCase = true)
    val isDisabled: Boolean get() = state.equals("disabled", ignoreCase = true)
    val isConnecting: Boolean get() = state.equals("connecting", ignoreCase = true) || state.equals("reconnecting", ignoreCase = true)
    val isFailed: Boolean get() = state.equals("failed", ignoreCase = true) || state.equals("error", ignoreCase = true)
}

data class DshMcpProbeResult(
    val ok: Boolean,
    val stage: String? = null,
    val serverName: String? = null,
    val serverVersion: String? = null,
    val toolNames: List<String> = emptyList(),
    val errorMessage: String? = null
)

data class DshSettingsNamespace(
    val ns: String,
    val revision: Int? = null,
    val value: JsonObject = JsonObject(emptyMap()),
    val base: JsonObject? = null,
    val user: JsonObject? = null,
    val writable: Boolean = true
)

sealed interface DshSettingsOp {
    fun toJson(): JsonObject

    data class Set(val path: List<String>, val value: JsonElement) : DshSettingsOp {
        override fun toJson(): JsonObject = buildJsonObject {
            put("op", JsonPrimitive("set"))
            put("path", buildJsonArray { path.forEach { add(JsonPrimitive(it)) } })
            put("value", value)
        }
    }

    data class Unset(val path: List<String>) : DshSettingsOp {
        override fun toJson(): JsonObject = buildJsonObject {
            put("op", JsonPrimitive("unset"))
            put("path", buildJsonArray { path.forEach { add(JsonPrimitive(it)) } })
        }
    }
}

// ── Skills, Slash Commands & Presets Models ─────────────────────────────────

data class DshSkillInfo(
    val name: String,
    val description: String = "",
    val whenToUse: String? = null,
    val path: String? = null,
    val modelInvocable: Boolean = true
)

data class DshSlashCommand(
    val name: String,
    val description: String = "",
    val definitionId: String? = null,
    val inputHint: String? = null,
    val acceptsAttachments: Boolean = false
)

data class DshPermissionPreset(
    val id: String,
    val label: String,
    val description: String = ""
)

data class DshAgentPreset(
    val id: String,
    val name: String,
    val description: String = "",
    val isDefault: Boolean = false
)

// ── Action Cards, Providers & Credentials Models ────────────────────────────

data class DshActionCard(
    val cardId: String,
    val turn: Int = 0,
    val action: String,
    val title: String,
    val brief: String,
    val details: JsonObject = buildJsonObject {},
    val phase: String? = null
) {
    val isSettled: Boolean
        get() = phase != null && phase in SETTLED_PHASES

    companion object {
        private val SETTLED_PHASES = setOf("dismissed", "enabled", "installed", "completed", "done")
    }
}

data class DshProviderInfo(
    val id: String,
    val name: String
)

data class DshNativeAuth(
    val env: List<String> = emptyList(),
    val oauth: Boolean = false
)

data class DshConfigurableProvider(
    val provider: String,
    val displayName: String,
    val settingsNs: String,
    val settingsPath: List<String> = emptyList(),
    val declared: Boolean = false,
    val defaultBaseURL: String? = null,
    val baseURLEnv: List<String> = emptyList(),
    val nativeAuth: DshNativeAuth? = null,
    val error: String? = null
)

data class DshDiscoveredModel(
    val id: String,
    val name: String? = null,
    val contextWindow: Int? = null,
    val maxTokens: Int? = null,
    val inputModalities: List<String> = emptyList()
)

data class DshCredentialInfo(
    val configured: Boolean = false,
    val source: String? = null,
    val writable: Boolean = true,
    val masked: String? = null
)

// ── Goal, Agent Team & Background Jobs Models ───────────────────────────────

data class DshGoalState(
    val id: String,
    val revision: Int = 0,
    val objective: String,
    val phase: String = "active",
    val activation: String? = null
) {
    val isVisible: Boolean
        get() = objective.isNotBlank() && phase != "completed" && phase != "cleared"
}

data class DshTeamTask(
    val id: String,
    val subject: String,
    val description: String = "",
    val status: String = "pending",
    val owner: String? = null,
    val ready: Boolean = true
)

data class DshAgentTeamState(
    val enabled: Boolean = false,
    val tasks: List<DshTeamTask> = emptyList()
)

data class DshBackgroundJob(
    val id: String,
    val kind: String = "shell",
    val label: String,
    val status: String = "running",
    val progress: String? = null,
    val startedAtMs: Long = 0L,
    val finishedAtMs: Long? = null,
    val retainedBytes: Long = 0L,
    val exitCode: Int? = null,
    val summary: String? = null
) {
    val isLive: Boolean get() = status == "running" || status == "stopping"
}

data class DshJobOutputFrame(
    val type: String,
    val text: String = "",
    val nextOffset: Long? = null,
    val job: DshBackgroundJob? = null,
    val droppedGap: Boolean = false
)

// ── Connectors & Session References Models ──────────────────────────────────

data class DshConnectorButton(
    val label: String,
    val commandKind: String,
    val operation: String? = null,
    val primary: Boolean = false,
    val confirmTitle: String? = null,
    val confirmBody: String? = null,
    val confirmLabel: String? = null
)

data class DshConnectorOperation(
    val id: String,
    val kind: String? = null,
    val phase: String? = null,
    val authorizationUrl: String? = null,
    val cancellable: Boolean = false
)

data class DshConnectorAccount(
    val key: String,
    val packageName: String,
    val phase: String = "disconnected",
    val statusText: String = "",
    val badge: String? = null,
    val detail: String? = null,
    val buttons: List<DshConnectorButton> = emptyList(),
    val operation: DshConnectorOperation? = null,
    val failureText: String? = null,
    val noticeText: String? = null
)

data class DshSessionRefCandidate(
    val sessionId: String,
    val title: String,
    val mention: String,
    val cwd: String? = null,
    val sameWorkspace: Boolean = false
)

data class DshActionCardResult(
    val status: String,
    val reason: String? = null,
    val phase: String? = null
)

// ── Schedules, Notifications & Alerts Models ────────────────────────────────

data class DshScheduleEntry(
    val id: String,
    val kind: String,
    val title: String,
    val prompt: String,
    val status: String = "active",
    val summary: String = "",
    val scheduledAt: String? = null,
    val targetKind: String = "new",
    val targetSessionId: String? = null,
    val executionActive: Boolean = false,
    val lastDeliveredAt: String? = null,
    val updatedAt: String? = null
) {
    val isActive: Boolean get() = status == "active"
    val isPaused: Boolean get() = status == "paused"
    val isEnded: Boolean get() = status == "ended"
}

data class DshScheduleDelivery(
    val scheduledAt: String,
    val deliveredAt: String,
    val messageId: String,
    val targetSessionId: String
)

data class DshAccountNotificationAction(
    val label: String,
    val isPrimary: Boolean = false,
    val targetType: String = "dismiss",
    val targetUrl: String? = null
)

data class DshAccountNotification(
    val id: String,
    val title: String,
    val body: String,
    val createdAt: String = "",
    val displayUntil: String? = null,
    val actions: List<DshAccountNotificationAction> = emptyList()
)

data class DshAccountAlert(
    val kind: Kind,
    val message: String
) {
    enum class Kind { QUOTA_EXHAUSTED, SESSION_EXPIRED, SIGN_IN_REQUIRED }
}

// ── Session Read State Models ───────────────────────────────────────────────

data class DshSessionReadState(
    val sessionId: String,
    val completedTurn: Int = 0,
    val failed: Boolean = false,
    val readTurn: Int = 0,
    val manualUnread: Boolean = false
) {
    val isUnread: Boolean get() = manualUnread || completedTurn > readTurn
}

sealed interface DshSessionReadFrame {
    data class Baseline(val items: List<DshSessionReadState>) : DshSessionReadFrame
    data class Changed(val state: DshSessionReadState) : DshSessionReadFrame
}

// ── Trajectory & Ledger Models ──────────────────────────────────────────────

enum class DshTrajectoryKind {
    USER, CONTEXT, ASSISTANT, TOOL, COMPACTED, ERROR
}

data class DshTrajectoryRecord(
    val index: Int,
    val turn: Int,
    val seq: Int,
    val kind: DshTrajectoryKind,
    val title: String,
    val detail: String = "",
    val thinking: String? = null,
    val startedAtMs: Long? = null,
    val durationMs: Long? = null,
    val ttftMs: Long? = null,
    val decodeTokPerSec: Double? = null,
    val inputTokens: Long? = null,
    val cacheReadTokens: Long? = null,
    val cacheWriteTokens: Long? = null,
    val outputTokens: Long? = null,
    val reasoningTokens: Long? = null,
    val isError: Boolean = false,
    val toolName: String? = null,
    val callId: String? = null
)

data class DshTurnLedgerRow(
    val turn: Int,
    val userPromptPreview: String,
    val startedAtMs: Long?,
    val totalDurationMs: Long,
    val modelDurationMs: Long,
    val toolDurationMs: Long,
    val ttftMs: Long?,
    val assistantCalls: Int,
    val toolCalls: Int,
    val errorCount: Int,
    val inputTokens: Long,
    val cacheReadTokens: Long,
    val outputTokens: Long,
    val reasoningTokens: Long
)

data class DshToolTimingRow(
    val toolName: String,
    val callCount: Int,
    val errorCount: Int,
    val totalDurationMs: Long,
    val avgDurationMs: Long,
    val maxDurationMs: Long
)

data class DshTrajectorySnapshot(
    val records: List<DshTrajectoryRecord> = emptyList(),
    val turnLedger: List<DshTurnLedgerRow> = emptyList(),
    val toolLedger: List<DshToolTimingRow> = emptyList(),
    val totalModelDurationMs: Long = 0L,
    val totalToolDurationMs: Long = 0L,
    val avgTtftMs: Long? = null,
    val avgDecodeTokPerSec: Double? = null,
    val totalInputTokens: Long = 0L,
    val totalCacheReadTokens: Long = 0L,
    val totalOutputTokens: Long = 0L,
    val totalReasoningTokens: Long = 0L
) {
    val isEmpty: Boolean get() = records.isEmpty()
    val totalActiveDurationMs: Long get() = totalModelDurationMs + totalToolDurationMs
}
