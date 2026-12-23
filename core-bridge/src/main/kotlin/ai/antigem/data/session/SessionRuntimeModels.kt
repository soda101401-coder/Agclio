package ai.antigem.data.session

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonClassDiscriminator
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject

val SessionRuntimeJson = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = true
    isLenient = true
}

@Serializable
enum class ProviderId(val wire: String) {
    @SerialName("codex") CODEX("codex"),
    @SerialName("claude") CLAUDE("claude"),
    @SerialName("opencode") OPENCODE("opencode"),
    @SerialName("acp") ACP("acp"),
    @SerialName("agy") AGY("agy"),
    @SerialName("dsh") DSH("dsh"),
    @SerialName("paseo") PASEO("paseo"),
}

@Serializable
data class SessionKey(
    val profile: String,
    val provider: ProviderId,
    val conversationId: String,
)

@Serializable
enum class RunPhase {
    @SerialName("idle") IDLE,
    @SerialName("starting") STARTING,
    @SerialName("running") RUNNING,
    @SerialName("waitingApproval") WAITING_APPROVAL,
    @SerialName("cancelling") CANCELLING,
    @SerialName("error") ERROR,
}

@Serializable
data class RunState(
    val phase: RunPhase = RunPhase.IDLE,
    val activeTurnId: String? = null,
    val statusText: String? = null,
    val error: String? = null,
)

@Serializable
data class ToolRecord(
    val id: String,
    val kind: String,
    val name: String,
    val status: String,
    val command: String? = null,
    val output: String = "",
    val exitCode: Int? = null,
    val meta: JsonElement = JsonNull,
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
@JsonClassDiscriminator("kind")
sealed interface MessageBlock {
    @Serializable
    @SerialName("text")
    data class Text(val text: String) : MessageBlock

    @Serializable
    @SerialName("reasoning")
    data class Reasoning(val text: String) : MessageBlock

    @Serializable
    @SerialName("toolCall")
    data class ToolCall(val toolId: String) : MessageBlock
}

@Serializable
data class SessionMessage(
    val id: String,
    val role: String,
    val text: String,
    val thought: String? = null,
    val toolCalls: List<ToolRecord> = emptyList(),
    val blocks: List<MessageBlock> = emptyList(),
    val contentRev: ULong = 0uL,
    val turnId: String? = null,
    val streaming: Boolean = false,
    val meta: JsonElement = JsonNull,
    val updatedAtMs: Long = 0L,
)

@Serializable
data class ContextWindowState(
    val usedTokens: Long = 0L,
    val maxTokens: Long = 0L,
    val percent: Float? = null,
)

@Serializable
data class UsageSummary(
    val inputTokens: Long = 0L,
    val outputTokens: Long = 0L,
    val cachedInputTokens: Long = 0L,
    val totalTokens: Long = 0L,
)

@Serializable
data class ApprovalOption(
    val id: String,
    val label: String,
    val kind: String? = null,
)

@Serializable
data class ApprovalItem(
    val requestId: String,
    val kind: String,
    val title: String,
    val payload: JsonElement = JsonNull,
    val preview: String? = null,
    val options: List<ApprovalOption> = emptyList(),
)

@Serializable
data class ConfigOption(
    val id: String,
    val category: String,
    val label: String,
    val value: JsonElement = JsonNull,
    val choices: List<JsonElement> = emptyList(),
    val description: String? = null,
    val controlType: String? = null,
)

@Serializable
data class SlashCommand(
    val name: String,
    val description: String = "",
    val argumentHint: String? = null,
    val source: String? = null,
)

@Serializable
data class PlanEntry(
    val content: String,
    val status: String,
    val priority: String? = null,
)

@Serializable
data class SessionPlan(
    val planId: String,
    val kind: String = "items",
    val explanation: String? = null,
    val entries: List<PlanEntry> = emptyList(),
    val markdown: String? = null,
    val path: String? = null,
)

@Serializable
data class SessionSummary(
    val key: SessionKey,
    val title: String,
    val cwd: String? = null,
    val updatedAtMs: Long = 0L,
    val phase: RunPhase = RunPhase.IDLE,
    val pendingApprovalCount: Int = 0,
    val canonicalMeta: SessionCanonicalMeta = SessionCanonicalMeta(),
    val nativeExt: JsonElement = JsonNull,
)

@Serializable
data class SessionCanonicalMeta(
    val title: String? = null,
    val cwd: String? = null,
    val archived: Boolean = false,
    val compacting: Boolean = false,
    val planMode: Boolean = false,
    val canSteer: Boolean = false,
    val queuedCount: Int = 0,
)

@Serializable
data class SessionAttachment(
    val id: String = "",
    val name: String = "",
    val path: String = "",
    val mimeType: String? = null,
    val base64: String? = null,
    val url: String? = null,
    val isImage: Boolean = false,
    val isAudio: Boolean = false,
    val reference: Boolean = false,
)

@Serializable
data class SessionSnapshot(
    val key: SessionKey,
    val bridgeEpoch: Long = 0L,
    val revision: Long = 0L,
    val messages: List<SessionMessage> = emptyList(),
    val runState: RunState = RunState(),
    val contextState: ContextWindowState = ContextWindowState(),
    val usage: UsageSummary = UsageSummary(),
    val pendingApprovals: List<ApprovalItem> = emptyList(),
    val configOptions: List<ConfigOption> = emptyList(),
    val slashCommands: List<SlashCommand> = emptyList(),
    val canonicalMeta: SessionCanonicalMeta = SessionCanonicalMeta(),
    val nativeExt: JsonElement = JsonNull,
    val updatedAtMs: Long = 0L,
    val plans: List<SessionPlan> = emptyList(),
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
@JsonClassDiscriminator("kind")
sealed class SessionDelta {
    @Serializable
    @SerialName("messageUpsert")
    data class MessageUpsert(val message: SessionMessage) : SessionDelta()

    @Serializable
    @SerialName("messageAppend")
    data class MessageAppend(
        @SerialName("message_id") val messageId: String,
        val role: String,
        @SerialName("turn_id") val turnId: String? = null,
        val delta: String,
    ) : SessionDelta()

    @Serializable
    @SerialName("messageFinish")
    data class MessageFinish(
        @SerialName("message_id") val messageId: String,
        @SerialName("final_text") val finalText: String? = null,
    ) : SessionDelta()

    @Serializable
    @SerialName("thoughtAppend")
    data class ThoughtAppend(
        @SerialName("message_id") val messageId: String,
        @SerialName("turn_id") val turnId: String? = null,
        val delta: String,
    ) : SessionDelta()

    @Serializable
    @SerialName("toolRecordUpsert")
    data class ToolRecordUpsert(
        @SerialName("message_id") val messageId: String,
        @SerialName("turn_id") val turnId: String? = null,
        val tool: ToolRecord,
    ) : SessionDelta()

    @Serializable
    @SerialName("toolOutputAppend")
    data class ToolOutputAppend(
        @SerialName("message_id") val messageId: String,
        @SerialName("tool_id") val toolId: String,
        val delta: String,
    ) : SessionDelta()

    @Serializable
    @SerialName("runStateChanged")
    data class RunStateChanged(@SerialName("run_state") val runState: RunState) : SessionDelta()

    @Serializable
    @SerialName("approvalAdded")
    data class ApprovalAdded(val approval: ApprovalItem) : SessionDelta()

    @Serializable
    @SerialName("approvalResolved")
    data class ApprovalResolved(@SerialName("request_id") val requestId: String) : SessionDelta()

    @Serializable
    @SerialName("contextUpdated")
    data class ContextUpdated(@SerialName("context_state") val contextState: ContextWindowState) : SessionDelta()

    @Serializable
    @SerialName("usageUpdated")
    data class UsageUpdated(val usage: UsageSummary) : SessionDelta()

    @Serializable
    @SerialName("configUpdated")
    data class ConfigUpdated(@SerialName("config_options") val configOptions: List<ConfigOption>) : SessionDelta()

    @Serializable
    @SerialName("slashCommandsUpdated")
    data class SlashCommandsUpdated(@SerialName("slash_commands") val slashCommands: List<SlashCommand>) : SessionDelta()

    @Serializable
    @SerialName("planUpdated")
    data class PlanUpdated(val plan: SessionPlan) : SessionDelta()

    @Serializable
    @SerialName("planRemoved")
    data class PlanRemoved(@SerialName("plan_id") val planId: String) : SessionDelta()

    @Serializable
    @SerialName("canonicalMetaUpdated")
    data class CanonicalMetaUpdated(
        @SerialName("canonical_meta") val canonicalMeta: SessionCanonicalMeta,
    ) : SessionDelta()

    @Serializable
    @SerialName("nativeExtPatched")
    data class NativeExtPatched(val patch: JsonElement) : SessionDelta()

    @Serializable
    @SerialName("snapshotReplaced")
    data class SnapshotReplaced(val snapshot: SessionSnapshot) : SessionDelta()
}

@Serializable
data class SessionEventEnvelope(
    val key: SessionKey,
    val bridgeEpoch: Long = 0L,
    val revision: Long,
    val tsMs: Long,
    val delta: SessionDelta,
)

@Serializable
sealed class WsServerFrame {
    @Serializable
    @SerialName("snapshot")
    data class Snapshot(val snapshot: SessionSnapshot) : WsServerFrame()

    @Serializable
    @SerialName("delta")
    data class Delta(val event: SessionEventEnvelope) : WsServerFrame()

    @Serializable
    @SerialName("resync")
    data class Resync(
        val key: SessionKey,
        val reason: String,
        val snapshot: SessionSnapshot,
    ) : WsServerFrame()

    @Serializable
    @SerialName("error")
    data class Error(val message: String) : WsServerFrame()

    @Serializable
    @SerialName("pong")
    data class Pong(@SerialName("ts_ms") val tsMs: Long) : WsServerFrame()
}

/**
 * Pure reducer that applies a single versioned [SessionEventEnvelope] onto [this] snapshot.
 * Drops foreign-key or stale/duplicate revision envelopes deterministically.
 */
fun SessionSnapshot.applyEnvelope(envelope: SessionEventEnvelope): SessionSnapshot {
    if (envelope.key != key) return this
    val epochChanged = envelope.bridgeEpoch != 0L && bridgeEpoch != 0L && envelope.bridgeEpoch != bridgeEpoch
    if (!epochChanged && envelope.revision <= revision) return this
    val nextEpoch = if (envelope.bridgeEpoch != 0L) envelope.bridgeEpoch else bridgeEpoch
    val ts = envelope.tsMs
    val updated = when (val delta = envelope.delta) {
        is SessionDelta.MessageUpsert -> {
            val next = messages.toMutableList()
            val idx = next.indexOfFirst { it.id == delta.message.id }
            if (idx >= 0) next[idx] = delta.message else next.add(delta.message)
            copy(revision = envelope.revision, messages = next, updatedAtMs = ts)
        }
        is SessionDelta.MessageAppend -> {
            val next = messages.toMutableList()
            val idx = next.indexOfFirst { it.id == delta.messageId }
            if (idx >= 0) {
                val cur = next[idx]
                next[idx] = cur.copy(text = cur.text + delta.delta, streaming = true, updatedAtMs = ts)
            } else {
                next.add(
                    SessionMessage(
                        id = delta.messageId,
                        role = delta.role,
                        text = delta.delta,
                        turnId = delta.turnId,
                        streaming = true,
                        updatedAtMs = ts,
                    )
                )
            }
            copy(revision = envelope.revision, messages = next, updatedAtMs = ts)
        }
        is SessionDelta.MessageFinish -> {
            val next = messages.map { msg ->
                if (msg.id == delta.messageId) {
                    msg.copy(text = delta.finalText ?: msg.text, streaming = false, updatedAtMs = ts)
                } else msg
            }
            copy(revision = envelope.revision, messages = next, updatedAtMs = ts)
        }
        is SessionDelta.ThoughtAppend -> {
            val next = messages.toMutableList()
            val idx = next.indexOfFirst { it.id == delta.messageId }
            if (idx >= 0) {
                val cur = next[idx]
                next[idx] = cur.copy(thought = (cur.thought ?: "") + delta.delta, streaming = true, updatedAtMs = ts)
            } else {
                next.add(
                    SessionMessage(
                        id = delta.messageId,
                        role = "assistant",
                        text = "",
                        thought = delta.delta,
                        turnId = delta.turnId,
                        streaming = true,
                        updatedAtMs = ts,
                    )
                )
            }
            copy(revision = envelope.revision, messages = next, updatedAtMs = ts)
        }
        is SessionDelta.ToolRecordUpsert -> {
            val next = messages.toMutableList()
            val idx = next.indexOfFirst { it.id == delta.messageId }
            val cur = if (idx >= 0) next[idx] else SessionMessage(
                id = delta.messageId,
                role = "assistant",
                text = "",
                turnId = delta.turnId,
                streaming = true,
                updatedAtMs = ts,
            )
            val tools = cur.toolCalls.toMutableList()
            val tIdx = tools.indexOfFirst { it.id == delta.tool.id }
            if (tIdx >= 0) {
                val prevOut = tools[tIdx].output
                tools[tIdx] = if (delta.tool.output.isEmpty() && prevOut.isNotEmpty()) {
                    delta.tool.copy(output = prevOut)
                } else delta.tool
            } else {
                tools.add(delta.tool)
            }
            val updated = cur.copy(toolCalls = tools, updatedAtMs = ts)
            if (idx >= 0) next[idx] = updated else next.add(updated)
            copy(revision = envelope.revision, messages = next, updatedAtMs = ts)
        }
        is SessionDelta.ToolOutputAppend -> {
            val next = messages.map { msg ->
                if (msg.id == delta.messageId) {
                    msg.copy(
                        toolCalls = msg.toolCalls.map { t ->
                            if (t.id == delta.toolId) t.copy(output = t.output + delta.delta) else t
                        },
                        updatedAtMs = ts,
                    )
                } else msg
            }
            copy(revision = envelope.revision, messages = next, updatedAtMs = ts)
        }
        is SessionDelta.RunStateChanged -> copy(
            revision = envelope.revision,
            runState = delta.runState,
            updatedAtMs = ts,
        )
        is SessionDelta.ApprovalAdded -> {
            val next = pendingApprovals.toMutableList()
            val idx = next.indexOfFirst { it.requestId == delta.approval.requestId }
            if (idx >= 0) next[idx] = delta.approval else next.add(delta.approval)
            copy(
                revision = envelope.revision,
                pendingApprovals = next,
                runState = runState.copy(phase = RunPhase.WAITING_APPROVAL),
                updatedAtMs = ts,
            )
        }
        is SessionDelta.ApprovalResolved -> {
            val next = pendingApprovals.filterNot { it.requestId == delta.requestId }
            val nextRun = if (next.isEmpty() && runState.phase == RunPhase.WAITING_APPROVAL) {
                runState.copy(
                    phase = if (runState.activeTurnId != null) RunPhase.RUNNING else RunPhase.IDLE
                )
            } else runState
            copy(
                revision = envelope.revision,
                pendingApprovals = next,
                runState = nextRun,
                updatedAtMs = ts,
            )
        }
        is SessionDelta.ContextUpdated -> copy(
            revision = envelope.revision,
            contextState = delta.contextState,
            updatedAtMs = ts,
        )
        is SessionDelta.UsageUpdated -> copy(
            revision = envelope.revision,
            usage = delta.usage,
            updatedAtMs = ts,
        )
        is SessionDelta.ConfigUpdated -> copy(
            revision = envelope.revision,
            configOptions = delta.configOptions,
            updatedAtMs = ts,
        )
        is SessionDelta.SlashCommandsUpdated -> copy(
            revision = envelope.revision,
            slashCommands = delta.slashCommands,
            updatedAtMs = ts,
        )
        is SessionDelta.PlanUpdated -> {
            val next = plans.toMutableList()
            val idx = next.indexOfFirst { it.planId == delta.plan.planId }
            if (idx >= 0) next[idx] = delta.plan else next.add(delta.plan)
            copy(
                revision = envelope.revision,
                plans = next,
                updatedAtMs = ts,
            )
        }
        is SessionDelta.PlanRemoved -> copy(
            revision = envelope.revision,
            plans = plans.filterNot { it.planId == delta.planId },
            updatedAtMs = ts,
        )
        is SessionDelta.CanonicalMetaUpdated -> copy(
            revision = envelope.revision,
            canonicalMeta = delta.canonicalMeta,
            updatedAtMs = ts,
        )
        is SessionDelta.NativeExtPatched -> copy(
            revision = envelope.revision,
            nativeExt = mergeJson(nativeExt, delta.patch),
            updatedAtMs = ts,
        )
        is SessionDelta.SnapshotReplaced -> delta.snapshot.copy(
            key = key,
            bridgeEpoch = nextEpoch,
            revision = envelope.revision,
            updatedAtMs = ts,
        )
    }
    return updated.copy(bridgeEpoch = nextEpoch)
}

private fun mergeJson(target: JsonElement, patch: JsonElement): JsonElement {
    if (target !is JsonObject || patch !is JsonObject) return patch
    return buildJsonObject {
        for ((k, v) in target) {
            if (k !in patch) put(k, v)
        }
        for ((k, v) in patch) {
            if (v !is JsonNull) {
                val existing = target[k]
                put(k, if (existing != null) mergeJson(existing, v) else v)
            }
        }
    }
}

@Serializable
data class ProviderCapabilities(
    val provider: ProviderId,
    val protocol: String,
    val permissionModel: String,
    val supportsDelete: Boolean = false,
    val supportsRename: Boolean = false,
    val supportsArchive: Boolean = false,
    val supportsFork: Boolean = false,
    val supportsCompact: Boolean = false,
    val supportsRevert: Boolean = false,
    val supportsSteer: Boolean = false,
    val supportsQueue: Boolean = false,
    val supportsSlashCommands: Boolean = false,
    val supportsMcp: Boolean = false,
    val nativeActions: List<String> = emptyList(),
    val nativeActionsComplete: Boolean = false,
) {
    fun supportsNativeAction(action: String): Boolean = nativeActions.contains(action)
}
