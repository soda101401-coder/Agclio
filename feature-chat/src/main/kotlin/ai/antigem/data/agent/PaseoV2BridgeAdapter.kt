package ai.antigem.data.agent

import ai.antigem.data.agent.paseo.PaseoConnectionConfig
import ai.antigem.data.agent.paseo.PaseoV2Bridge
import ai.antigem.data.agent.paseo.PaseoV2ConnectSnapshot
import ai.antigem.data.agent.paseo.PaseoV2PrepareTeamSnapshot
import ai.antigem.data.agent.paseo.PaseoV2StatusSnapshot
import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.hasSharedBridgeCapability
import ai.antigem.data.session.AgclioSessionClient
import ai.antigem.data.session.AgclioV2ServicesClient
import ai.antigem.data.session.PaseoV2ConfigUpdateRequest
import org.json.JSONObject
import java.io.IOException

/** Adapts [AgclioV2ServicesClient] (`/api/v2/paseo/...`) to [PaseoV2Bridge] for [ai.antigem.data.agent.paseo.PaseoChatBackend]. */
internal class PaseoV2BridgeAdapter(
    private val v2Services: AgclioV2ServicesClient,
) : PaseoV2Bridge {
    private fun ensureBridgeAvailable(): Boolean =
        RustPublicServices.hasSharedBridgeCapability(AgclioSessionClient.CAPABILITY)

    private fun <T> unavailable(): Result<T> =
        Result.failure(IOException("Rust session-runtime-v2 bridge is unavailable"))

    override suspend fun updateConfig(config: PaseoConnectionConfig): Result<Unit> {
        if (!ensureBridgeAvailable()) return unavailable()
        return v2Services.paseoUpdateConfig(
            PaseoV2ConfigUpdateRequest(
                enabled = config.enabled,
                mode = config.mode.name,
                endpoint = config.endpoint,
                authMode = config.authMode.name,
                dataDirectory = config.dataDirectory,
                password = config.password,
                clearPassword = config.password.isNullOrBlank(),
                localCredential = config.localCredential,
                clearLocalCredential = config.localCredential.isNullOrBlank(),
            ),
        ).map { Unit }
    }

    override suspend fun status(): Result<PaseoV2StatusSnapshot> {
        if (!ensureBridgeAvailable()) return unavailable()
        return v2Services.paseoStatus().map { st ->
            PaseoV2StatusSnapshot(
                daemonOnline = st.daemonOnline,
                handshakeSuccessful = st.handshakeSuccessful,
                authenticationSuccessful = st.authenticationSuccessful,
                toolsInjected = st.toolsInjected,
                error = st.error,
            )
        }
    }

    override suspend fun connect(
        probeOnly: Boolean,
        refreshProviders: Boolean,
        runtimeId: String?,
        cwd: String?,
    ): Result<PaseoV2ConnectSnapshot> {
        if (!ensureBridgeAvailable()) return unavailable()
        return v2Services.paseoConnect(
            probeOnly = probeOnly,
            refreshProviders = refreshProviders,
            runtimeId = runtimeId,
            cwd = cwd,
        ).map { resp ->
            PaseoV2ConnectSnapshot(
                handshakeSuccessful = resp.status.handshakeSuccessful,
                authenticationSuccessful = resp.status.authenticationSuccessful,
                toolsInjected = resp.status.toolsInjected,
                error = resp.status.error,
            )
        }
    }

    override suspend fun disconnect(): Result<Unit> {
        if (!ensureBridgeAvailable()) return unavailable()
        return v2Services.paseoDisconnect().map { Unit }
    }

    override suspend fun providers(
        cwd: String?,
        refresh: Boolean,
        runtimeId: String?,
    ): Result<List<JSONObject>> {
        if (!ensureBridgeAvailable()) return unavailable()
        return v2Services.paseoProviders(
            cwd = cwd,
            refresh = refresh,
            runtimeId = runtimeId,
        ).map { list -> list.map { JSONObject(it.toString()) } }
    }

    override suspend fun prepareTeam(
        providerId: String,
        runtimeId: String?,
        cwd: String?,
    ): Result<PaseoV2PrepareTeamSnapshot> {
        if (!ensureBridgeAvailable()) return unavailable()
        return v2Services.paseoPrepareTeam(
            providerId = providerId,
            runtimeId = runtimeId,
            cwd = cwd,
        ).map { resp ->
            PaseoV2PrepareTeamSnapshot(
                providerId = resp.providerId,
                providerAvailable = resp.providerAvailable,
                toolsInjected = resp.toolsInjected,
                ready = resp.ready,
                models = resp.models.map { JSONObject(it.toString()) },
            )
        }
    }

    override suspend fun setOrchestration(
        enabled: Boolean,
        runtimeId: String?,
    ): Result<Boolean> {
        if (!ensureBridgeAvailable()) return unavailable()
        return v2Services.paseoSetOrchestration(enabled = enabled, runtimeId = runtimeId)
    }
}
