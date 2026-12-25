package ai.antigem.data.agent.acp

import ai.antigem.data.agent.BackgroundTurnPhase
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.UUID

/** Pure terminal stop-reason mapping (kept for CodexBackgroundEvidenceTest). */
internal fun acpBackgroundTerminal(stopReason: String?): BackgroundTurnPhase? = when (stopReason) {
    "end_turn" -> BackgroundTurnPhase.COMPLETED
    "cancelled", "max_tokens", "max_turn_requests", "refusal" -> BackgroundTurnPhase.INTERRUPTED
    else -> null
}

enum class AcpDraftModelsPhase { LOADING, READY, UNSUPPORTED, FAILED }

data class AcpDraftModelsUi(
    val conversationId: String,
    val phase: AcpDraftModelsPhase,
    val models: List<AiModel> = emptyList(),
    val modelId: String = "",
    val pending: Boolean = false,
)

class AcpDraftModels {
    private val mutableUi = MutableStateFlow<AcpDraftModelsUi?>(null)
    val ui: StateFlow<AcpDraftModelsUi?> = mutableUi.asStateFlow()

    fun canLoad(@Suppress("UNUSED_PARAMETER") id: String): Boolean = false
    fun current(id: String, latest: AcpDraftModelsUi? = mutableUi.value): AcpDraftModelsUi? =
        latest?.takeIf { it.conversationId == id }
    fun load(@Suppress("UNUSED_PARAMETER") id: String) = Unit
    fun select(@Suppress("UNUSED_PARAMETER") id: String, @Suppress("UNUSED_PARAMETER") model: String): Boolean = false
    fun clear() { mutableUi.value = null }
}

class AcpFirstPrompt internal constructor(
    internal val ownsConnection: () -> Boolean,
    internal val beginWire: () -> Boolean,
)

class AcpOpeningSession internal constructor(
    private val awaitPrompt: suspend (() -> Boolean) -> AcpFirstPrompt?,
) {
    suspend fun awaitPrompt(beginWire: () -> Boolean): AcpFirstPrompt? = awaitPrompt.invoke(beginWire)
}

/** Read-only native transcript; its IDs are not application conversation IDs. */
@Serializable
data class AcpNativeChildSession(
    val sessionId: String,
    val parentId: String,
    val metadata: JsonObject,
    val entries: List<AcpNativeChildEntry>,
    val historicalUpdates: Map<String, JsonObject>,
    val currentUpdates: Map<String, JsonObject>,
    val connected: Boolean,
    val priorTranscripts: List<List<AcpNativeChildEntry>> = emptyList(),
    @Transient val resumedFromCache: Boolean = false,
)

@Serializable
sealed interface AcpNativeChildEntry {
    @Serializable
    @SerialName("chat")
    data class Message(val message: ChatMessage, val nativeMessageId: String? = null) : AcpNativeChildEntry

    @Serializable
    @SerialName("directed")
    data class Directed(val message: AcpSessionMessage) : AcpNativeChildEntry
}

@Serializable
data class AcpTranscript(
    val conversation: Conversation,
    val provider: AcpProvider,
    val messages: List<ChatMessage> = emptyList(),
    val initialization: JsonObject? = null,
    val setup: JsonObject? = null,
    val authentication: JsonObject? = null,
    val accountIdentity: String? = null,
    val updates: List<JsonObject> = emptyList(),
    val turnResults: List<JsonObject> = emptyList(),
    val runtimeId: String? = null,
    val nativeSessionDirectory: String? = null,
    val previousMessageCount: Int = 0,
    val continuationPending: Boolean = false,
    val selectedMode: String? = null,
    val agyDisabledTools: List<String>? = null,
    val contextUsageAtMs: Long = 0L,
    val nativeChildrenHistory: List<AcpNativeChildSession> = emptyList(),
    val nativeDirectedHistory: List<AcpSessionMessage> = emptyList(),
    val unconfirmedSupplementIds: Set<String> = emptySet(),
    val pendingTeamRows: Map<String, Boolean> = emptyMap(),
    @Transient val awaitingFirstPrompt: Boolean = false,
) {
    val hasHistory: Boolean
        get() = !awaitingFirstPrompt && (conversation.sessionId.isNotBlank() || messages.isNotEmpty())
}

data class AcpApproval(
    val request: JsonObject,
    val reply: CompletableDeferred<JsonObject>,
    val id: String = UUID.randomUUID().toString(),
) {
    val nativeSessionId: String?
        get() = ((request["params"] as? JsonObject)?.get("sessionId") as? JsonPrimitive)
            ?.takeIf { it.isString }?.content
}

data class AcpElicitation(
    val form: AcpElicitationForm?,
    val reply: CompletableDeferred<JsonObject>,
    val id: String = UUID.randomUUID().toString(),
    val nativeSessionId: String? = null,
    val urlRequest: AcpUrlElicitation? = null,
    val agentName: String = "",
    val requestScopeId: JsonElement? = null,
    val connectionRevision: Long = 0,
)

data class AcpCatalogResult(
    val catalog: List<AcpCatalogEntry>,
    val registryAvailable: Boolean,
)

data class AgyAcpAccount(
    val runtimeId: String,
    val state: String?,
    val email: String?,
    val offersGoogleLogin: Boolean,
    val canLogout: Boolean,
    val version: String?,
    val verifiedSession: Boolean = false,
    val verificationError: String? = null,
    val offersEnterpriseLogin: Boolean = false,
)
