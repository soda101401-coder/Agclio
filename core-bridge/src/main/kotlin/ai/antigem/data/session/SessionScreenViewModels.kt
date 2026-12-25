package ai.antigem.data.session

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonClassDiscriminator

/**
 * Derived single-snapshot UI projection mirroring Rust `session_runtime::screen_view::SessionScreenView`.
 */
@Serializable
data class SessionScreenView(
    val key: SessionKey,
    val bridgeEpoch: Long = 0L,
    val revision: Long = 0L,
    val title: String? = null,
    val cwd: String? = null,
    val timeline: List<TimelineItem> = emptyList(),
    val activeInteraction: ActiveInteraction? = null,
    val statusHud: StatusHud = StatusHud(),
    val composerPolicy: ComposerPolicy = ComposerPolicy(),
    val banners: List<SessionBanner> = emptyList(),
    val contextState: ContextWindowState = ContextWindowState(),
    val usage: UsageSummary = UsageSummary(),
    val configOptions: List<ConfigOption> = emptyList(),
    val slashCommands: List<SlashCommand> = emptyList(),
    val plans: List<SessionPlan> = emptyList(),
    val updatedAtMs: Long = 0L,
    val runtimeId: String? = null,
)

@Serializable
data class TimelineItem(
    val itemId: String,
    val messageId: String,
    val role: String,
    val turnId: String? = null,
    val contentHash: ULong = 0uL,
    val streaming: Boolean = false,
    val aborted: Boolean = false,
    val updatedAtMs: Long = 0L,
    val kind: TimelineItemKind,
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
@JsonClassDiscriminator("type")
sealed interface TimelineItemKind {
    @Serializable
    @SerialName("text")
    data class Text(val text: String) : TimelineItemKind

    @Serializable
    @SerialName("reasoning")
    data class Reasoning(val text: String) : TimelineItemKind

    @Serializable
    @SerialName("toolCall")
    data class ToolCall(val tool: ToolRecord) : TimelineItemKind
}

@Serializable
data class ActiveInteraction(
    val item: ApprovalItem,
    val remainingCount: Int = 0,
)

@Serializable
data class StatusHud(
    val phase: RunPhase = RunPhase.IDLE,
    val activeTurnId: String? = null,
    val statusText: String? = null,
    val error: String? = null,
    val compacting: Boolean = false,
    val planMode: Boolean = false,
    val queuedCount: Int = 0,
    val queuedItems: List<SessionQueueEntry> = emptyList(),
    val queueDetailsComplete: Boolean = false,
    val pendingApprovalCount: Int = 0,
)

@Serializable
data class ComposerPolicy(
    val canSend: Boolean = true,
    val canCancel: Boolean = false,
    val canSteer: Boolean = false,
    val canQueue: Boolean = false,
    val disabledReason: String? = null,
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
@JsonClassDiscriminator("kind")
sealed interface SessionBanner {
    @Serializable
    @SerialName("archived")
    data object Archived : SessionBanner

    @Serializable
    @SerialName("compacting")
    data object Compacting : SessionBanner

    @Serializable
    @SerialName("pendingApproval")
    data class PendingApproval(val count: Int) : SessionBanner

    @Serializable
    @SerialName("error")
    data class Error(val message: String) : SessionBanner
}
