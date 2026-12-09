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
import exa.language_server_pb.GetAllSkillsRequest
import exa.language_server_pb.JetboxSubscribeToStateRequest
import exa.language_server_pb.JetboxWriteStateRequest
import exa.language_server_pb.JetboxState_UserSettings
import exa.language_server_pb.Media
import exa.language_server_pb.PermissionGrants
import exa.language_server_pb.PermissionGrantsConfig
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
    data class SkillItem(
        val name: String,
        val description: String,
        val path: String = "",
        val pluginName: String? = null,
        val content: String = ""
    )

    private val settingsWriteMutex = Mutex()

    companion object {
        private const val TAG = "AgyProjectService"
        val instance by lazy { AgyProjectService() }
    }

    /**
     * Fetches all registered skills directly from AGY Hub via GetAllSkills RPC.
     */
    suspend fun fetchAllSkills(hubUrl: String = AuthPreferences.currentHubUrl): Result<List<SkillItem>> =
        withContext(Dispatchers.IO) {
            val req = GetAllSkillsRequest()
            withAgyHubAccount(hubUrl) { it.GetAllSkills().execute(req) }.map { res ->
                res.skills.mapNotNull { spec ->
                    if (spec.name.isNotBlank()) {
                        SkillItem(
                            name = spec.name,
                            description = spec.description,
                            path = spec.path,
                            pluginName = spec.plugin_name.takeIf { it.isNotBlank() },
                            content = spec.content
                        )
                    } else null
                }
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
        val formattedUri = if (uri.startsWith("file://") || uri.startsWith("http://") || uri.startsWith("https://")) {
            uri
        } else {
            "file://$uri"
        }
        val req = ReadFileRequest(uri = formattedUri)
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

    /**
     * Fetches live daemon user settings snapshot by subscribing to JetboxSubscribeToState
     * and reading the very first frame pushed by the daemon.
     */
    suspend fun fetchGlobalUserSettings(hubUrl: String = AuthPreferences.currentHubUrl): Result<GlobalUserSettings> =
        withContext(Dispatchers.IO) {
            try {
                val update = withTimeoutOrNull(5000L) {
                    boundAgyHubStream(hubUrl, JetboxSubscribeToStateRequest()) { it.JetboxSubscribeToState() }
                        .firstOrNull { it.user_config?.user_settings != null || it.state?.user_settings != null }
                } ?: return@withContext Result.failure(Exception("JetboxSubscribeToState timeout"))

                val userSettings = update.user_config?.user_settings ?: update.state?.user_settings
                    ?: return@withContext Result.failure(IllegalStateException("AGY Hub 未返回用户设置"))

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
                val allowList = grants?.allow ?: emptyList()
                val denyList = grants?.deny ?: emptyList()
                val askList = grants?.ask ?: emptyList()

                Result.success(
                    GlobalUserSettings(
                        autoExecutionPolicy = autoExec,
                        nonWorkspaceFileAccessPolicy = fileAccess,
                        artifactReviewMode = artifactReview,
                        enableTerminalSandbox = sandbox,
                        globalPermissionGrants = GlobalPermissionGrants(
                            allow = allowList,
                            deny = denyList,
                            ask = askList
                        )
                    )
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "fetchGlobalUserSettings failed: ${e.message}")
                Result.failure(e)
            }
        }

    /**
     * Updates daemon user settings via JetboxWriteState
     */
    suspend fun writeGlobalUserSettings(
        autoExecutionPolicy: String? = null,
        nonWorkspaceFileAccessPolicy: String? = null,
        artifactReviewMode: String? = null,
        enableTerminalSandbox: Boolean? = null,
        globalPermissionGrants: GlobalPermissionGrants? = null,
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<Unit> = withContext(Dispatchers.IO) {
        settingsWriteMutex.withLock {
            try {
                val update = withTimeoutOrNull(5000L) {
                    boundAgyHubStream(hubUrl, JetboxSubscribeToStateRequest()) { it.JetboxSubscribeToState() }.firstOrNull { it.user_config?.user_settings != null || it.state?.user_settings != null }
                } ?: error("AGY Hub 未返回用户设置")
                val current = update.user_config?.user_settings ?: update.state?.user_settings
                    ?: error("AGY Hub 未返回用户设置")
                val autoExec = autoExecutionPolicy?.let { enumValueOf<CascadeCommandsAutoExecution>(it) }
                val review = artifactReviewMode?.let { enumValueOf<ArtifactReviewMode>(it) }
                val fileAccess = nonWorkspaceFileAccessPolicy?.let { enumValueOf<AgentSettingPolicy>(it) }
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
                val updated = current.copy(
                    auto_execution_policy = resolvedAutoExec,
                    artifact_review_mode = review ?: current.artifact_review_mode,
                    non_workspace_file_access_policy = fileAccess ?: current.non_workspace_file_access_policy,
                    allow_agent_access_non_workspace_files = fileAccess?.let { it == AgentSettingPolicy.AGENT_SETTING_POLICY_ALLOW }
                        ?: current.allow_agent_access_non_workspace_files,
                    enable_terminal_sandbox = enableTerminalSandbox ?: current.enable_terminal_sandbox,
                    permission_preset = resolvedPreset,
                    global_permission_grants = grants ?: current.global_permission_grants
                )
                val req = JetboxWriteStateRequest(
                    state = update.state?.copy(user_settings = updated),
                    user_config = (update.user_config ?: UserConfig()).copy(user_settings = updated)
                )
                withAgyHubAccount(hubUrl) { it.JetboxWriteState().execute(req); Unit }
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
