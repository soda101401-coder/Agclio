package ai.antigem.data.session

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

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
    val runtimeId: String? = null,
) {
    val isRetryable: Boolean?
        get() = ((nativeExt as? JsonObject)?.get("retryable") as? JsonPrimitive)?.booleanOrNull

    val isRevokedOrNonRetryable: Boolean
        get() = isRetryable == false

    val hasAccountMetadata: Boolean
        get() = !accountLabel.isNullOrBlank() || !email.isNullOrBlank()

    val isSignInTimedOut: Boolean
        get() = phase == AuthPhase.ERROR && error.equals("Sign-in timed out", ignoreCase = true)
}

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
    val mcpServers: JsonArray = JsonArray(emptyList()),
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
    val legacyAndroidImported: Boolean = false,
    val providers: List<AcpProviderConfigDto> = emptyList(),
)

@Serializable
data class AcpRegistryMutationRequest(
    val action: String = "upsert",
    val provider: AcpProviderConfigDto? = null,
    val id: String? = null,
    val providers: List<AcpProviderConfigDto> = emptyList(),
)

// 3. Prompt Pipeline (/api/v2/prompts) — snake_case wire schema

@Serializable
data class SlashCommandEntryDto(
    val name: String,
    val description: String = "",
    val template: String,
    val builtin: Boolean = false,
    @SerialName("provider_scope") val providerScope: String? = null,
    @SerialName("plugin_id") val pluginId: String = "",
    val skill: String = "",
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
    val importAndroidLegacy: Boolean? = null,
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

// ── AGY P1 Extras (/api/v2/agy/btw, config, plugins, cloud/projects) ────────

@Serializable
data class AgyBtwV2Request(
    val parentConversationId: String,
    val question: String,
    val cascadeId: String? = null,
    val modelEnum: String? = null,
    val workspaceUri: String? = null,
    val cloudProjectId: String? = null,
    val environmentId: String? = null,
    val runtimeId: String? = null,
    val generation: Long? = null,
)

@Serializable
data class AgyBtwV2Response(
    val success: Boolean = false,
    val parentConversationId: String = "",
    val sideCascadeId: String = "",
    val runtimeId: String = "",
    val accepted: Boolean = false,
)

@Serializable
data class AgyPermissionGrantsV2(
    val allow: List<String> = emptyList(),
    val deny: List<String> = emptyList(),
    val ask: List<String> = emptyList(),
)

@Serializable
data class AgyGlobalConfigV2(
    val autoExecutionPolicy: String = "CASCADE_COMMANDS_AUTO_EXECUTION_UNSPECIFIED",
    val nonWorkspaceFileAccessPolicy: String = "AGENT_SETTING_POLICY_ASK",
    val artifactReviewMode: String = "ARTIFACT_REVIEW_MODE_UNSPECIFIED",
    val enableTerminalSandbox: Boolean = false,
    val secureModeEnabled: Boolean = false,
    val permissionPreset: String = "AGENT_PERMISSION_PRESET_UNSPECIFIED",
    val planningMode: String = "PLANNING_MODE_UNSPECIFIED",
    val globalPermissionGrants: AgyPermissionGrantsV2 = AgyPermissionGrantsV2(),
)

@Serializable
data class AgyConfigUpdateV2Request(
    val autoExecutionPolicy: String? = null,
    val nonWorkspaceFileAccessPolicy: String? = null,
    val artifactReviewMode: String? = null,
    val enableTerminalSandbox: Boolean? = null,
    val planningMode: String? = null,
    val globalPermissionGrants: AgyPermissionGrantsV2? = null,
    val runtimeId: String? = null,
    val generation: Long? = null,
)

@Serializable
data class AgyConfigV2Response(
    val success: Boolean = false,
    val runtimeId: String = "",
    val source: String = "hub",
    val config: AgyGlobalConfigV2 = AgyGlobalConfigV2(),
)

@Serializable
data class AgyNativePluginV2(
    val name: String,
    val version: String? = null,
    val enabled: Boolean? = null,
    val source: String? = null,
    val components: Map<String, List<String>> = emptyMap(),
    val path: String? = null,
    val disabledByAdmin: Boolean = false,
    val killSwitched: Boolean = false,
    val disabledReason: String? = null,
)

@Serializable
data class AgyPluginsV2Response(
    val success: Boolean = false,
    val runtimeId: String = "",
    val plugins: List<AgyNativePluginV2> = emptyList(),
)

@Serializable
data class AgyPluginActionV2Request(
    val action: String,
    val target: String,
    val marketplace: String? = null,
    val runtimeId: String? = null,
)

@Serializable
data class AgyPluginActionV2Response(
    val success: Boolean = false,
    val action: String = "",
    val target: String = "",
    val output: String = "",
    val plugins: List<AgyNativePluginV2> = emptyList(),
)

@Serializable
data class AgyCloudProjectV2(
    val id: String,
    val name: String,
    val repositoryUrl: String? = null,
    val defaultBranch: String? = null,
    val environmentIds: List<String> = emptyList(),
)

@Serializable
data class AgyCloudProjectsV2Response(
    val success: Boolean = false,
    val runtimeId: String = "",
    val projects: List<AgyCloudProjectV2> = emptyList(),
)

// ── Codex & Claude P1 Extras (/api/v2/codex/..., /api/v2/claude/...) ────────

@Serializable
data class CodexCloudWorkspaceV2(
    val id: String,
    val label: String,
    val threadId: String? = null,
    val modelId: String? = null,
    val updatedAtMs: Long = 0L,
)

@Serializable
data class CodexCloudWorkspaceMutationV2Request(
    val action: String = "upsert",
    val id: String? = null,
    val label: String? = null,
    val threadId: String? = null,
    val modelId: String? = null,
    val workspaces: List<CodexCloudWorkspaceV2>? = null,
    val prompt: String? = null,
)

@Serializable
data class CodexCloudWorkspacesV2Response(
    val success: Boolean = false,
    val profile: String = "default",
    val workspaces: List<CodexCloudWorkspaceV2> = emptyList(),
    val argv: List<String>? = null,
)

@Serializable
data class CodexGoalV2(
    val threadId: String,
    val objective: String = "",
    val status: String = "active",
    val tokenBudget: Long? = null,
    val tokensUsed: Long = 0L,
    val timeUsedSeconds: Long = 0L,
    val updatedAtMs: Long = 0L,
)

@Serializable
data class CodexGoalV2Request(
    val threadId: String,
    val argument: String = "",
    val forceObjective: Boolean = false,
    val tokenBudget: Long? = null,
)

@Serializable
data class CodexGoalV2Response(
    val success: Boolean = false,
    val profile: String = "default",
    val action: String = "",
    val rpcMethod: String = "",
    val rpcParams: JsonElement = JsonNull,
    val goal: CodexGoalV2? = null,
    val summary: String = "",
)

@Serializable
data class ClaudeQuotaWindowV2(
    val label: String,
    val remaining: Float,
    val usedPercent: Double,
    val resetIso: String? = null,
)

@Serializable
data class ClaudeQuotaGroupV2(
    val id: String,
    val title: String,
    val fiveHour: ClaudeQuotaWindowV2? = null,
    val weekly: List<ClaudeQuotaWindowV2> = emptyList(),
)

@Serializable
data class ClaudeQuotaGroupsV2Response(
    val success: Boolean = false,
    val profile: String = "default",
    val subscriptionType: String? = null,
    val rateLimitsAvailable: Boolean = false,
    val groups: List<ClaudeQuotaGroupV2> = emptyList(),
)

@Serializable
data class ClaudeVoiceTokenStatusV2(
    val available: Boolean = false,
    val status: String = "missing_credentials",
    val accessToken: String? = null,
    val expiresAtMs: Long? = null,
    val needsRefresh: Boolean = false,
    val subscriptionType: String? = null,
)

@Serializable
data class ClaudeVoiceTokenV2Response(
    val success: Boolean = false,
    val token: ClaudeVoiceTokenStatusV2 = ClaudeVoiceTokenStatusV2(),
)

// ── WebPreview, DSH Pricing & Extensions Marketplace (/api/v2/...) ──────────

@Serializable
data class WebPreviewSessionV2(
    val id: String,
    val url: String,
    val port: Int? = null,
    val title: String = "",
    val viewport: String = "mobile",
    val active: Boolean = true,
    val attached: Boolean = false,
    val consoleErrors: Int = 0,
    val networkErrors: Int = 0,
    val hmrStatus: String = "",
    val colorScheme: String = "system",
    val networkSim: String = "normal",
    val label: String? = null,
    val runtimeId: String? = null,
    val createdAtMs: Long = 0L,
    val updatedAtMs: Long = 0L,
)

@Serializable
data class WebPreviewUpsertV2Request(
    val id: String? = null,
    val url: String,
    val port: Int? = null,
    val title: String? = null,
    val viewport: String? = null,
    val active: Boolean? = null,
    val attached: Boolean? = null,
    val consoleErrors: Int? = null,
    val networkErrors: Int? = null,
    val hmrStatus: String? = null,
    val colorScheme: String? = null,
    val networkSim: String? = null,
    val label: String? = null,
    val runtimeId: String? = null,
)

@Serializable
data class WebPreviewSessionsV2Response(
    val success: Boolean = false,
    val profile: String = "default",
    val session: WebPreviewSessionV2? = null,
    val sessions: List<WebPreviewSessionV2> = emptyList(),
    val removed: Int? = null,
    val updatedAtMs: Long = 0L,
)

@Serializable
data class DshPerMillionRatesV2(
    val cacheHit: Double = 0.0,
    val cacheMiss: Double = 0.0,
    val output: Double = 0.0,
)

@Serializable
data class DshPricingWindowV2(
    val timestampMs: Long = 0L,
    val isPeak: Boolean = false,
    val window: String = "off_peak",
    val multiplier: Double = 0.5,
    val isWeekend: Boolean = false,
    val isHoliday: Boolean = false,
    val beijingDate: String = "",
    val beijingHour: Int = 0,
    val peakWindowsBeijing: List<String> = emptyList(),
    val peakWindowsUtc: List<String> = emptyList(),
)

@Serializable
data class DshPricingEstimateV2(
    val modelCanonicalId: String = "",
    val currency: String = "CNY",
    val ratesPerMillion: DshPerMillionRatesV2 = DshPerMillionRatesV2(),
    val estimatedCost: Double? = null,
)

@Serializable
data class DshModelPricingRowV2(
    val canonicalId: String,
    val cnyOffPeak: DshPerMillionRatesV2 = DshPerMillionRatesV2(),
    val cnyPeak: DshPerMillionRatesV2 = DshPerMillionRatesV2(),
    val usdOffPeak: DshPerMillionRatesV2 = DshPerMillionRatesV2(),
    val usdPeak: DshPerMillionRatesV2 = DshPerMillionRatesV2(),
)

@Serializable
data class DshPricingV2Response(
    val success: Boolean = false,
    val window: DshPricingWindowV2 = DshPricingWindowV2(),
    val estimate: DshPricingEstimateV2? = null,
    val models: List<DshModelPricingRowV2> = emptyList(),
)

@Serializable
data class MarketplaceExtensionV2(
    val id: String,
    val name: String,
    val source: String = "",
    val description: String? = null,
    val version: String? = null,
    val author: String? = null,
    val category: String? = null,
    val homepage: String? = null,
    val installed: Boolean = false,
    val enabled: Boolean = false,
    val logoUrl: String? = null,
    val keywords: List<String> = emptyList(),
)

@Serializable
data class InstalledExtensionRecordV2(
    val id: String,
    val source: String = "",
    val version: String? = null,
    val enabled: Boolean = true,
    val updatedAtMs: Long = 0L,
)

@Serializable
data class MarketplaceV2Response(
    val success: Boolean = false,
    val profile: String = "default",
    val fromCache: Boolean = false,
    val entries: List<MarketplaceExtensionV2> = emptyList(),
    val installed: List<InstalledExtensionRecordV2> = emptyList(),
    val updatedAtMs: Long = 0L,
    val logoMap: Map<String, String> = emptyMap(),
)

@Serializable
data class MarketplaceMutationV2Request(
    val action: String,
    val id: String? = null,
    val source: String? = null,
    val version: String? = null,
    val installed: List<InstalledExtensionRecordV2>? = null,
)

// Preflight & Runtime Lifecycle (/api/v2/preflight, /api/v2/runtime/lifecycle)

@Serializable
enum class RuntimeLifecycleMode {
    @SerialName("on_demand") ON_DEMAND,
    @SerialName("keep_warm") KEEP_WARM,
}

@Serializable
data class RuntimeLifecyclePolicy(
    val mode: RuntimeLifecycleMode = RuntimeLifecycleMode.ON_DEMAND,
    val idleReapSecs: Long = 180L,
    val strategy: String? = null,
)

@Serializable
data class RuntimeLifecycleUpdateRequest(
    val mode: RuntimeLifecycleMode? = null,
    val idleReapSecs: Long? = null,
    val strategy: String? = null,
)

@Serializable
data class RuntimeSlotState(
    val activeCount: Int = 0,
    val state: String = "sleeping",
) {
    val isWarm: Boolean get() = state.equals("warm", ignoreCase = true) || activeCount > 0
}

@Serializable
data class RuntimeLifecycleResponse(
    val success: Boolean = false,
    val lifecycle: RuntimeLifecyclePolicy = RuntimeLifecyclePolicy(),
    val runtimes: Map<String, RuntimeSlotState> = emptyMap(),
)

/**
 * Structured error from the Rust local bridge preserving string/numeric `DriverError` codes
 * and the `wakeRequired` / `RUNTIME_SLEEPING` signal while remaining an [java.io.IOException].
 */
class BridgeApiException(
    message: String,
    val code: String? = null,
    val numericCode: Int? = null,
    val wakeRequired: Boolean = false,
    val httpStatus: Int? = null,
    val outcome: String? = null,
    cause: Throwable? = null,
) : java.io.IOException(message, cause) {
    val isRuntimeSleeping: Boolean
        get() = wakeRequired || code.equals("RUNTIME_SLEEPING", ignoreCase = true)
    val isAuthRequired: Boolean
        get() = code.equals("AUTH_REQUIRED", ignoreCase = true) || httpStatus == 401
    val isCliNotFound: Boolean
        get() = code.equals("CLI_NOT_FOUND", ignoreCase = true)
    val isStartupTimeout: Boolean
        get() = code.equals("STARTUP_TIMEOUT", ignoreCase = true)
}

@Serializable
data class PreflightToolStatus(
    val installed: Boolean = false,
    val path: String? = null,
)

@Serializable
data class PreflightEnvironment(
    val os: String = "",
    val arch: String = "",
    val tools: Map<String, PreflightToolStatus> = emptyMap(),
)

@Serializable
data class PreflightProviderStatus(
    val provider: String,
    val protocol: String = "",
    val binaryInstalled: Boolean? = null,
    val authPhase: AuthPhase = AuthPhase.UNKNOWN,
    val authError: String? = null,
    val nextAction: String = "probe_or_login",
) {
    /** Maps Rust AuthPhase into the canonical ACP v2 UI auth state. */
    fun canonicalAuthState(): String = when (authPhase) {
        AuthPhase.SIGNED_IN -> "authenticated"
        AuthPhase.SIGNED_OUT, AuthPhase.EXPIRED, AuthPhase.ERROR -> "unauthenticated"
        AuthPhase.UNKNOWN, AuthPhase.SIGNING_IN -> "unknown"
    }
}

@Serializable
data class PreflightResponse(
    val success: Boolean = false,
    val profile: String = "default",
    val lifecycle: RuntimeLifecyclePolicy = RuntimeLifecyclePolicy(),
    val environment: PreflightEnvironment = PreflightEnvironment(),
    val providers: List<PreflightProviderStatus> = emptyList(),
)

@Serializable
data class PrewarmProvidersRequest(
    val providers: List<ProviderId>,
    val mode: String = "sweep",
    val profile: String? = null,
    val runtimeId: String? = null,
    val cwd: String? = null,
    val force: Boolean = false,
)

@Serializable
data class PrewarmProviderResultDto(
    val provider: ProviderId,
    val status: String = "",
    val parked: Boolean = false,
    val error: String? = null,
)

@Serializable
data class PrewarmProvidersResponse(
    val success: Boolean = false,
    val mode: String = "sweep",
    val profile: String = "default",
    val warmedCount: Int = 0,
    val stoppedReason: String? = null,
    val results: List<PrewarmProviderResultDto> = emptyList(),
)
