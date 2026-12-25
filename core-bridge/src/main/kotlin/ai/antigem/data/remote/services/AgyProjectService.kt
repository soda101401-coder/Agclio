package ai.antigem.data.remote.services

import android.util.Log
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.AgyHubClient.GlobalPermissionGrants
import ai.antigem.data.remote.AgyHubClient.GlobalUserSettings
import exa.language_server_pb.DeleteMediaArtifactRequest
import exa.language_server_pb.JetboxSubscribeToStateRequest
import exa.language_server_pb.JetboxWriteStateRequest
import exa.language_server_pb.JetboxState_UserSettings
import exa.language_server_pb.Media
import exa.language_server_pb.PermissionGrants
import exa.language_server_pb.PermissionGrantsConfig
import exa.language_server_pb.PlanningMode
import exa.language_server_pb.ReadFileRequest
import exa.language_server_pb.SaveMediaAsArtifactRequest
import exa.language_server_pb.UserConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okio.ByteString
import okio.ByteString.Companion.decodeBase64

/**
 * Dedicated RPC service for workspace projects, global user settings, file reading, and media artifacts.
 * Uses typed Square Wire AgyLanguageService gRPC client.
 */
class AgyProjectService {
    private val settingsWriteMutex = Mutex()

    companion object {
        private const val TAG = "AgyProjectService"
        val instance by lazy { AgyProjectService() }
    }

    private fun toPlanningModeProto(raw: String): PlanningMode =
        when (raw.trim().uppercase()) {
            "PLANNING_MODE_ON", "ON", "PLAN", "TRUE" -> PlanningMode.PLANNING_MODE_ON
            "PLANNING_MODE_OFF", "OFF", "BUILD", "FALSE" -> PlanningMode.PLANNING_MODE_OFF
            "PLANNING_MODE_UNSPECIFIED", "UNSPECIFIED" -> PlanningMode.PLANNING_MODE_UNSPECIFIED
            else -> enumValueOf(raw.trim())
        }

    private fun formatReadFileUri(uri: String): String =
        if (uri.startsWith("file://") || uri.startsWith("http://") || uri.startsWith("https://")) {
            uri
        } else {
            "file://$uri"
        }

    /**
     * Reads a file via LanguageServerService/ReadFile RPC.
     * Returns raw binary bytes directly without Base64 encoding.
     */
    suspend fun readFileBytes(
        uri: String,
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<ByteArray> = withContext(Dispatchers.IO) {
        val req = ReadFileRequest(uri = formatReadFileUri(uri))
        withAgyHubAccount(hubUrl) { it.ReadFile().execute(req) }.map { res ->
            res.content.toByteArray()
        }
    }

    /**
     * Reads a file via LanguageServerService/ReadFile RPC.
     * Returns base64 encoded content string.
     */
    suspend fun readFileAsBase64(
        uri: String,
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<String> = withContext(Dispatchers.IO) {
        val req = ReadFileRequest(uri = formatReadFileUri(uri))
        withAgyHubAccount(hubUrl) { it.ReadFile().execute(req) }.map { res ->
            res.content.base64()
        }
    }

    /**
     * Deletes a media artifact file on the host.
     */
    suspend fun deleteMediaArtifact(
        uri: String,
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val req = DeleteMediaArtifactRequest(uri = uri)
        withAgyHubAccount(hubUrl) { it.DeleteMediaArtifact().execute(req); Unit }
    }

    private fun parseGlobalUserSettings(userSettings: JetboxState_UserSettings): GlobalUserSettings {
        val autoExec = userSettings.auto_execution_policy.name
        val fileAccess = userSettings.non_workspace_file_access_policy.name.takeUnless {
            it == "AGENT_SETTING_POLICY_UNSPECIFIED"
        } ?: if (userSettings.allow_agent_access_non_workspace_files) {
            "AGENT_SETTING_POLICY_ALLOW"
        } else {
            "AGENT_SETTING_POLICY_ASK"
        }
        val artifactReview = userSettings.artifact_review_mode.name
        val sandbox = userSettings.enable_terminal_sandbox
        val grants = userSettings.global_permission_grants
        return GlobalUserSettings(
            autoExecutionPolicy = autoExec,
            nonWorkspaceFileAccessPolicy = fileAccess,
            artifactReviewMode = artifactReview,
            enableTerminalSandbox = sandbox,
            globalPermissionGrants = GlobalPermissionGrants(
                allow = grants?.allow ?: emptyList(),
                deny = grants?.deny ?: emptyList(),
                ask = grants?.ask ?: emptyList()
            ),
            planningMode = userSettings.planning_mode.name
        )
    }

    /**
     * Fetches live daemon user settings snapshot by subscribing to JetboxSubscribeToState.
     * When [waitUntil] is provided, waits up to [timeoutMs] for an asynchronously published
     * frame matching [waitUntil] instead of returning a stale pre-write frame.
     */
    suspend fun fetchGlobalUserSettings(
        hubUrl: String = AuthPreferences.currentHubUrl,
        waitUntil: ((GlobalUserSettings) -> Boolean)? = null,
        timeoutMs: Long = 5000L
    ): Result<GlobalUserSettings> =
        withContext(Dispatchers.IO) {
            try {
                var latest: GlobalUserSettings? = null
                val matched = withTimeoutOrNull(timeoutMs) {
                    boundAgyHubStream(hubUrl, JetboxSubscribeToStateRequest()) { it.JetboxSubscribeToState() }
                        .firstOrNull { frame ->
                            val raw = frame.user_config?.user_settings ?: frame.state?.user_settings
                                ?: return@firstOrNull false
                            val parsed = parseGlobalUserSettings(raw)
                            latest = parsed
                            waitUntil == null || waitUntil(parsed)
                        }
                }
                val result = matched?.let { frame ->
                    (frame.user_config?.user_settings ?: frame.state?.user_settings)
                        ?.let(::parseGlobalUserSettings)
                } ?: latest
                    ?: return@withContext Result.failure(Exception("JetboxSubscribeToState timeout"))
                Result.success(result)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "fetchGlobalUserSettings failed: ${e.message}")
                Result.failure(e)
            }
        }

    /**
     * Fetches live daemon [PlanningMode] enum name (`PLANNING_MODE_ON` / `PLANNING_MODE_OFF`)
     * via JetboxSubscribeToState, optionally waiting for a frame satisfying [waitUntil].
     */
    suspend fun fetchPlanningMode(
        hubUrl: String = AuthPreferences.currentHubUrl,
        waitUntil: ((String) -> Boolean)? = null,
        timeoutMs: Long = 5000L
    ): Result<String> = fetchGlobalUserSettings(
        hubUrl = hubUrl,
        waitUntil = waitUntil?.let { predicate -> { settings: GlobalUserSettings -> predicate(settings.planningMode) } },
        timeoutMs = timeoutMs
    ).map { it.planningMode }
}
