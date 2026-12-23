package ai.antigem.data.session

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

// 1. Auth Catalog (/api/v2/auth) — camelCase wire schema

@Serializable
enum class AuthPhase {
    @SerialName("unknown") UNKNOWN,
    @SerialName("signedOut") SIGNED_OUT,
    @SerialName("signingIn") SIGNING_IN,
    @SerialName("signedIn") SIGNED_IN,
    @SerialName("expired") EXPIRED,
    @SerialName("error") ERROR,
}

@Serializable
data class QuotaWindow(
    val id: String,
    val label: String? = null,
    val usedPercent: Double? = null,
    val remainingPercent: Double? = null,
    val windowDurationMins: Long? = null,
    val resetsAtMs: Long? = null,
)

@Serializable
data class ProviderAuthStatus(
    val provider: ProviderId,
    val profile: String,
    val phase: AuthPhase = AuthPhase.UNKNOWN,
    val accountLabel: String? = null,
    val email: String? = null,
    val plan: String? = null,
    val balance: JsonElement? = null,
    val quotas: List<QuotaWindow> = emptyList(),
    val authMode: String? = null,
    val loginUrl: String? = null,
    val error: String? = null,
    val nativeExt: JsonElement = JsonNull,
    val updatedAtMs: Long = 0L,
)

@Serializable
data class AuthStatusUpdateRequest(
    val provider: ProviderId,
    val profile: String? = null,
    val phase: AuthPhase? = null,
    val accountLabel: String? = null,
    val email: String? = null,
    val plan: String? = null,
    val balance: JsonElement? = null,
    val quotas: List<QuotaWindow>? = null,
    val authMode: String? = null,
    val loginUrl: String? = null,
    val error: String? = null,
    val nativeExt: JsonElement? = null,
    val probeOnly: Boolean = false,
)

@Serializable
data class AuthLoginRequest(
    val provider: ProviderId,
    val profile: String? = null,
    val authMode: String? = null,
    val loginUrl: String? = null,
    val accountLabel: String? = null,
    val nativeExt: JsonElement? = null,
)

@Serializable
data class AuthLogoutRequest(
    val provider: ProviderId,
    val profile: String? = null,
    val nativeExt: JsonElement? = null,
)

@Serializable
data class AuthStatusResponse(
    val success: Boolean = false,
    val profile: String = "default",
    val status: ProviderAuthStatus,
)

@Serializable
data class AuthStatusListResponse(
    val success: Boolean = false,
    val profile: String = "default",
    val status: ProviderAuthStatus? = null,
    val statuses: List<ProviderAuthStatus> = emptyList(),
)

// 2. ACP Discovery & Registry (/api/v2/acp) — camelCase wire schema

@Serializable
enum class AcpProviderSource {
    @SerialName("manual") MANUAL,
    @SerialName("managed") MANAGED,
    @SerialName("path") PATH,
    @SerialName("npm") NPM,
}

@Serializable
data class AcpProviderConfigDto(
    val id: String = "",
    val name: String,
    val command: List<String>,
    val directory: String = "",
    val environment: Map<String, String> = emptyMap(),
    val enabled: Boolean = true,
    val registryId: String? = null,
    val usesAgyAccount: Boolean = false,
    val iconUrl: String? = null,
    val version: String? = null,
    val managedInstallDir: String? = null,
    val detectedRuntimeId: String? = null,
    val source: AcpProviderSource = AcpProviderSource.MANUAL,
)

@Serializable
data class AcpDiscoverResponse(
    val success: Boolean = false,
    val runtimeId: String = "local",
    val providers: List<AcpProviderConfigDto> = emptyList(),
    val savedCount: Int = 0,
    val discoveredCount: Int = 0,
)

@Serializable
data class AcpRegistryResponse(
    val success: Boolean = false,
    val schemaVersion: Int = 1,
    val updatedAtMs: Long = 0L,
    val providers: List<AcpProviderConfigDto> = emptyList(),
)

@Serializable
data class AcpRegistryMutationRequest(
    val action: String = "upsert",
    val provider: AcpProviderConfigDto? = null,
    val id: String? = null,
)

// 3. Prompt Pipeline (/api/v2/prompts) — snake_case wire schema

@Serializable
data class SlashCommandEntryDto(
    val name: String,
    val description: String = "",
    val template: String,
    val builtin: Boolean = false,
    @SerialName("provider_scope") val providerScope: String? = null,
)

@Serializable
enum class ContextFrequency {
    @SerialName("first_turn") FIRST_TURN,
    @SerialName("every_turn") EVERY_TURN,
    @SerialName("manual") MANUAL,
}

@Serializable
data class GlobalContextEntryDto(
    val id: String,
    val title: String = "",
    val content: String,
    val enabled: Boolean = true,
    val frequency: ContextFrequency = ContextFrequency.FIRST_TURN,
    @SerialName("updated_at_ms") val updatedAtMs: Long = 0L,
)

@Serializable
data class ExpandPromptRequest(
    val profile: String? = null,
    val provider: String? = null,
    @SerialName("conversation_id") val conversationId: String? = null,
    @SerialName("raw_text") val rawText: String,
    @SerialName("is_first_turn") val isFirstTurn: Boolean = false,
    @SerialName("memory_snippets") val memorySnippets: List<String> = emptyList(),
)

/**
 * Response of `POST /api/v2/prompts/expand`.
 * Note: Rust returns this object directly on HTTP 200 without a `success` wrapper field.
 */
@Serializable
data class ExpandPromptResponse(
    @SerialName("expanded_text") val expandedText: String,
    @SerialName("matched_slash") val matchedSlash: String? = null,
    @SerialName("injected_context_ids") val injectedContextIds: List<String> = emptyList(),
)

@Serializable
data class SlashCommandsResponse(
    val success: Boolean = false,
    val profile: String = "default",
    val commands: List<SlashCommandEntryDto> = emptyList(),
)

@Serializable
data class GlobalContextsResponse(
    val success: Boolean = false,
    val profile: String = "default",
    val entries: List<GlobalContextEntryDto> = emptyList(),
)

// ── Paseo Connection & Control (/api/v2/paseo/*) ─────────────────────────────

@Serializable
data class PaseoV2Config(
    val enabled: Boolean = true,
    val mode: String = "AUTO",
    val endpoint: String = "ws://127.0.0.1:6767/ws",
    val authMode: String = "LOCAL_CREDENTIAL",
    val dataDirectory: String = "",
    val hasPassword: Boolean = false,
    val hasLocalCredential: Boolean = false,
    val consoleUrl: String? = null,
    val localHostAvailable: Boolean = false,
)

@Serializable
data class PaseoV2ConfigUpdateRequest(
    val enabled: Boolean? = null,
    val mode: String? = null,
    val endpoint: String? = null,
    val authMode: String? = null,
    val dataDirectory: String? = null,
    val password: String? = null,
    val clearPassword: Boolean? = null,
    val localCredential: String? = null,
    val clearLocalCredential: Boolean? = null,
)

@Serializable
data class PaseoV2ConfigResponse(
    val success: Boolean = false,
    val config: PaseoV2Config = PaseoV2Config(),
)

@Serializable
data class PaseoV2ServerInfo(
    val serverId: String? = null,
    val version: String? = null,
    val protocolVersion: Long? = null,
    val features: List<String> = emptyList(),
    val capabilities: JsonElement = JsonNull,
    val binaryChunkingV1: Boolean = false,
)

@Serializable
data class PaseoV2Status(
    val mode: String = "AUTO",
    val endpoint: String = "ws://127.0.0.1:6767/ws",
    val enabled: Boolean = true,
    val localHostAvailable: Boolean = false,
    val daemonOnline: Boolean = false,
    val handshakeSuccessful: Boolean = false,
    val authenticationSuccessful: Boolean = false,
    val serverVersion: String? = null,
    val protocolVersion: Long? = null,
    val serverFeatures: List<String> = emptyList(),
    val serverCapabilities: JsonElement = JsonNull,
    val toolsInjected: Boolean? = null,
    val providerCount: Int = 0,
    val error: String? = null,
)

@Serializable
data class PaseoV2StatusResponse(
    val success: Boolean = false,
    val status: PaseoV2Status = PaseoV2Status(),
)

@Serializable
data class PaseoV2ConnectResponse(
    val success: Boolean = false,
    val probeOnly: Boolean = false,
    val status: PaseoV2Status = PaseoV2Status(),
    val serverInfo: PaseoV2ServerInfo? = null,
    val providers: List<JsonObject>? = null,
)

@Serializable
data class PaseoV2ProvidersResponse(
    val success: Boolean = false,
    val providers: List<JsonObject> = emptyList(),
)

@Serializable
data class PaseoV2PrepareTeamResponse(
    val success: Boolean = false,
    val providerId: String = "",
    val providerAvailable: Boolean = false,
    val toolsInjected: Boolean = false,
    val ready: Boolean = false,
    val models: List<JsonObject> = emptyList(),
)

@Serializable
data class PaseoV2OrchestrationResponse(
    val success: Boolean = false,
    val toolsInjected: Boolean = false,
)
