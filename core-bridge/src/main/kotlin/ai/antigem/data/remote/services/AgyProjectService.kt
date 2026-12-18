package ai.antigem.data.remote.services

import android.util.Log
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.AgyHubClient.GlobalPermissionGrants
import ai.antigem.data.remote.AgyHubClient.GlobalUserSettings
import ai.antigem.data.remote.AgyHubClient.ProjectItem
import exa.language_server_pb.AgentPermissionPreset
import exa.language_server_pb.AgentSettingPolicy
import exa.language_server_pb.ArtifactReviewMode
import exa.language_server_pb.BackendType
import exa.language_server_pb.CascadeCommandsAutoExecution
import exa.language_server_pb.DeleteMediaArtifactRequest
import exa.language_server_pb.JetboxSubscribeToStateRequest
import exa.language_server_pb.JetboxWriteStateRequest
import exa.language_server_pb.JetboxState_UserSettings
import exa.language_server_pb.Media
import exa.language_server_pb.PermissionGrants
import exa.language_server_pb.PermissionGrantsConfig
import exa.language_server_pb.PlanningMode
import exa.language_server_pb.Project
import exa.language_server_pb.ProjectSettings
import exa.language_server_pb.ProjectUpdatesStreamRequest
import exa.language_server_pb.ReadFileRequest
import exa.language_server_pb.ReadProjectsRequest
import exa.language_server_pb.Resource
import exa.language_server_pb.Resources
import exa.language_server_pb.SaveMediaAsArtifactRequest
import exa.language_server_pb.UpdateProjectRequest
import exa.language_server_pb.UserConfig
import java.util.concurrent.ConcurrentHashMap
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
    private val lastPlanningModeByHub = ConcurrentHashMap<String, String>()

    companion object {
        private const val TAG = "AgyProjectService"
        val instance by lazy { AgyProjectService() }
    }

    /** Returns the latest observed [PlanningMode] enum name for [hubUrl], or `PLANNING_MODE_UNSPECIFIED`. */
    fun lastObservedPlanningMode(hubUrl: String = AuthPreferences.currentHubUrl): String =
        lastPlanningModeByHub[hubUrl.trim()] ?: PlanningMode.PLANNING_MODE_UNSPECIFIED.name

    private fun parsePlanningMode(userSettings: JetboxState_UserSettings): String =
        userSettings.planning_mode.name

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
     * Saves a media file onto the daemon host as an artifact and returns its persistent uri.
     */
    suspend fun saveMediaAsArtifact(
        mimeType: String,
        base64Data: String,
        description: String,
        thumbnailBase64: String = "",
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<String> = withContext(Dispatchers.IO) {
        val rawBytes = base64Data.decodeBase64() ?: ByteString.EMPTY
        val thumbBytes =
            if (thumbnailBase64.isNotBlank()) thumbnailBase64.decodeBase64() ?: ByteString.EMPTY else ByteString.EMPTY
        val req = SaveMediaAsArtifactRequest(
            media = Media(
                mime_type = mimeType,
                inline_data = rawBytes,
                description = description,
                thumbnail = thumbBytes
            )
        )
        withAgyHubAccount(hubUrl) { it.SaveMediaAsArtifact().execute(req) }.map { res ->
            res.uri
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

    private fun parseGlobalUserSettings(
        userSettings: JetboxState_UserSettings,
        hubUrl: String? = null
    ): GlobalUserSettings {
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
        val planningMode = parsePlanningMode(userSettings)
        if (!hubUrl.isNullOrBlank()) {
            lastPlanningModeByHub[hubUrl.trim()] = planningMode
        }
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
            )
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
                            val parsed = parseGlobalUserSettings(raw, hubUrl)
                            latest = parsed
                            waitUntil == null || waitUntil(parsed)
                        }
                }
                val result = matched?.let { frame ->
                    (frame.user_config?.user_settings ?: frame.state?.user_settings)
                        ?.let { parseGlobalUserSettings(it, hubUrl) }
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
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            var latest: String? = null
            val matched = withTimeoutOrNull(timeoutMs) {
                boundAgyHubStream(hubUrl, JetboxSubscribeToStateRequest()) { it.JetboxSubscribeToState() }
                    .firstOrNull { frame ->
                        val raw = frame.user_config?.user_settings ?: frame.state?.user_settings
                            ?: return@firstOrNull false
                        val mode = parsePlanningMode(raw)
                        lastPlanningModeByHub[hubUrl.trim()] = mode
                        latest = mode
                        waitUntil == null || waitUntil(mode)
                    }
            }
            val result = matched?.let { frame ->
                (frame.user_config?.user_settings ?: frame.state?.user_settings)?.let { raw ->
                    parsePlanningMode(raw).also { lastPlanningModeByHub[hubUrl.trim()] = it }
                }
            } ?: latest
                ?: return@withContext Result.failure(Exception("JetboxSubscribeToState timeout"))
            Result.success(result)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "fetchPlanningMode failed: ${e.message}")
            Result.failure(e)
        }
    }

    /**
     * Updates daemon user settings via JetboxWriteState.
     */
    suspend fun writeGlobalUserSettings(
        autoExecutionPolicy: String? = null,
        nonWorkspaceFileAccessPolicy: String? = null,
        artifactReviewMode: String? = null,
        enableTerminalSandbox: Boolean? = null,
        globalPermissionGrants: GlobalPermissionGrants? = null,
        hubUrl: String = AuthPreferences.currentHubUrl,
        planningMode: String? = null
    ): Result<Unit> = withContext(Dispatchers.IO) {
        settingsWriteMutex.withLock {
            try {
                val update = withTimeoutOrNull(5000L) {
                    boundAgyHubStream(hubUrl, JetboxSubscribeToStateRequest()) { it.JetboxSubscribeToState() }
                        .firstOrNull { it.user_config?.user_settings != null || it.state?.user_settings != null }
                } ?: error("AGY Hub 未返回用户设置")
                val current = update.user_config?.user_settings ?: update.state?.user_settings
                    ?: error("AGY Hub 未返回用户设置")
                val autoExec = autoExecutionPolicy?.let { enumValueOf<CascadeCommandsAutoExecution>(it) }
                val review = artifactReviewMode?.let { enumValueOf<ArtifactReviewMode>(it) }
                val fileAccess = nonWorkspaceFileAccessPolicy?.let { enumValueOf<AgentSettingPolicy>(it) }
                val resolvedPlanningMode = planningMode?.let(::toPlanningModeProto)
                val grants = globalPermissionGrants?.let {
                    (current.global_permission_grants ?: PermissionGrantsConfig()).copy(
                        allow = it.allow, deny = it.deny, ask = it.ask
                    )
                }
                val resolvedAutoExec = autoExec ?: if (
                    enableTerminalSandbox == false &&
                    current.auto_execution_policy == CascadeCommandsAutoExecution.CASCADE_COMMANDS_AUTO_EXECUTION_PROCEED_IN_SANDBOX
                ) {
                    CascadeCommandsAutoExecution.CASCADE_COMMANDS_AUTO_EXECUTION_OFF
                } else {
                    current.auto_execution_policy
                }
                val resolvedPreset = if (
                    enableTerminalSandbox != null ||
                    autoExecutionPolicy != null ||
                    nonWorkspaceFileAccessPolicy != null
                ) {
                    AgentPermissionPreset.AGENT_PERMISSION_PRESET_NONE
                } else {
                    current.permission_preset
                }
                // Clear secure_mode_enabled when explicitly disabling terminal sandbox;
                // otherwise AGY Hub enforces terminal sandbox isolation under secure mode.
                val resolvedSecureMode = if (enableTerminalSandbox == false) false else current.secure_mode_enabled
                val updated = current.copy(
                    auto_execution_policy = resolvedAutoExec,
                    artifact_review_mode = review ?: current.artifact_review_mode,
                    non_workspace_file_access_policy = fileAccess ?: current.non_workspace_file_access_policy,
                    allow_agent_access_non_workspace_files = fileAccess?.let { it == AgentSettingPolicy.AGENT_SETTING_POLICY_ALLOW }
                        ?: current.allow_agent_access_non_workspace_files,
                    planning_mode = resolvedPlanningMode ?: current.planning_mode,
                    secure_mode_enabled = resolvedSecureMode,
                    enable_terminal_sandbox = enableTerminalSandbox ?: current.enable_terminal_sandbox,
                    permission_preset = resolvedPreset,
                    global_permission_grants = grants ?: current.global_permission_grants
                )
                val primaryReq = JetboxWriteStateRequest(
                    state = update.state?.copy(user_settings = updated),
                    user_config = (update.user_config ?: UserConfig()).copy(user_settings = updated)
                )
                val primaryRes = withAgyHubAccount(hubUrl) { it.JetboxWriteState().execute(primaryReq); Unit }
                if (primaryRes.isFailure) return@withLock primaryRes
                if (resolvedPlanningMode != null) {
                    lastPlanningModeByHub[hubUrl.trim()] = resolvedPlanningMode.name
                }

                // Compatibility fallback for AGY Hub builds that ignore sandbox=false when
                // state or AGENT_PERMISSION_PRESET_NONE is included in JetboxWriteStateRequest.
                if (enableTerminalSandbox == false) {
                    val isSandboxDisabled: (GlobalUserSettings) -> Boolean = {
                        !it.enableTerminalSandbox &&
                            it.autoExecutionPolicy != CascadeCommandsAutoExecution.CASCADE_COMMANDS_AUTO_EXECUTION_PROCEED_IN_SANDBOX.name
                    }
                    val observed = fetchGlobalUserSettings(
                        hubUrl = hubUrl,
                        waitUntil = isSandboxDisabled,
                        timeoutMs = 1200L
                    ).getOrNull()
                    if (observed == null || !isSandboxDisabled(observed)) {
                        Log.w(
                            TAG,
                            "Primary JetboxWriteState did not disable sandbox (observed=$observed, " +
                                "prevSecureMode=${current.secure_mode_enabled}, prevPreset=${current.permission_preset}); " +
                                "retrying user_config-only write"
                        )
                        val fallbackSettings = updated.copy(
                            permission_preset = AgentPermissionPreset.AGENT_PERMISSION_PRESET_UNSPECIFIED
                        )
                        val fallbackReq = JetboxWriteStateRequest(
                            user_config = (update.user_config ?: UserConfig()).copy(user_settings = fallbackSettings)
                        )
                        return@withLock withAgyHubAccount(hubUrl) { it.JetboxWriteState().execute(fallbackReq); Unit }
                    }
                }
                primaryRes
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }

    /**
     * Discovers all projects registered in the daemon via ProjectUpdatesStream and ReadProjects.
     */
    suspend fun fetchAllProjects(hubUrl: String = AuthPreferences.currentHubUrl): Result<List<ProjectItem>> =
        withContext(Dispatchers.IO) {
            try {
                val projects = withAgyHubAccount(hubUrl) { client ->
                    val update = client.ProjectUpdatesStream().firstHubFrame(ProjectUpdatesStreamRequest())
                    val projectIds = update?.project_list?.project_ids?.ifEmpty {
                        listOf("default-cli-project", "outside-of-project")
                    } ?: listOf("default-cli-project", "outside-of-project")
                    client.ReadProjects().execute(ReadProjectsRequest(ids = projectIds)).projects
                }.getOrThrow()
                val items = projects.map { p ->
                    val pid = p.id
                    val name = p.name.ifBlank { pid }
                    val settings = p.settings
                    val autoExec = settings?.auto_execution_policy?.name?.takeIf {
                        it.isNotBlank() && it != "CASCADE_COMMANDS_AUTO_EXECUTION_UNSPECIFIED"
                    }
                    val fileAccess = settings?.file_access_policy?.name?.takeIf {
                        it.isNotBlank() && it != "AGENT_SETTING_POLICY_UNSPECIFIED"
                    }
                    val artifactReview = settings?.artifact_review_mode?.name?.takeIf {
                        it.isNotBlank() && it != "ARTIFACT_REVIEW_MODE_UNSPECIFIED"
                    }
                    val sandbox = settings?.sandbox_mode

                    val isInheriting = settings == null || (
                            autoExec == null && fileAccess == null && artifactReview == null && sandbox != true &&
                                settings.permission_preset == AgentPermissionPreset.AGENT_PERMISSION_PRESET_UNSPECIFIED
                            )

                    ProjectItem(
                        id = pid,
                        name = name,
                        autoExecutionPolicy = autoExec,
                        fileAccessPolicy = fileAccess,
                        artifactReviewMode = artifactReview,
                        sandboxMode = sandbox,
                        isInheritingGlobal = isInheriting,
                        conversationIds = p.project_conversations?.conversations.orEmpty().map { it.conversation_id }.toSet(),
                        localExecution = p.backend_type == BackendType.BACKEND_TYPE_LOCAL ||
                            (p.backend_type == BackendType.BACKEND_TYPE_UNSPECIFIED &&
                                pid in setOf("default-cli-project", "outside-of-project"))
                    )
                }

                Result.success(items)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "fetchAllProjects error: ${e.message}")
                Result.failure(e)
            }
        }

    /**
     * Updates a specific project's settings via UpdateProject RPC.
     */
    suspend fun updateProjectSettings(
        projectId: String,
        projectName: String = "",
        folderUris: List<String> = emptyList(),
        autoExecutionPolicy: String? = null,
        fileAccessPolicy: String? = null,
        artifactReviewMode: String? = null,
        sandboxMode: Boolean? = null,
        inheritGlobal: Boolean = false,
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<Unit> = withContext(Dispatchers.IO) {
        // Read the registered project before patching: preserve resources, grants and unrelated settings.
        withAgyHubAccount(hubUrl) { client ->
            val current = client.ReadProjects().execute(ReadProjectsRequest(ids = listOf(projectId))).projects
                .firstOrNull { it.id == projectId }
            val project = current ?: Project(id = projectId, name = projectName)
            val old = project.settings
            val changed = autoExecutionPolicy != null || fileAccessPolicy != null || artifactReviewMode != null || sandboxMode != null
            val settings = when {
                inheritGlobal -> old?.copy(
                    auto_execution_policy = CascadeCommandsAutoExecution.CASCADE_COMMANDS_AUTO_EXECUTION_UNSPECIFIED,
                    file_access_policy = AgentSettingPolicy.AGENT_SETTING_POLICY_UNSPECIFIED,
                    artifact_review_mode = ArtifactReviewMode.ARTIFACT_REVIEW_MODE_UNSPECIFIED,
                    sandbox_mode = false,
                    permission_preset = AgentPermissionPreset.AGENT_PERMISSION_PRESET_UNSPECIFIED
                )?.takeUnless { it == ProjectSettings() }
                !changed -> old
                else -> (old ?: ProjectSettings()).copy(
                    auto_execution_policy = autoExecutionPolicy?.let { enumValueOf<CascadeCommandsAutoExecution>(it) }
                        ?: old?.auto_execution_policy ?: CascadeCommandsAutoExecution.CASCADE_COMMANDS_AUTO_EXECUTION_UNSPECIFIED,
                    file_access_policy = fileAccessPolicy?.let { enumValueOf<AgentSettingPolicy>(it) }
                        ?: old?.file_access_policy ?: AgentSettingPolicy.AGENT_SETTING_POLICY_UNSPECIFIED,
                    artifact_review_mode = artifactReviewMode?.let { enumValueOf<ArtifactReviewMode>(it) }
                        ?: old?.artifact_review_mode ?: ArtifactReviewMode.ARTIFACT_REVIEW_MODE_UNSPECIFIED,
                    sandbox_mode = sandboxMode ?: old?.sandbox_mode ?: false,
                    permission_preset = if (autoExecutionPolicy != null || fileAccessPolicy != null || sandboxMode != null)
                        AgentPermissionPreset.AGENT_PERMISSION_PRESET_NONE
                    else old?.permission_preset ?: AgentPermissionPreset.AGENT_PERMISSION_PRESET_UNSPECIFIED
                )
            }
            val resources = if (folderUris.isEmpty()) project.project_resources else Resources(
                resources = folderUris.map { f -> Resource(folder_uri = if (f.startsWith("file://")) f else "file://$f") }
            )
            client.UpdateProject().execute(UpdateProjectRequest(project = project.copy(
                name = projectName.ifBlank { project.name }, project_resources = resources, settings = settings
            )))
            Unit
        }
    }

}
