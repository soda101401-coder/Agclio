package com.agclio.data.remote

import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.remote.services.*
import com.agclio.domain.model.AiModel
import com.agclio.domain.model.McpServerState
import kotlinx.coroutines.flow.Flow
import org.json.JSONObject

/**
 * Unified high-performance native facade for Antigravity (AGY) Hub.
 * Maintains full backward compatibility with existing ViewModels and UI components while
 * delegating transport, framing, parsing, and domain RPCs to modular services.
 */
class AgyHubClient {
    companion object {
        const val TAG = "AgyHubClient"

        fun normalizeToolName(name: String): String = when (name.lowercase().trim()) {
            "web_search", "search_web", "search" -> "web_search"
            "read_url", "read_url_content", "web_reader",
            "open_browser_url", "read_browser_page", "capture_browser_screenshot",
            "browser_get_dom", "list_browser_pages", "browser_refresh_page" -> "read_url"
            "run_command", "terminal", "bash",
            "shell_exec", "command_status", "send_command_input", "read_terminal", "execute_notebook" -> "bash"
            "view_file", "viewfile", "view_code_item", "view_file_outline", "read_notebook" -> "view_file"
            "edit_file", "modifyfile", "write_to_file", "replace_file_content", "codeaction",
            "filechange", "file_change", "move", "delete_directory", "write_blob", "edit_notebook" -> "edit_file"
            "list_dir", "listdirectory" -> "list_dir"
            "find", "find_by_name", "tool_search" -> "find"
            "grep_search", "code_search", "find_all_references" -> "grep_search"
            "generate_image", "generateimage" -> "generate_image"
            else -> name.lowercase().trim()
        }

        fun updateModelRegistry(models: List<AiModel>) =
            AgyModelService.updateModelRegistry(models)

        fun resolveModelEnum(rawInput: String?): String =
            AgyModelService.resolveModelEnum(rawInput)

        fun resolveModelNumber(rawInput: String?): Int =
            AgyModelService.resolveModelNumber(rawInput)

        fun cachedCsrfToken(): String = AgyBridgeService.instance.remoteCsrfToken()
    }

    // ==================== CORE DELEGATES ====================

    private val authService = AgyAuthService.instance
    private val conversationService = AgyConversationService.instance
    private val chatService = AgyChatService.instance
    private val modelService = AgyModelService.instance
    private val projectService = AgyProjectService.instance
    private val mcpService = AgyMcpService.instance
    private val pluginService = AgyPluginService.instance

    fun clearCsrfToken() = AgyBridgeService.instance.clearRemoteCsrfToken()

    // ==================== AUTHENTICATION & USER PROFILE ====================

    enum class AgyAuthStatus {
        CHECKING,
        AUTHENTICATED,
        UNAUTHENTICATED,
        OFFLINE
    }

    data class AgyAuthInfo(
        val status: AgyAuthStatus = AgyAuthStatus.CHECKING,
        val isLoggedIn: Boolean = false,
        val fullName: String = "",
        val displayName: String = fullName,
        val email: String = "",
        val username: String = "",
        val homeDir: String = "",
        val userTier: String = "",
        val userTierId: String = "",
        val userTierDescription: String = "",
        val planName: String = "",
        val teamsTier: String = "",
        val availablePromptCredits: Long? = null,
        val availableFlowCredits: Long? = null,
        val monthlyPromptCredits: Long? = null,
        val monthlyFlowCredits: Long? = null,
        val upgradeSubscriptionUri: String = "",
        val upgradeSubscriptionText: String = "",
        val profilePictureUrl: String? = null,
        val grantedScopes: List<String> = emptyList(),
        val isOffline: Boolean = false
    )

    data class AgyLoginResult(val signedIn: Boolean, val message: String?, val verificationUrl: String?,
        val confirmationComplete: Boolean = false)

    suspend fun login(hubUrl: String = AuthPreferences.currentHubUrl, profile: String? = null): Result<AgyLoginResult?> =
        authService.login(hubUrl, profile)

    suspend fun authLogout(hubUrl: String = AuthPreferences.currentHubUrl, profile: String? = null): Result<Unit> =
        authService.authLogout(hubUrl, profile)

    // ==================== CONVERSATION MANAGEMENT ====================

    suspend fun getCascadeTrajectorySteps(
        cascadeId: String,
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<List<JSONObject>> =
        conversationService.getCascadeTrajectorySteps(cascadeId, hubUrl)

    // ==================== CHAT & EXECUTION ====================

    fun streamAgentStateUpdates(
        cascadeId: String,
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Flow<JSONObject> =
        chatService.streamAgentStateUpdates(cascadeId, hubUrl)

    // ==================== MODELS & QUOTA ====================

    suspend fun getAvailableModels(
        forceRefresh: Boolean = false,
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<List<AiModel>> =
        modelService.getAvailableModels(forceRefresh, hubUrl)

    // ==================== SETTINGS & PROJECTS ====================

    data class GlobalPermissionGrants(
        val allow: List<String> = emptyList(),
        val deny: List<String> = emptyList(),
        val ask: List<String> = emptyList()
    )

    data class GlobalUserSettings(
        val autoExecutionPolicy: String = "CASCADE_COMMANDS_AUTO_EXECUTION_OFF",
        val nonWorkspaceFileAccessPolicy: String = "AGENT_SETTING_POLICY_ASK",
        val artifactReviewMode: String = "ARTIFACT_REVIEW_MODE_ALWAYS",
        val enableTerminalSandbox: Boolean = false,
        val globalPermissionGrants: GlobalPermissionGrants = GlobalPermissionGrants(),
        val planningMode: String = "PLANNING_MODE_UNSPECIFIED"
    )

    data class ProjectItem(
        val id: String,
        val name: String,
        val autoExecutionPolicy: String? = null,
        val fileAccessPolicy: String? = null,
        val artifactReviewMode: String? = null,
        val sandboxMode: Boolean? = null,
        val isInheritingGlobal: Boolean = true,
        val conversationIds: Set<String> = emptySet(),
        val localExecution: Boolean = false
    )

    suspend fun deleteMediaArtifact(
        uri: String,
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<Unit> =
        projectService.deleteMediaArtifact(uri, hubUrl)

    // ==================== MCP MANAGEMENT =====================

    suspend fun getMcpServerStates(
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<List<McpServerState>> =
        mcpService.getMcpServerStates(hubUrl)

    suspend fun refreshMcpServers(
        hubUrl: String = AuthPreferences.currentHubUrl,
        serverName: String? = null,
        stillCurrent: () -> Boolean = { true },
    ): Result<Unit> =
        mcpService.refreshMcpServers(hubUrl, serverName, stillCurrent)

    suspend fun toggleMcpServer(
        serverName: String,
        enabled: Boolean,
        hubUrl: String = AuthPreferences.currentHubUrl,
        stillCurrent: () -> Boolean = { true },
    ): Result<Unit> =
        mcpService.toggleMcpServer(serverName, enabled, hubUrl, stillCurrent)

    // ==================== PLUGINS & SKILLS & MARKETPLACE ====================

    suspend fun getAvailableCascadePlugins(
        os: String = "linux",
        searchQuery: String = "",
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<List<com.agclio.data.remote.dto.AvailableCascadePluginDto>> =
        pluginService.getAvailableCascadePlugins(os, searchQuery, hubUrl)

    suspend fun installCascadePlugin(
        plugin: com.agclio.data.remote.dto.AvailableCascadePluginDto,
        hubUrl: String = AuthPreferences.currentHubUrl,
        processEnvironmentDefaults: Map<String, String> = emptyMap(),
        stillCurrent: () -> Boolean
    ): Result<Unit> =
        pluginService.installCascadePlugin(plugin, hubUrl, processEnvironmentDefaults, stillCurrent)

    suspend fun getBuildWithGooglePlugins(
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<List<com.agclio.data.remote.dto.BuildWithGooglePluginItemDto>> =
        pluginService.getBuildWithGooglePlugins(hubUrl)

    suspend fun getAllPlugins(
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<List<com.agclio.data.remote.dto.InstalledPluginDto>> =
        pluginService.getAllPlugins(hubUrl)

    suspend fun downloadBuildWithGooglePlugin(
        pluginId: String,
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<com.agclio.data.remote.services.AgyPluginService.PluginMutationReceipt> =
        pluginService.downloadBuildWithGooglePlugin(pluginId, hubUrl)

    suspend fun deletePlugin(
        pluginId: String,
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<com.agclio.data.remote.services.AgyPluginService.PluginMutationReceipt> =
        pluginService.deletePlugin(pluginId, hubUrl)

    suspend fun getAllSkills(
        workspaceUris: List<String> = emptyList(),
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<List<com.agclio.data.remote.dto.SkillDefinitionDto>> =
        pluginService.getAllSkills(workspaceUris, hubUrl)
}
