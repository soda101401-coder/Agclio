package com.agclio.data.session

import com.agclio.domain.model.CanonicalMarkdownBlock
import com.agclio.domain.model.CanonicalTurnFeedSummary
import com.agclio.domain.model.MarkdownBlockPatch

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonClassDiscriminator
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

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
    /** Decode-only legacy history owner. Never instantiate a backend. */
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
    data class Text(
        val text: String,
        val markdownBlocks: List<CanonicalMarkdownBlock>? = null,
    ) : MessageBlock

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
    @kotlinx.serialization.Transient val observedDurationMs: Long? = null,
)

@Serializable
data class ContextWindowState(
    val usedTokens: Long = 0L,
    val maxTokens: Long = 0L,
    val percent: Float? = null,
    val modelId: String? = null,
    val maxTokensEstimated: Boolean = false,
)

@Serializable
data class UsageSummary(
    val inputTokens: Long = 0L,
    val outputTokens: Long = 0L,
    val cachedInputTokens: Long = 0L,
    val totalTokens: Long = 0L,
    val cacheWriteInputTokens: Long = 0L,
    val reasoningTokens: Long = 0L,
    val totalDurationMs: Long = 0L,
    val totalRequests: Int = 0,
    val costUsd: Double? = null,
    val costCurrency: String? = null,
    val costEstimated: Boolean = false,
    val quotaDeltaLabel: String? = null,
    val equivalentCostUsd: Double? = null,
    val equivalentCostCny: Double? = null,
    val modelRecords: List<SessionModelUsageRecord> = emptyList(),
)

@Serializable
data class SessionModelUsageRecord(
    val modelId: String,
    val requestCount: Int = 0,
    val inputTokens: Long = 0L,
    val outputTokens: Long = 0L,
    val reasoningTokens: Long = 0L,
    val cacheReadTokens: Long = 0L,
    val cacheWriteTokens: Long = 0L,
    val costUsd: Double? = null,
    val costCurrency: String? = null,
    val costEstimated: Boolean = false,
)

@Serializable
data class ModelControlMeta(
    val effortsKnown: Boolean? = null,
    val thinkingKnown: Boolean? = null,
    val defaultEffort: String? = null,
)

@Serializable
data class ProviderControlCatalog(
    val provider: ProviderId,
    val configOptions: List<ConfigOption> = emptyList(),
    val nativeExt: JsonElement = JsonNull,
    val modelBoundControls: Map<String, List<ConfigOption>> = emptyMap(),
    val modelControlMeta: Map<String, ModelControlMeta> = emptyMap(),
)

@Serializable
data class ProviderControlCatalogResponse(
    val success: Boolean,
    val profile: String,
    val catalog: ProviderControlCatalog,
    val source: String,
    val freshness: String? = null,
    val updatedAtMs: Long? = null,
    val catalogError: String? = null,
    val snapshotRevision:Long?=null,
    val snapshotEpoch:Long?=null,
    val snapshotValues:Map<String,JsonElement>?=null,
    /** Session-specific choices and values projected by Rust at snapshotEpoch/revision; absent on old bridges. */
    val sessionOptions: List<ConfigOption>? = null,
    val unsupportedSessionControls: List<String>? = null,
)

@Serializable
data class ApprovalOption(
    val id: String,
    val label: String,
    val kind: String? = null,
    val labelKey: String? = null,
)

@Serializable
data class ApprovalItem(
    val requestId: String,
    val kind: String,
    val title: String,
    val payload: JsonElement = JsonNull,
    val preview: String? = null,
    val options: List<ApprovalOption> = emptyList(),
    // Client-only source identity. Not a Rust wire field or a blocking-state override.
    @kotlinx.serialization.Transient internal val nonBlockingInteraction: Boolean = false,
    val labelKey: String? = null,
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
    val labelKey: String? = null,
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
data class SessionQueueEntry(val id:String,val text:String,val attachmentCount:Int=0,val canSendNow:Boolean=false,val canDelete:Boolean=false,val interruptsCurrentTurn:Boolean=false,val delivery:String="AFTER_TURN") {
    fun asQueuedMessage()=com.agclio.domain.model.QueuedMessage(id,text,attachmentCount.coerceAtLeast(0),canSendNow,canDelete,
        interruptsCurrentTurn=interruptsCurrentTurn,delivery=runCatching{com.agclio.domain.model.QueuedMessageDelivery.valueOf(delivery)}.getOrDefault(com.agclio.domain.model.QueuedMessageDelivery.AFTER_TURN))
}
/** Optional whole projection: absent means old bridge; empty/false means cleared. */
@Serializable
data class SessionProviderPresentation(
    val sessionNotice: String? = null,
    val sessionNoticeSeverity: String? = null,
    val sessionNoticeDetail: String? = null,
    val sessionNoticeIsToast: Boolean = false,
    val activeHookNotice: String? = null,
    val promptSuggestions: List<String> = emptyList(),
    val quotaExhausted: Boolean = false,
    val shellActive: Boolean = false,
    val revertStaged: Boolean = false,
    val lastErrorCode: Int? = null,
    val backgroundActivity: Boolean = false,
    val cloudProjectId: String? = null,
    val cloud: Boolean? = null,
    val cloudAccount: String? = null,
    val acpProvider: String? = null,
    val acpProviderName: String? = null,
    val acpOptionsPreview: Boolean = false,
    val acpOwnsSessionControls: Boolean = false,
    val dshControls: CanonicalDshControls? = null,
)

@Serializable
data class CanonicalDshControls(
    val selectedModel: String? = null,
    val reasoningEffort: String? = null,
    val permissionPreset: String? = null,
    val planActive: Boolean? = null,
    val agentPreset: String? = null,
    val agentPresetSelectable: Boolean? = null,
    val ownerKind: String? = null,
)

/** Authoritative run-phase and blocking-attention projection from Rust; absent means old bridge. */
@Serializable
data class CanonicalRunProjection(
    val phase: String,
    val foregroundActive: Boolean,
    val allTasksIdle: Boolean,
    val pendingApprovalCount: Int = 0,
    val pendingInputCount: Int? = null,
    val attentionRequestIds: List<String> = emptyList(),
)

/** Authoritative MCP tool progress row from Rust; enclosing list absent means old bridge, empty means cleared. */
@Serializable
data class CanonicalMcpToolProgress(
    val itemId: String,
    val message: String,
    val turnId: String? = null,
)

/** Cumulative usage enriched by the Rust store at an exact native owner/revision. */
@Serializable
data class CanonicalUsageProjection(
    val version: Int,
    val key: SessionKey,
    val bridgeEpoch: Long,
    val revision: Long,
    val observedAtMs: Long,
    val pricesComplete: Boolean,
    val runtimeId: String? = null,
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
    val runtimeId: String? = null,
    val queuedItems: List<SessionQueueEntry> = emptyList(),
    val queueDetailsComplete: Boolean = false,
    val providerPresentation: SessionProviderPresentation? = null,
    val runProjection: CanonicalRunProjection? = null,
    val mcpToolProgress: List<CanonicalMcpToolProgress>? = null,
    val nonBlockingInteractions: List<ApprovalItem>? = null,
    val controlTransitions: List<CanonicalControlTransition>? = null,
    val chatChrome: CanonicalChatChrome? = null,
    val usageProjection: CanonicalUsageProjection? = null,
    val terminalReceipt: CanonicalTerminalReceipt? = null,
    val ownerGeneration: String? = null,
    val executionId: String? = null,
    val acpUnconfirmedOutcome: CanonicalAcpUnconfirmedOutcome? = null,
    val linkedVoiceOperation: CanonicalLinkedVoiceOperation? = null,
    val turnSummaries: List<CanonicalTurnFeedSummary>? = null,
    val planProjectionComplete: Boolean = false,
    val subagentProjectionComplete: Boolean = false,
    val summaryMeta: CanonicalSummaryMeta? = null,
)

@Serializable
data class CanonicalSummaryMeta(
    val createdAtMs: Long? = null,
    val preview: String? = null,
    val workspaceUri: String? = null,
    val pinned: Boolean = false,
    val hasUnread: Boolean = false,
    val notFullyIdle: Boolean = false,
    val hideFromConversationList: Boolean = false,
    val parentConversationId: String? = null,
    val subagentRole: String? = null,
    val runStatus: String? = null,
    val runSummary: String? = null,
    val stepCount: Int = 0,
    val waitingStepCount: Int = 0,
)

/** Authoritative owner-verified terminal turn receipt projected by Rust. */
@Serializable
data class CanonicalTerminalReceipt(
    val identity: String,
    val turnId: String,
    val phase: String,
    val summary: String? = null,
    val counter: Long? = null,
)

@Serializable
data class CanonicalAcpUnconfirmedOutcome(
    val turnId: String,
    val message: String = "",
)

@Serializable
data class CanonicalLinkedVoiceStep(
    val id: String,
    val name: String,
    val status: String,
    val result: String? = null,
)

@Serializable
data class CanonicalLinkedVoiceArtifact(
    val messageId: String,
    val name: String,
    val path: String? = null,
    val resourceId: String? = null,
)

@Serializable
data class CanonicalLinkedVoiceOperation(
    val sourceKey: SessionKey,
    val sourceRuntimeId: String,
    val workerRuntimeId: String,
    val generation: String,
    val bridgeEpoch: Long,
    val accountEpoch: String,
    val transactionId: String,
    val operationName: String,
    val sourceEpoch: Long,
    val sourceRevision: Long,
    val workerTurnId: String? = null,
    val phase: String,
    val lastStep: CanonicalLinkedVoiceStep? = null,
    val result: String? = null,
    val artifacts: List<CanonicalLinkedVoiceArtifact> = emptyList(),
    val submittedAtMs: Long,
    val sourceGeneration: String? = null,
    val sourceAccountEpoch: String? = null,
)

/** Authoritative pending or rejected control transition from Rust; enclosing list absent means old bridge. */
@Serializable
data class CanonicalControlTransition(
    val controlId: String,
    val targetChoiceId: String,
    val state: String,
    val reason: String? = null,
)

@Serializable
data class CanonicalAgyHubOwner(
    val runtimeId: String? = null,
    val generation: String? = null,
)

@Serializable
data class CanonicalAgyQuotaRefresh(
    val runtimeId: String? = null,
    val generation: String? = null,
    val turnId: String? = null,
    val updatedAtMs: Long? = null,
)

/** Authoritative chat chrome, DSH internal subagent IDs, AGY queued client IDs, and cloud account from Rust; absent means old bridge. */
@Serializable
data class CanonicalChatChrome(
    val canResumeDshQueue: Boolean = false,
    val dshInternalSubagentIds: List<String> = emptyList(),
    val agyQueuedClientIds: List<String>? = null,
    val cloudAccount: String? = null,
    val acpSteerReceipts: Map<String, String> = emptyMap(),
    val dshDirectOwnerGeneration: String? = null,
    val agyHubOwner: CanonicalAgyHubOwner? = null,
    val agyQuotaRefresh: CanonicalAgyQuotaRefresh? = null,
    val claudeQuotaSignal: String? = null,
    val claudeOwnerSignal: String? = null,
    val dshActivePermission: String? = null,
    val dshReasoningEffort: String? = null,
    val dshOwnerRuntimeId: String? = null,
    val dshOwnerGeneration: String? = null,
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

/**
 * ACP v2 open-tagged-union serializer for [SessionDelta]:
 * - Known discriminators decode strictly (malformed payloads still fail fast).
 * - Unknown future discriminators degrade to [SessionDelta.Unknown] so WS
 *   streams keep advancing their monotonic revision cursor without dropping frames.
 */
object SessionDeltaSerializer : KSerializer<SessionDelta> {
    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("SessionDelta")

    override fun deserialize(decoder: Decoder): SessionDelta {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw SerializationException("SessionDeltaSerializer requires JSON decoding")
        val obj = jsonDecoder.decodeJsonElement().jsonObject
        val kind = obj["kind"]?.jsonPrimitive?.content
            ?: throw SerializationException("Missing 'kind' discriminator on SessionDelta")
        val payload = JsonObject(obj.filterKeys { it != "kind" })
        val json = jsonDecoder.json
        return when (kind) {
            "messageUpsert" -> json.decodeFromJsonElement(SessionDelta.MessageUpsert.serializer(), payload)
            "messageAppend" -> json.decodeFromJsonElement(SessionDelta.MessageAppend.serializer(), payload)
            "messageFinish" -> json.decodeFromJsonElement(SessionDelta.MessageFinish.serializer(), payload)
            "thoughtAppend" -> json.decodeFromJsonElement(SessionDelta.ThoughtAppend.serializer(), payload)
            "toolRecordUpsert" -> json.decodeFromJsonElement(SessionDelta.ToolRecordUpsert.serializer(), payload)
            "toolOutputAppend" -> json.decodeFromJsonElement(SessionDelta.ToolOutputAppend.serializer(), payload)
            "runStateChanged" -> json.decodeFromJsonElement(SessionDelta.RunStateChanged.serializer(), payload)
            "approvalAdded" -> json.decodeFromJsonElement(SessionDelta.ApprovalAdded.serializer(), payload)
            "approvalResolved" -> json.decodeFromJsonElement(SessionDelta.ApprovalResolved.serializer(), payload)
            "contextUpdated" -> json.decodeFromJsonElement(SessionDelta.ContextUpdated.serializer(), payload)
            "usageUpdated" -> json.decodeFromJsonElement(SessionDelta.UsageUpdated.serializer(), payload)
            "configUpdated" -> json.decodeFromJsonElement(SessionDelta.ConfigUpdated.serializer(), payload)
            "slashCommandsUpdated" -> json.decodeFromJsonElement(SessionDelta.SlashCommandsUpdated.serializer(), payload)
            "planUpdated" -> json.decodeFromJsonElement(SessionDelta.PlanUpdated.serializer(), payload)
            "planRemoved" -> json.decodeFromJsonElement(SessionDelta.PlanRemoved.serializer(), payload)
            "subagentUpdated" -> json.decodeFromJsonElement(SessionDelta.SubagentUpdated.serializer(), payload)
            "subagentRemoved" -> json.decodeFromJsonElement(SessionDelta.SubagentRemoved.serializer(), payload)
            "canonicalMetaUpdated" -> json.decodeFromJsonElement(SessionDelta.CanonicalMetaUpdated.serializer(), payload)
            "nativeExtPatched" -> json.decodeFromJsonElement(SessionDelta.NativeExtPatched.serializer(), payload)
            "snapshotReplaced" -> json.decodeFromJsonElement(SessionDelta.SnapshotReplaced.serializer(), payload)
            else -> SessionDelta.Unknown(kind = kind, raw = obj)
        }
    }

    override fun serialize(encoder: Encoder, value: SessionDelta) {
        val jsonEncoder = encoder as? JsonEncoder
            ?: throw SerializationException("SessionDeltaSerializer requires JSON encoding")
        val json = jsonEncoder.json
        if (value is SessionDelta.Unknown) {
            jsonEncoder.encodeJsonElement(value.raw)
            return
        }
        val (kind, body) = when (value) {
            is SessionDelta.MessageUpsert -> "messageUpsert" to json.encodeToJsonElement(SessionDelta.MessageUpsert.serializer(), value)
            is SessionDelta.MessageAppend -> "messageAppend" to json.encodeToJsonElement(SessionDelta.MessageAppend.serializer(), value)
            is SessionDelta.MessageFinish -> "messageFinish" to json.encodeToJsonElement(SessionDelta.MessageFinish.serializer(), value)
            is SessionDelta.ThoughtAppend -> "thoughtAppend" to json.encodeToJsonElement(SessionDelta.ThoughtAppend.serializer(), value)
            is SessionDelta.ToolRecordUpsert -> "toolRecordUpsert" to json.encodeToJsonElement(SessionDelta.ToolRecordUpsert.serializer(), value)
            is SessionDelta.ToolOutputAppend -> "toolOutputAppend" to json.encodeToJsonElement(SessionDelta.ToolOutputAppend.serializer(), value)
            is SessionDelta.RunStateChanged -> "runStateChanged" to json.encodeToJsonElement(SessionDelta.RunStateChanged.serializer(), value)
            is SessionDelta.ApprovalAdded -> "approvalAdded" to json.encodeToJsonElement(SessionDelta.ApprovalAdded.serializer(), value)
            is SessionDelta.ApprovalResolved -> "approvalResolved" to json.encodeToJsonElement(SessionDelta.ApprovalResolved.serializer(), value)
            is SessionDelta.ContextUpdated -> "contextUpdated" to json.encodeToJsonElement(SessionDelta.ContextUpdated.serializer(), value)
            is SessionDelta.UsageUpdated -> "usageUpdated" to json.encodeToJsonElement(SessionDelta.UsageUpdated.serializer(), value)
            is SessionDelta.ConfigUpdated -> "configUpdated" to json.encodeToJsonElement(SessionDelta.ConfigUpdated.serializer(), value)
            is SessionDelta.SlashCommandsUpdated -> "slashCommandsUpdated" to json.encodeToJsonElement(SessionDelta.SlashCommandsUpdated.serializer(), value)
            is SessionDelta.PlanUpdated -> "planUpdated" to json.encodeToJsonElement(SessionDelta.PlanUpdated.serializer(), value)
            is SessionDelta.PlanRemoved -> "planRemoved" to json.encodeToJsonElement(SessionDelta.PlanRemoved.serializer(), value)
            is SessionDelta.SubagentUpdated -> "subagentUpdated" to json.encodeToJsonElement(SessionDelta.SubagentUpdated.serializer(), value)
            is SessionDelta.SubagentRemoved -> "subagentRemoved" to json.encodeToJsonElement(SessionDelta.SubagentRemoved.serializer(), value)
            is SessionDelta.CanonicalMetaUpdated -> "canonicalMetaUpdated" to json.encodeToJsonElement(SessionDelta.CanonicalMetaUpdated.serializer(), value)
            is SessionDelta.NativeExtPatched -> "nativeExtPatched" to json.encodeToJsonElement(SessionDelta.NativeExtPatched.serializer(), value)
            is SessionDelta.SnapshotReplaced -> "snapshotReplaced" to json.encodeToJsonElement(SessionDelta.SnapshotReplaced.serializer(), value)
            is SessionDelta.Unknown -> value.kind to value.raw
        }
        val merged = buildJsonObject {
            put("kind", JsonPrimitive(kind))
            for ((k, v) in body.jsonObject) {
                if (k != "kind") put(k, v)
            }
        }
        jsonEncoder.encodeJsonElement(merged)
    }
}

@Serializable(with = SessionDeltaSerializer::class)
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

    @Serializable @SerialName("planUpdated") data class PlanUpdated(val plan: SessionPlan) : SessionDelta()
    @Serializable @SerialName("planRemoved") data class PlanRemoved(@SerialName("plan_id") val planId: String) : SessionDelta()
    @Serializable @SerialName("subagentUpdated") data class SubagentUpdated(val subagent: SessionSubagent) : SessionDelta()
    @Serializable @SerialName("subagentRemoved") data class SubagentRemoved(@SerialName("subagent_id") val subagentId: String) : SessionDelta()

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

    data class Unknown(
        val kind: String,
        val raw: JsonObject = JsonObject(emptyMap()),
    ) : SessionDelta()
}

@Serializable
data class SessionEventEnvelope(
    val key: SessionKey,
    val bridgeEpoch: Long = 0L,
    val revision: Long,
    val tsMs: Long,
    val delta: SessionDelta,
    val canonicalMeta: SessionCanonicalMeta? = null,
    val markdownBlockPatch: MarkdownBlockPatch? = null,
    val resolvedPlans: List<SessionPlan>? = null,
    val subagentResolved: Boolean = false,
    val resolvedSubagents: List<SessionSubagent>? = null,
    val foldedChildren: List<FoldedChildReceipt> = emptyList(),
)

@Serializable
data class FoldedChildReceipt(val messageId: String, val parentToolId: String? = null)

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
    @SerialName("historyPage")
    data class HistoryPageFrame(val page: HistoryPage) : WsServerFrame()

    @Serializable
    @SerialName("historyPageStale")
    data class HistoryPageStale(val key: SessionKey) : WsServerFrame()

    @Serializable
    @SerialName("error")
    data class Error(val message: String) : WsServerFrame()

    @Serializable
    @SerialName("pong")
    data class Pong(@SerialName("ts_ms") val tsMs: Long, val synchronized: SessionSyncReceipt? = null) : WsServerFrame()
}

@Serializable
data class SessionSyncReceipt(val key: SessionKey, val bridgeEpoch: Long, val revision: Long)

/**
 * An immutable one-row replacement/append over an owned, array-backed list.
 * Consecutive changes to the same row reuse its base; a different row flattens
 * the prior replacement once. No overlay chain retains previous feed revisions.
 */
internal open class SingleRowOverlay<T>(
    previous: List<T>,
    val changedIndex: Int,
    private val changedRow: T,
) : AbstractList<T>(), RandomAccess {
    // The input is statically List<T>; an earlier overlay has that same row type.
    @Suppress("UNCHECKED_CAST")
    private val base: List<T> = (previous as? SingleRowOverlay<T>)?.let { prior ->
        if (prior.changedIndex == changedIndex) prior.base else prior.mutableCopy()
    } ?: ArrayList(previous)

    override val size: Int = maxOf(base.size, changedIndex + 1)
    override fun get(index: Int): T = if (index == changedIndex) changedRow else base[index]
    fun mutableCopy(): MutableList<T> = ArrayList(base).apply {
        if (changedIndex == base.size) add(changedRow) else set(changedIndex, changedRow)
    }
}

/**
 * The pure reducer knows the exact updated row. Carry that evidence with the
 * immutable list, not in the wire payload or a second message cache.
 * Weak predecessor identity prevents retained streaming revisions linking into
 * a history chain; a missed/conflated frame simply takes full projection.
 */
internal class SingleMessageDeltaList(
    previous: List<SessionMessage>,
    changedIndex: Int,
    message: SessionMessage,
) : SingleRowOverlay<SessionMessage>(previous, changedIndex, message) {
    private val predecessor = java.lang.ref.WeakReference(previous)
    fun follows(previous: List<SessionMessage>?): Boolean =
        previous != null && predecessor.get() === previous

    // The reducer selected the FIRST match (or appended a new ID). Repeated
    // changes to that exact ID can reuse its index without scanning earlier rows.
    fun firstMessageIndex(messageId: String): Int =
        if (this[changedIndex].id == messageId) changedIndex else indexOfFirst { it.id == messageId }
}

/** Batch-copy only when a match exists; retain every matching legacy record and the immutable source. */
private inline fun <T> List<T>.updateMatching(matches: (T) -> Boolean, update: (T) -> T): List<T> {
    val first = indexOfFirst(matches)
    if (first < 0) return this
    return ArrayList(this).apply {
        set(first, update(get(first)))
        for (index in first + 1 until size) {
            if (matches(get(index))) set(index, update(get(index)))
        }
    }
}

/**
 * Pure reducer that applies a single versioned [SessionEventEnvelope] onto [this] snapshot.
 * Drops foreign-key or stale/duplicate revision envelopes deterministically.
 */
private fun applyMarkdownBlockPatch(
    blocks: List<MessageBlock>,
    patch: MarkdownBlockPatch?,
    messageId: String,
): List<MessageBlock> {
    if (patch == null || patch.messageId != messageId) return blocks
    var next: ArrayList<MessageBlock>? = null
    fun applyOne(part: MarkdownBlockPatch) {
        if (part.messageId != messageId) return
        val idx = part.blockIndex
        val source = next ?: blocks
        val target = source.getOrNull(idx) as? MessageBlock.Text ?: return
        val preceding = target.markdownBlocks.orEmpty()
        val keep = part.keepPrefix.coerceIn(0, preceding.size)
        val nextMd = ArrayList<CanonicalMarkdownBlock>(keep + part.tail.size).apply {
            for (i in 0 until keep) add(preceding[i])
            addAll(part.tail)
        }
        val changed = target.copy(markdownBlocks = nextMd)
        if (changed == target) return
        if (next == null) next = ArrayList(blocks)
        next?.set(idx, changed)
    }
    for (part in patch.additionalPatches) applyOne(part)
    applyOne(patch)
    return next ?: blocks
}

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
            val idx = (messages as? SingleMessageDeltaList)?.firstMessageIndex(delta.messageId)
                ?: messages.indexOfFirst { it.id == delta.messageId }
            val updatedRow = if (idx >= 0) {
                val cur = messages[idx]
                val nextText = cur.text + delta.delta
                val updatedBlocks = when {
                    delta.delta.isEmpty() -> cur.blocks
                    cur.blocks.isNotEmpty() -> {
                        val last = cur.blocks.last()
                        if (last is MessageBlock.Text) {
                            ArrayList(cur.blocks).apply {
                                set(
                                    lastIndex,
                                    last.copy(
                                        text = if (last.text === cur.text) nextText else last.text + delta.delta,
                                        markdownBlocks = if (envelope.markdownBlockPatch != null) last.markdownBlocks else null,
                                    )
                                )
                            }
                        } else cur.blocks + MessageBlock.Text(delta.delta)
                    }
                    else -> buildList {
                        cur.thought?.takeIf { it.isNotEmpty() }?.let { add(MessageBlock.Reasoning(it)) }
                        cur.toolCalls.forEach { add(MessageBlock.ToolCall(it.id)) }
                        if (nextText.isNotEmpty()) add(MessageBlock.Text(nextText))
                    }
                }
                cur.copy(
                    text = nextText,
                    blocks = applyMarkdownBlockPatch(updatedBlocks, envelope.markdownBlockPatch, delta.messageId),
                    contentRev = if (delta.delta.isNotEmpty()) cur.contentRev + 1uL else cur.contentRev,
                    streaming = true,
                    updatedAtMs = ts,
                )
            } else {
                val initialBlocks = if (delta.delta.isNotEmpty()) listOf(MessageBlock.Text(delta.delta)) else emptyList()
                SessionMessage(
                    id = delta.messageId,
                    role = delta.role,
                    text = delta.delta,
                    blocks = applyMarkdownBlockPatch(initialBlocks, envelope.markdownBlockPatch, delta.messageId),
                    contentRev = if (delta.delta.isNotEmpty()) 1uL else 0uL,
                    turnId = delta.turnId,
                    streaming = true,
                    updatedAtMs = ts,
                )
            }
            copy(revision = envelope.revision, messages = SingleMessageDeltaList(messages, if (idx >= 0) idx else messages.size, updatedRow), updatedAtMs = ts)
        }
        is SessionDelta.MessageFinish -> {
            val next = messages.updateMatching({ it.id == delta.messageId }) { msg ->
                val finalText = delta.finalText
                val updatedBlocks = when {
                    finalText == null -> msg.blocks
                    msg.blocks.isEmpty() -> if (finalText.isNotEmpty()) listOf(MessageBlock.Text(finalText)) else emptyList()
                    finalText == msg.text -> msg.blocks
                    msg.blocks.count { it is MessageBlock.Text } == 1 -> msg.blocks.map { block ->
                        if (block is MessageBlock.Text) {
                            block.copy(
                                text = finalText,
                                markdownBlocks = if (envelope.markdownBlockPatch != null) block.markdownBlocks else null,
                            )
                        } else block
                    }
                    msg.blocks.none { it is MessageBlock.Text } && finalText.isNotEmpty() ->
                        msg.blocks + MessageBlock.Text(finalText)
                    else -> msg.blocks
                }
                val patchedBlocks = applyMarkdownBlockPatch(updatedBlocks, envelope.markdownBlockPatch, delta.messageId)
                msg.copy(
                    text = finalText ?: msg.text,
                    blocks = patchedBlocks,
                    contentRev = if (updatedBlocks != msg.blocks || finalText != null) msg.contentRev + 1uL else msg.contentRev,
                    streaming = false,
                    updatedAtMs = ts,
                )
            }
            copy(revision = envelope.revision, messages = next, updatedAtMs = ts)
        }
        is SessionDelta.ThoughtAppend -> {
            val idx = (messages as? SingleMessageDeltaList)?.firstMessageIndex(delta.messageId)
                ?: messages.indexOfFirst { it.id == delta.messageId }
            val updatedRow = if (idx >= 0) {
                val cur = messages[idx]
                val nextThought = (cur.thought ?: "") + delta.delta
                val updatedBlocks = when {
                    delta.delta.isEmpty() -> cur.blocks
                    cur.blocks.isNotEmpty() -> {
                        val last = cur.blocks.last()
                        if (last is MessageBlock.Reasoning) {
                            ArrayList(cur.blocks).apply {
                                set(lastIndex, MessageBlock.Reasoning(if (last.text === cur.thought) nextThought else last.text + delta.delta))
                            }
                        } else cur.blocks + MessageBlock.Reasoning(delta.delta)
                    }
                    else -> buildList {
                        if (nextThought.isNotEmpty()) add(MessageBlock.Reasoning(nextThought))
                        cur.toolCalls.forEach { add(MessageBlock.ToolCall(it.id)) }
                        if (cur.text.isNotEmpty()) add(MessageBlock.Text(cur.text))
                    }
                }
                cur.copy(
                    thought = nextThought,
                    blocks = updatedBlocks,
                    contentRev = if (delta.delta.isNotEmpty()) cur.contentRev + 1uL else cur.contentRev,
                    streaming = true,
                    updatedAtMs = ts,
                )
            } else {
                SessionMessage(
                    id = delta.messageId,
                    role = "assistant",
                    text = "",
                    thought = delta.delta,
                    blocks = if (delta.delta.isNotEmpty()) listOf(MessageBlock.Reasoning(delta.delta)) else emptyList(),
                    contentRev = if (delta.delta.isNotEmpty()) 1uL else 0uL,
                    turnId = delta.turnId,
                    streaming = true,
                    updatedAtMs = ts,
                )
            }
            copy(revision = envelope.revision, messages = SingleMessageDeltaList(messages, if (idx >= 0) idx else messages.size, updatedRow), updatedAtMs = ts)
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
            val updatedBlocks = when {
                cur.blocks.isNotEmpty() -> {
                    if (cur.blocks.none { it is MessageBlock.ToolCall && it.toolId == delta.tool.id }) {
                        cur.blocks + MessageBlock.ToolCall(delta.tool.id)
                    } else cur.blocks
                }
                else -> buildList {
                    cur.thought?.takeIf { it.isNotEmpty() }?.let { add(MessageBlock.Reasoning(it)) }
                    if (cur.text.isNotEmpty()) add(MessageBlock.Text(cur.text))
                    tools.forEach { add(MessageBlock.ToolCall(it.id)) }
                }
            }
            val updated = cur.copy(
                toolCalls = tools,
                blocks = updatedBlocks,
                contentRev = cur.contentRev + 1uL,
                updatedAtMs = ts,
            )
            if (idx >= 0) next[idx] = updated else next.add(updated)
            copy(revision = envelope.revision, messages = next, updatedAtMs = ts)
        }
        is SessionDelta.ToolOutputAppend -> {
            val next = messages.updateMatching({ it.id == delta.messageId }) { msg ->
                msg.copy(
                    toolCalls = msg.toolCalls.updateMatching({ it.id == delta.toolId }) { tool ->
                        tool.copy(output = tool.output + delta.delta)
                    },
                    updatedAtMs = ts,
                )
            }
            copy(revision = envelope.revision, messages = next, updatedAtMs = ts)
        }
        is SessionDelta.RunStateChanged -> applyRunState(envelope, delta.runState, epochChanged)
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
            copy(revision = envelope.revision, plans = next, updatedAtMs = ts)
        }
        is SessionDelta.PlanRemoved -> copy(revision = envelope.revision, plans = plans.filterNot { it.planId == delta.planId }, updatedAtMs = ts)
        is SessionDelta.SubagentUpdated -> copy(revision = envelope.revision, subagents = when {
            envelope.subagentResolved -> subagents.replaceResolvedSubagent(delta.subagent)
            canonicalMeta.subagentProjectionComplete || envelope.canonicalMeta?.subagentProjectionComplete == true -> subagents
            else -> subagents.upsertLegacySubagent(delta.subagent)
        }, updatedAtMs = ts)
        is SessionDelta.SubagentRemoved -> copy(revision = envelope.revision, subagents = subagents.filterNot { it.subagentId == delta.subagentId }, updatedAtMs = ts)
        is SessionDelta.CanonicalMetaUpdated -> copy(
            revision = envelope.revision,
            canonicalMeta = delta.canonicalMeta,
            updatedAtMs = ts,
        )
        is SessionDelta.NativeExtPatched -> {
            val merged = mergeJson(nativeExt, delta.patch)
            val previousExecution = ((nativeExt as? JsonObject)?.get("executionId") as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            val execution = ((merged as? JsonObject)?.get("executionId") as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            copy(
                revision = envelope.revision,
                nativeExt = merged,
                subagents = if (!canonicalMeta.subagentProjectionComplete && envelope.canonicalMeta?.subagentProjectionComplete != true &&
                    key.provider == ProviderId.ACP && previousExecution != execution)
                    subagents.invalidateLegacyAcpChildReceipts(execution) else subagents,
                updatedAtMs = ts,
            )
        }
        is SessionDelta.SnapshotReplaced -> delta.snapshot.copy(
            key = key,
            bridgeEpoch = nextEpoch,
            revision = envelope.revision,
            updatedAtMs = ts,
        )
        is SessionDelta.Unknown -> copy(
            revision = envelope.revision,
            updatedAtMs = ts,
        )
    }
    val resolvedMeta = envelope.canonicalMeta ?: updated.canonicalMeta
    val resolvedExt = if (key.provider == ProviderId.DSH && resolvedMeta.planProjectionComplete &&
        updated.nativeExt is JsonObject && "todos" in updated.nativeExt) JsonObject(updated.nativeExt - "todos") else updated.nativeExt
    val resolvedMessages = if (envelope.foldedChildren.isEmpty()) updated.messages else {
        val byId = envelope.foldedChildren.associateBy(FoldedChildReceipt::messageId)
        updated.messages.map { message ->
            val receipt = byId[message.id] ?: return@map message
            val meta = message.meta as? JsonObject ?: JsonObject(emptyMap())
            val changed = if (receipt.parentToolId == null) JsonObject(meta - "foldedIntoParentToolId")
                else JsonObject(meta + ("foldedIntoParentToolId" to JsonPrimitive(receipt.parentToolId)))
            if (changed == message.meta || receipt.parentToolId == null && "foldedIntoParentToolId" !in meta) message else message.copy(meta = changed)
        }
    }
    return updated.copy(
        bridgeEpoch = nextEpoch,
        messages = resolvedMessages,
        subagents = envelope.resolvedSubagents ?: updated.subagents,
        canonicalMeta = resolvedMeta,
        nativeExt = resolvedExt,
        plans = envelope.resolvedPlans ?: updated.plans,
        observedReply = if (epochChanged && envelope.delta !is SessionDelta.RunStateChanged) null else updated.observedReply,
    )
}

@Serializable
data class McpToolProgress(
    val itemId: String,
    val message: String,
    val turnId: String? = null,
)

internal fun mergeJson(target: JsonElement, patch: JsonElement): JsonElement {
    if (patch !is JsonObject) return patch
    val base = target as? JsonObject ?: JsonObject(emptyMap())
    return buildJsonObject {
        for ((k, v) in base) {
            if (k !in patch) put(k, v)
        }
        for ((k, v) in patch) {
            if (v !is JsonNull) {
                val existing = base[k]
                put(k, if (v is JsonObject) mergeJson(existing ?: JsonObject(emptyMap()), v) else v)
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
    val settings: ProviderSettingsCapabilities = ProviderSettingsCapabilities(),
) {
    fun supportsNativeAction(action: String): Boolean = nativeActions.contains(action)
}

@Serializable
data class ProviderSettingsCapabilities(
    val supportsHooks: Boolean = false,
    val supportsRules: Boolean = false,
    val supportsSchedules: Boolean = false,
    val supportsWebConsole: Boolean = false,
    val supportsPty: Boolean = false,
    val supportsCustomProviders: Boolean = false,
    val supportsInstructions: Boolean = false,
    val supportsMemory: Boolean = false,
)
