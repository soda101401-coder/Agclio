package com.agclio.domain.model

import kotlinx.serialization.Serializable
import java.util.UUID

enum class SupplementDelivery { SENDING, WAITING_FOR_AGENT, UNCONFIRMED, REQUEUED, QUEUED, NOT_SENT }

enum class MessageRole {
    USER,
    ASSISTANT,
    TOOL,
    SYSTEM,
    SUMMARY
}

enum class ToolType {
    BASH,
    VIEW_FILE,
    EDIT_FILE,
    LIST_DIR,
    GREP_SEARCH,
    FIND,
    SEARCH_WEB,
    READ_URL,
    GENERATE_IMAGE,
    MCP,
    ASK_CHOICE,
    MATH,
    SYSTEM_NOTIFICATION,
    UNKNOWN
}

/** A native command's verified external interaction, not a saved credential. */
data class ToolConnectionRequest(val service: String, val url: String)

@Serializable
data class ToolCall(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "bash",
    val toolType: ToolType = ToolType.BASH,
    val command: String,
    val status: String = "RUNNING", // RUNNING, SUCCESS, FAILED, TERMINATED
    val output: String = "",
    val exitCode: Int? = null,
    val durationMs: Long? = null,
    val stepIndex: Int? = null,
    /** Exclusive or inclusive last trajectory step index covered by this turn/message (for per-turn fork/diff). */
    val endStepIndex: Int? = null,
    val trajectoryId: String? = null,
    val interactionType: String? = null,
    val questionnaire: ChoiceQuestionnaire? = null,
    /** Provider-reported tool arguments; never reconstruct missing arguments from output. */
    val inputRaw: String? = null,
    /** Explicit provider-reported file paths, not display labels or inferred shell paths. */
    val filePaths: List<String> = emptyList(),
    /** Native permission scope filter, when the agent declares one. Null means no filter was reported. */
    val nativeApprovalScopes: List<String>? = null,
    /** Human-readable action description reported by the provider. */
    val actionTitle: String? = null,
    /** Optional 1-based source lines reported with file locations. */
    val fileLineNumbers: Map<String, Long> = emptyMap(),
    @kotlinx.serialization.Transient val connectionRequest: ToolConnectionRequest? = null,
)

@Serializable
data class TokenUsage(
    val promptTokens: Int = 0,
    val outputTokens: Int = 0,
    val cachedTokens: Int = 0,
    val cacheCreationTokens: Int = 0,
    val totalTokens: Int = 0,
    val durationMs: Long = 0L,
    val isEstimated: Boolean = false,
    val costUsd: Double? = null,
    /** Currency code for [costUsd] (e.g. "CNY", "USD"); defaults to USD when null. */
    val costCurrency: String? = null,
    /** Optional balance before->after trace or balance-change note for this turn. */
    val costDetail: String? = null,
    /** Optional quota window consumption delta for quota-based agents (e.g. "5 小时 -1%"). */
    val quotaDeltaLabel: String? = null,
    /** The model that produced the reply, when the agent reports it (Claude). */
    val model: String? = null,
    /** Reasoning / thinking tokens when reported separately by the provider. */
    val reasoningTokens: Int = 0,
    /** Number of model requests aggregated into this turn usage. */
    val requestCount: Int = 0,
    val source: MetricSource = if (isEstimated) MetricSource.ESTIMATED else MetricSource.EXACT,
    val updatedAtMs: Long = 0L,
    val firstTokenLatencyMs: Long? = null,
    val tokensPerSecond: Double? = null,
    val stepCount: Int? = null,
    val equivalentCostUsd: Double? = null,
    val equivalentCostCny: Double? = null,
) {
    // Legacy normalized snapshots cannot distinguish zero defaults from unavailable counts.
    val reportedPromptTokens: Long? get() = promptTokens.toLong().takeIf { it > 0 }
    val reportedOutputTokens: Long? get() = outputTokens.toLong().takeIf { it > 0 }
    val equivalentApiUsd: Double? get() = equivalentCostUsd ?: costUsd?.takeIf {
        isEstimated && (costCurrency.isNullOrBlank() || costCurrency.equals("USD", true))
    }
    val equivalentApiCny: Double? get() = equivalentCostCny ?: costUsd?.takeIf {
        isEstimated && (costCurrency.equals("CNY", true) || costCurrency.equals("RMB", true))
    }
}

@Serializable
data class ArtifactSnapshot(
    val name: String = "",
    val absoluteUri: String = "",
    val lastEdited: String = "",
    val summary: String = "",
    val requestFeedback: Boolean = false,
    val userFacing: Boolean = false
)

@Serializable
data class ChatMessage(
    val id: String = UUID.randomUUID().toString(),
    val conversationId: String,
    val role: MessageRole,
    val content: String,
    val thoughtText: String? = null,
    val thoughtDurationMs: Long? = null,
    val toolCalls: List<ToolCall> = emptyList(),
    val isStreaming: Boolean = false,
    val tokenUsage: TokenUsage? = null,
    val rawPayload: String? = null,
    val rawContent: String? = null,
    val contextSummary: String? = null,
    val stepIndex: Int? = null,
    val endStepIndex: Int? = null,
    val attachments: List<ChatAttachment> = emptyList(),
    val createdAt: Long = System.currentTimeMillis(),
    /** The model that wrote this reply, as the agent reports it (null when unknown). */
    val modelId: String? = null,
    /** A request an Antigravity voice call sent: [content] is what was said (the full prompt is in [rawContent]). */
    val viaVoice: Boolean = false,
    /** What the voice said while handing that request to the agent. */
    val voiceLine: String? = null,
    /** A user message: the id its project checkpoint was saved under, when the agent's transcript knows it. */
    val checkpointKey: String? = null,
    /** A user message whose [content] the chat shows collapsed (hidden parts removed): the text as it was sent. */
    val sentContent: String? = null,
    /** Native structured blocks for direct UI rendering without secondary HTML-marker parsing. */
    val structuredBlocks: List<StructuredBlock> = emptyList(),
    /** Detailed per-turn usage stats (separated from current context window and session totals). */
    val turnUsage: TurnUsageStats? = null,
    /** Provider-native turn identifier when available. */
    val nativeTurnId: String? = null,
    /** Provider-native event/message identifier when available. */
    val nativeEventId: String? = null,
    /** Monotonic ordering sequence within the conversation when available. */
    val sequence: Int? = null,
    /** Native AGY ACP prompt-result counters; absent fields stay absent, scopes are not combined. */
    val nativeReportedTokens: Map<String, Long>? = null,
    /** A provider-echoed in-flight instruction; not the beginning of a new chat turn. */
    val isSupplement: Boolean = false,
    /** Foreground reply duration, independent of token accounting. Null when unavailable. */
    val responseDurationMs: Long? = null,
    /** Local display state; never persisted as a provider receipt. */
    @kotlinx.serialization.Transient val supplementDelivery: SupplementDelivery? = null,
    /** Only explicit live delivery evidence; absence is not a receipt. Never serialized as history. */
    @kotlinx.serialization.Transient val deliveryFeedback: MessageDeliveryFeedback? = null,
    /** An explicit provider-echoed client ID for rendering continuity, not a durable receipt. */
    @kotlinx.serialization.Transient val renderClientId: String? = null,
    /** A native text item that does not own the turn's reply actions or elapsed time. */
    @kotlinx.serialization.Transient val isReplyFragment: Boolean = false,
    /** Rust-projected per-turn execution summary & merged file diffs attached to the turn anchor/first assistant message. */
    @kotlinx.serialization.Transient val turnFeedSummary: CanonicalTurnFeedSummary? = null,
    /** Presence of the current Rust feed receipt, including a turn with no execution records. */
    @kotlinx.serialization.Transient val nativeTurnFeedProjection: Boolean = false,
    @kotlinx.serialization.Transient val nativeToolFileChanges: List<CanonicalToolFileChange>? = null,
) {
    val replyDurationMs: Long?
        get() = responseDurationMs?.takeIf { it > 0L }
            ?: turnUsage?.durationMs?.takeIf { it > 0L }
            ?: tokenUsage?.durationMs?.takeIf { it > 0L }
}

@Serializable
data class ChatAttachment(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val path: String,
    val isImage: Boolean = false,
    val isAudio: Boolean = false,
    val localUri: String? = null,
    val size: Long = 0L,
    val url: String? = null,
    val durationSeconds: Int = 0,
    val mimeType: String? = null,
    val base64: String? = null,
    /**
     * A file the agent opens in place: [path] is its real path on the agent's machine and it goes to the agent only as a
     * line in the message's hidden `<attached-files>` list (see AttachedFiles). An image may also carry [base64], a
     * shrunk copy the model sees directly. Never uploaded or inlined by the backends.
     */
    val reference: Boolean = false,
    /** Opaque reference to a Rust-owned native message attachment; never a URL or local path. */
    @kotlinx.serialization.Transient val rustResourceId: String? = null,
)

/** In-memory link between the same first prompt in a draft and its newly created conversation. */
data class FirstPromptHandoff(val draftId: String, val conversationId: String, val clientId: String)

@Serializable
data class Conversation(
    val id: String = UUID.randomUUID().toString(),
    val title: String = "New Chat",
    val modelId: String = "",
    val sessionId: String = UUID.randomUUID().toString(),
    val summary: String? = null,
    val customSystemPrompt: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val isRunning: Boolean = false,
    val notFullyIdle: Boolean = false,
    val hasActivity: Boolean = false,
    val runStatus: String = "CASCADE_RUN_STATUS_IDLE",
    val stepCount: Int = 0,
    val workspaceUri: String = "",
    val parentConversationId: String? = null,
    val subagentRole: String? = null,
    val subagentTypeName: String? = null,
    val nestingDepth: Int = 0,
    val agent: AgentKind = AgentKind.AGY,
    /** Archived: listed only in the sidebar's archive view. */
    val archived: Boolean = false,
    /** An Antigravity cloud chat (Remote Agents): the cloud project it runs in; null = runs on the hub's machine. */
    val cloudProjectId: String? = null,
    /** Can only be read: no sending, sidebar actions, fork or rewind (a Claude Code subagent's transcript). */
    val readOnly: Boolean = false,
    /** Unified real-time run phase for sidebar/live-updates consistency. */
    val runPhase: AgentRunPhase = AgentRunPhase.IDLE,
    /** Short human-readable summary of current live operation, if active. */
    val runSummary: String? = null,
    val acpProvider: String? = null,
    val acpProviderName: String? = null,
    /** Execution directory override. An empty value explicitly selects the local runtime Home. */
    val workingDirectory: String? = null,
    /** Unread indicator synchronized from host session reading records (e.g. DSH `sessionStatus`). */
    val hasUnread: Boolean = false,
    /** Pending interactive approval or user-question indicator for background sessions. */
    val awaitingApproval: Boolean = false,
    /** Server-synchronized pinned state (e.g. Antigravity Hub ConversationAnnotations.pinned). */
    val pinned: Boolean = false,
    /** Last user view timestamp in epoch ms synchronized from host annotations. */
    val lastUserViewTimeMs: Long? = null,
    /** Number of pending waiting steps (approvals/questions) reported by the host. */
    val waitingStepCount: Int = 0,
    /** First waiting step index for inline Agent View approval/deny actions. */
    val waitingStepIndex: Int? = null,
    /** Trajectory ID owning [waitingStepIndex], when available. */
    val waitingTrajectoryId: String? = null,
    /** Interaction type for inline Agent View approval/deny actions (e.g. run_command, file_permission, code_action). */
    val waitingInteractionType: String? = null,
    /** Short preview of what the waiting step is asking for. */
    val waitingSummary: String? = null,
    /** Short live digest preview from latest task boundary or notify_user step. */
    val latestDigest: String? = null,
    val hasActiveChildren: Boolean = false,
    val hasRunningSubagents: Boolean = false,
    val backgroundTaskCount: Int = 0,
    /** True when the host marks this conversation as headless/hidden (e.g. -p / stream-json). */
    val hideFromConversationList: Boolean = false,
    /** Trajectory type name (e.g. CORTEX_TRAJECTORY_TYPE_SIDE_QUESTION for /btw). */
    val trajectoryType: String? = null,
    /** Origin source name reported by the host summary. */
    val source: String? = null,
    @kotlinx.serialization.Transient val firstPromptHandoff: FirstPromptHandoff? = null,
) {
    val isCloud: Boolean get() = cloudProjectId != null
}

enum class QueuedMessageDelivery { AFTER_TURN, NEXT_MODEL_CALL, WAITING, SYNC_PENDING, SUBMITTING }

/** A message sent while the agent was working, waiting to be delivered (shown in the queued-messages card). */
data class QueuedMessage(
    val id: String,
    val text: String,
    val attachmentCount: Int = 0,
    /** Whether the owning agent supports accelerating this queued message. */
    val canSendNow: Boolean = true,
    /** "Delete" is offered (the message is removed from the queue). */
    val canDelete: Boolean = true,
    /** Not confirmed by the agent yet (just sent from this app). */
    val isPending: Boolean = false,
    /** This action interrupts the current turn rather than steering it. */
    val interruptsCurrentTurn: Boolean = false,
    val delivery: QueuedMessageDelivery = QueuedMessageDelivery.AFTER_TURN
)

enum class ModelFamily {
    CLAUDE,
    GEMINI,
    OTHER
}

@Serializable
data class NativeModelContextOption(val name: String, val description: String = "", val expensive: Boolean = false)

@Serializable
data class AiModel(
    val id: String,
    val displayName: String,
    val family: ModelFamily = when {
        id.contains("claude", ignoreCase = true) || displayName.contains("claude", ignoreCase = true) -> ModelFamily.CLAUDE
        else -> ModelFamily.GEMINI
    },
    val supportsThinking: Boolean = id.contains("thinking", ignoreCase = true) || id.contains("flash", ignoreCase = true) || id.contains("pro", ignoreCase = true) || id.contains("high", ignoreCase = true) || id.contains("xhigh", ignoreCase = true) || id.contains("medium", ignoreCase = true) || id.contains("low", ignoreCase = true) || id.contains("max", ignoreCase = true),
    val description: String = "",
    val isDefault: Boolean = false,
    val key: String = "",
    val baseName: String = "",
    val tier: String? = null,
    /** Whether the model reads images: false = text only (the chat warns about attached images), null = not known. */
    val supportsImages: Boolean? = null,
    // Server-reported limits, not the active conversation's effective context window.
    val nativeMaxTokens: Int? = null,
    val nativeMaxOutputTokens: Int? = null,
    val nativeContextOptions: List<NativeModelContextOption> = emptyList()
) {
    companion object {
        val DEFAULT_MODELS = emptyList<AiModel>()

        fun fromApi(id: String, displayName: String?, description: String? = null): AiModel {
            val name = displayName?.takeIf { it.isNotBlank() } ?: formatModelName(id)
            val family = when {
                id.contains("claude", ignoreCase = true) || name.contains("claude", ignoreCase = true) -> ModelFamily.CLAUDE
                else -> ModelFamily.GEMINI
            }
            val thinking = id.contains("thinking", ignoreCase = true) || id.contains("flash", ignoreCase = true) || id.contains("pro", ignoreCase = true) || id.contains("high", ignoreCase = true) || id.contains("xhigh", ignoreCase = true) || id.contains("medium", ignoreCase = true) || id.contains("low", ignoreCase = true) || id.contains("max", ignoreCase = true)
            val desc = description ?: when (family) {
                ModelFamily.CLAUDE -> "通过 Antigravity 使用 Anthropic Claude"
                ModelFamily.GEMINI -> "通过 Antigravity 使用 Google Gemini"
                ModelFamily.OTHER -> "通过 Antigravity 使用的其他模型"
            }
            var baseName = name
            var tier: String? = null
            val tierMatch = PAREN_TIER.find(name)
            if (tierMatch != null) {
                baseName = name.substring(0, tierMatch.range.first).trim()
                tier = when (tierMatch.groupValues[1].lowercase(java.util.Locale.ROOT)) {
                    "extra low" -> "Extra Low"
                    "low" -> "Low"
                    "medium", "med" -> "Medium"
                    "high" -> "High"
                    "xhigh", "extra", "extra high" -> "XHigh"
                    "max" -> "Max"
                    else -> tierMatch.groupValues[1].replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
                }
            }
            return AiModel(
                id = id,
                displayName = name,
                family = family,
                supportsThinking = thinking,
                description = desc,
                key = id,
                baseName = baseName,
                tier = tier
            )
        }

        private fun formatModelName(id: String): String {
            if (id.startsWith("MODEL_", ignoreCase = true)) {
                return "Gemini"
            }
            return id.split("-", "_").joinToString(" ") { part ->
                part.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
            }
        }

        fun findInList(models: List<AiModel>, id: String, fallbackDisplayName: String? = null): AiModel {
            val found = models.find { it.id == id || (it.key.isNotBlank() && it.key.equals(id, ignoreCase = true)) }
            if (found != null) return found
            if (!fallbackDisplayName.isNullOrBlank()) {
                return fromApi(id.ifBlank { "gemini" }, fallbackDisplayName)
            }
            if (id.isNotBlank() && !id.startsWith("MODEL_", ignoreCase = true)) {
                return fromApi(id, null)
            }
            return if (models.isNotEmpty()) models.first() else AiModel("gemini", "Gemini")
        }
    }
}

@Serializable
data class QuotaWindowInfo(
    val window: String = "5h",
    val displayName: String = "",
    val remainingFraction: Float = 1.0f,
    val remainingPct: String = "100.0%",
    val usedPct: String = "0.0%",
    val resetTime: String? = null,
    val countdown: String = "",
    val description: String = ""
)

@Serializable
data class ModelQuotaGroup(
    val groupId: String = "",
    val groupName: String = "",
    val description: String = "",
    val fiveHour: QuotaWindowInfo? = null,
    val weekly: QuotaWindowInfo? = null
)

@Serializable
data class QuotaSummaryResponse(
    val groups: List<ModelQuotaGroup> = emptyList(),
    val lastUpdated: String? = null
)

@Serializable
data class ModelQuota(
    val modelId: String,
    val remainingFraction: Float? = null,
    val resetTime: String? = null,
    val usedPercentage: String? = null,
    val resetCountdown: String? = null,
    val weeklyRemainingFraction: Float? = null,
    val weeklyUsedPercentage: String? = null,
    val weeklyResetCountdown: String? = null,
    /** Share left of the window the chat pill shows (5h or 7d, the user's choice; 7d when there is no 5h limit). */
    val pillFraction: Float? = null,
    val pillIsWeekly: Boolean = false,
    /** The window comes with decimals (Antigravity), shown as "48.8%". */
    val pillOneDecimal: Boolean = false
) {
    val percentage: Int
        get() = remainingFraction?.let { (it * 100).toInt() } ?: 0

    /** Share left the chat pill shows, or null when this model has no limit to show. */
    val pillRemaining: Float?
        get() = pillFraction ?: remainingFraction

    /** The chat pill's text, formatted exactly like the model picker's meters ("48.8%" for Antigravity, "75%" for Claude). */
    val pillText: String?
        get() = pillRemaining?.let { quotaPercentText(it, pillOneDecimal) }
}

@Serializable
data class McpToolInfo(
    val name: String,
    val description: String = "",
    val inputSchema: String = ""
)

@Serializable
data class McpServerSpec(
    val serverName: String,
    val command: String = "",
    val args: List<String> = emptyList(),
    val env: Map<String, String> = emptyMap(),
    val serverUrl: String = "",
    val headers: Map<String, String> = emptyMap(),
    val disabled: Boolean = false,
    val disabledTools: List<String> = emptyList(),
    val cwd: String = ""
)

@Serializable
data class McpServerState(
    val name: String,
    val spec: McpServerSpec? = null,
    val status: String = "MCP_SERVER_STATUS_UNKNOWN",
    val error: String? = null,
    val tools: List<McpToolInfo> = emptyList(),
    val instructions: String? = null,
    val isEnabled: Boolean = true,
    val oauthAvailable: Boolean = false,
    val hasAuthToken: Boolean = false,
    val needsPluginSignIn: Boolean = false,
    val toolErrors: List<String> = emptyList(),
    val serverVersion: String? = null
)

private val TIER_SUFFIX = Regex("-(extra-low|low|medium|med|xhigh|extra-high|extra|max|high)$", RegexOption.IGNORE_CASE)
private val PAREN_TIER = Regex("\\s*\\((Extra Low|Extra High|XHigh|Extra|Max|High|Medium|Low|Med|Thinking)\\)$", RegexOption.IGNORE_CASE)

/** Native AGY's documented short alias. Display only: preserve model ID, key and tier. */
fun agyModelDisplayTitle(title: String): String = title.replace(
    Regex("^Gemini Neon(?=\\s*(?:\\(|$))", RegexOption.IGNORE_CASE),
    "Gemini 4 Neon",
)

/** The model without its Low/Medium/High/XHigh tier: all tiers of a model share one quota, so they move together. */
fun agyModelKey(m: AiModel): String {
    val raw = m.baseName.ifBlank { (m.key.ifBlank { m.id }).replace(TIER_SUFFIX, "") }
    return raw.replace(PAREN_TIER, "").replace(TIER_SUFFIX, "").trim().lowercase(java.util.Locale.ROOT)
}

fun tierRank(label: String): Int = when (label.lowercase()) {
    "extra-low", "extra low" -> 0
    "low" -> 1
    "medium", "med" -> 2
    "high" -> 3
    "xhigh", "extra", "extra high", "extra-high" -> 4
    "max" -> 5
    else -> 6
}

/** One model's tier (Low, Medium, High, XHigh) as a selectable variant. */
data class ModelVariant(
    val model: AiModel,
    val tierLabel: String
)

/** A model with all its thinking tiers. */
data class SubGroupedModel(
    val baseId: String,
    val baseName: String,
    val description: String,
    val family: ModelFamily,
    val variants: List<ModelVariant>
)

private val TIER_LABEL_REGEX = Regex("\\s*\\((Extra Low|Extra High|XHigh|Extra|Max|High|Medium|Low|Med|Thinking)\\)", RegexOption.IGNORE_CASE)

fun groupModelsByBaseName(models: List<AiModel>): List<SubGroupedModel> {
    val map = LinkedHashMap<String, MutableList<AiModel>>()
    for (model in models) map.getOrPut(agyModelKey(model)) { mutableListOf() }.add(model)

    return map.flatMap { (baseId, modelList) ->
        val first = modelList.first()
        val cleanBaseName = agyModelDisplayTitle(first.baseName.ifBlank { first.displayName })
            .replace(TIER_LABEL_REGEX, "")
            .trim()
        val variants = modelList.map { m ->
            val label = TIER_SUFFIX.find(m.key)?.groupValues?.get(1)
                ?: TIER_SUFFIX.find(m.id)?.groupValues?.get(1)
                ?: m.tier?.takeIf { it.isNotBlank() }
                ?: PAREN_TIER.find(m.displayName)?.groupValues?.get(1)
                ?: ""
            val normalized = when (label.lowercase()) {
                "extra-low", "extra low" -> "Extra Low"
                "low" -> "Low"
                "medium", "med" -> "Medium"
                "high" -> "High"
                "xhigh", "extra", "extra high", "extra-high" -> "XHigh"
                "max" -> "Max"
                else -> label
            }
            ModelVariant(m, normalized)
        }
        // A family card is safe only if every member can be reached through its reasoning selector.
        // Otherwise keep the advertised models individually selectable in the full picker.
        if (variants.size > 1 && !variants.areDistinctAgyReasoningTiers()) {
            variants.distinctBy { it.model.id }.map { variant ->
                val model = variant.model
                SubGroupedModel(
                    baseId = "$baseId:${model.id}",
                    baseName = agyModelDisplayTitle(model.displayName),
                    description = model.description,
                    family = model.family,
                    variants = listOf(variant)
                )
            }
        } else listOf(SubGroupedModel(
            baseId = baseId,
            baseName = if (variants.size == 1) agyModelDisplayTitle(first.displayName) else cleanBaseName,
            description = first.description,
            family = first.family,
            variants = variants
        ))
    }
}

/** Only distinct reasoning variants actually advertised for this model are adjustable. */
fun agyReasoningVariants(models: List<AiModel>, modelId: String): List<ModelVariant> {
    val family = groupModelsByBaseName(models).firstOrNull { group -> group.variants.any { it.model.id == modelId } }
        ?: return emptyList()
    return family.variants.takeIf { it.size > 1 && it.areDistinctAgyReasoningTiers() }
        ?.sortedBy { tierRank(it.tierLabel) }.orEmpty()
}

private fun List<ModelVariant>.areDistinctAgyReasoningTiers(): Boolean =
    all { tierRank(it.tierLabel) in 0..5 } &&
        map { tierRank(it.tierLabel) }.distinct().size == size &&
        map { it.model.id }.distinct().size == size
