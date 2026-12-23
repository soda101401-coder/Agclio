package ai.antigem.data.agent.paseo

import org.json.JSONObject

/**
 * Optional bridge contract allowing [PaseoChatBackend] to delegate connection config,
 * probe/connect/disconnect, providers snapshot, `prepareTeam`, and orchestration toggles
 * to Rust `local-bridge` (`/api/v2/paseo/...`) without coupling `:agent-paseo` to `:core-bridge`.
 */
interface PaseoV2Bridge {
    suspend fun updateConfig(config: PaseoConnectionConfig): Result<Unit>
    suspend fun status(): Result<PaseoV2StatusSnapshot>
    suspend fun connect(
        probeOnly: Boolean = false,
        refreshProviders: Boolean = false,
        runtimeId: String? = null,
        cwd: String? = null,
    ): Result<PaseoV2ConnectSnapshot>
    suspend fun disconnect(): Result<Unit>
    suspend fun providers(
        cwd: String? = null,
        refresh: Boolean = false,
        runtimeId: String? = null,
    ): Result<List<JSONObject>>
    suspend fun prepareTeam(
        providerId: String,
        runtimeId: String? = null,
        cwd: String? = null,
    ): Result<PaseoV2PrepareTeamSnapshot>
    suspend fun setOrchestration(
        enabled: Boolean,
        runtimeId: String? = null,
    ): Result<Boolean>
}

data class PaseoV2StatusSnapshot(
    val daemonOnline: Boolean = false,
    val handshakeSuccessful: Boolean = false,
    val authenticationSuccessful: Boolean = false,
    val toolsInjected: Boolean? = null,
    val error: String? = null,
)

data class PaseoV2ConnectSnapshot(
    val handshakeSuccessful: Boolean = false,
    val authenticationSuccessful: Boolean = false,
    val toolsInjected: Boolean? = null,
    val error: String? = null,
)

data class PaseoV2PrepareTeamSnapshot(
    val providerId: String,
    val providerAvailable: Boolean,
    val toolsInjected: Boolean,
    val ready: Boolean,
    val models: List<JSONObject> = emptyList(),
)
