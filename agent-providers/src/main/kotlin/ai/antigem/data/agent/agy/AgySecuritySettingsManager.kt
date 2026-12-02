package ai.antigem.data.agent.agy

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.AgyHubClient
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.ModelQuota
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString
import android.util.Log
import org.json.JSONObject
import java.util.UUID
import ai.antigem.data.agent.ChatSessionStore
import ai.antigem.data.local.RustPermissionManager
import kotlinx.coroutines.CoroutineScope

/** Antigravity global security settings, permission grants and project presets. */
class AgySecuritySettingsManager(
    private val context: Context,
    private val backendScope: CoroutineScope,
    private val agyHubClient: AgyHubClient,
    private val authPrefs: AuthPreferences,
    private val store: ChatSessionStore
) {

    private val _conversationError = store.conversationError
    @Volatile private var settingsHub: String? = null

    private val _globalSecuritySettings = MutableStateFlow<AgyHubClient.GlobalUserSettings?>(null)
    val globalSecuritySettings: StateFlow<AgyHubClient.GlobalUserSettings?> = _globalSecuritySettings.asStateFlow()

    private val _globalSettingsError = MutableStateFlow<String?>(null)
    val globalSettingsError: StateFlow<String?> = _globalSettingsError.asStateFlow()

    private val _isGlobalSettingsLoading = MutableStateFlow(false)
    val isGlobalSettingsLoading: StateFlow<Boolean> = _isGlobalSettingsLoading.asStateFlow()

    private val _projectsList = MutableStateFlow<List<AgyHubClient.ProjectItem>>(emptyList())
    val projectsList: StateFlow<List<AgyHubClient.ProjectItem>> = _projectsList.asStateFlow()

    private val _isProjectsLoading = MutableStateFlow(false)
    val isProjectsLoading: StateFlow<Boolean> = _isProjectsLoading.asStateFlow()

    fun loadSecurityAndProjectSettings(targetHubUrl: String = AuthPreferences.currentHubUrl) {
        backendScope.launch {
            val hubUrl = targetHubUrl.trim()
            if (hubUrl.isBlank()) {
                _globalSettingsError.value = "未指定目标 AGY Hub 环境"
                return@launch
            }
            _isGlobalSettingsLoading.value = true
            _isProjectsLoading.value = true
            _globalSettingsError.value = null
            if (settingsHub != hubUrl) {
                _globalSecuritySettings.value = null
                _projectsList.value = emptyList()
            }

            val globalRes = agyHubClient.fetchGlobalUserSettings(hubUrl)
            if (AuthPreferences.currentHubUrl != hubUrl) {
                _isGlobalSettingsLoading.value = false
                _isProjectsLoading.value = false
                return@launch
            }
            settingsHub = hubUrl
            if (globalRes.isSuccess) {
                _globalSecuritySettings.value = globalRes.getOrNull()
                _globalSettingsError.value = null
                globalRes.getOrNull()?.autoExecutionPolicy?.let { authPrefs.setCommandAutoExecutionPolicy(it) }
            } else {
                val err = globalRes.exceptionOrNull()?.message ?: "无法连接 AGY Hub"
                _globalSettingsError.value = err
                _globalSecuritySettings.value = null
            }
            _isGlobalSettingsLoading.value = false

            val projRes = agyHubClient.fetchAllProjects(hubUrl)
            if (AuthPreferences.currentHubUrl == hubUrl) {
                _projectsList.value = projRes.getOrNull().orEmpty()
            }
            _isProjectsLoading.value = false
        }
    }

    private fun mutateGlobalPermissionGrants(
        op: String,
        action: String? = null,
        pattern: String? = null,
        rawRule: String? = null,
        decision: String? = null,
        errorPrefix: String,
        targetHubUrl: String = settingsHub ?: AuthPreferences.currentHubUrl
    ) {
        backendScope.launch {
            val hubUrl = targetHubUrl.trim()
            if (hubUrl.isBlank() || (settingsHub != null && settingsHub != hubUrl)) {
                _conversationError.value = "$errorPrefix：目标运行环境未就绪或已切换"
                return@launch
            }
            val cur = _globalSecuritySettings.value ?: return@launch
            val curGrants = cur.globalPermissionGrants
            val mutated = RustPermissionManager.agyHubMutateGrants(
                context = context,
                op = op,
                allow = curGrants.allow,
                deny = curGrants.deny,
                ask = curGrants.ask,
                action = action,
                pattern = pattern,
                rawRule = rawRule,
                decision = decision
            ).getOrElse { err ->
                _conversationError.value = "$errorPrefix：${err.message}"
                return@launch
            }
            if (AuthPreferences.currentHubUrl != hubUrl) return@launch
            val updatedGrants = AgyHubClient.GlobalPermissionGrants(
                allow = mutated.allow,
                deny = mutated.deny,
                ask = mutated.ask
            )
            val res = agyHubClient.writeGlobalUserSettings(
                globalPermissionGrants = updatedGrants,
                hubUrl = hubUrl
            )
            if (AuthPreferences.currentHubUrl != hubUrl) return@launch
            if (res.isFailure) {
                _conversationError.value = "$errorPrefix：${res.exceptionOrNull()?.message}"
                return@launch
            }
            val confirmed = agyHubClient.fetchGlobalUserSettings(hubUrl)
            if (AuthPreferences.currentHubUrl != hubUrl) return@launch
            settingsHub = hubUrl
            confirmed.getOrNull()?.let { _globalSecuritySettings.value = it }
            _globalSettingsError.value = confirmed.exceptionOrNull()?.message
        }
    }

    fun addGlobalPermissionGrant(action: String, pattern: String, decision: String) {
        if (pattern.trim().isBlank()) return
        mutateGlobalPermissionGrants(
            op = "add",
            action = action,
            pattern = pattern,
            decision = decision,
            errorPrefix = "保存权限授权失败"
        )
    }

    fun removeGlobalPermissionGrant(rawRule: String) {
        mutateGlobalPermissionGrants(
            op = "remove",
            rawRule = rawRule,
            errorPrefix = "移除权限授权失败"
        )
    }

    fun changeGlobalPermissionGrantDecision(rawRule: String, newDecision: String) {
        mutateGlobalPermissionGrants(
            op = "change",
            rawRule = rawRule,
            decision = newDecision,
            errorPrefix = "更新权限授权失败"
        )
    }

    fun applySecurityPreset(project: AgyHubClient.ProjectItem?, presetId: String, onComplete: ((Boolean) -> Unit)? = null) {
        val targetHub = AuthPreferences.currentHubUrl
        if (settingsHub != targetHub || _globalSecuritySettings.value == null ||
            (project != null && project !in _projectsList.value)) {
            onComplete?.invoke(false)
            return
        }
        backendScope.launch {
            val resolved = RustPermissionManager.agyHubPreset(context, presetId).getOrElse { err ->
                _conversationError.value = err.message ?: "无法解析 AGY Hub 权限预设"
                onComplete?.invoke(false)
                return@launch
            }
            if (AuthPreferences.currentHubUrl != targetHub) {
                onComplete?.invoke(false)
                return@launch
            }
            if (resolved.inheritGlobal) {
                if (project != null) patchProject(project, inherit = true, onComplete = onComplete)
                else onComplete?.invoke(false)
                return@launch
            }
            val autoExec = resolved.autoExecutionPolicy
            val fileAccess = resolved.nonWorkspaceFileAccessPolicy
            if (autoExec == null || fileAccess == null) {
                onComplete?.invoke(false)
                return@launch
            }
            if (project != null) patchProject(project, autoExec, fileAccess, review = resolved.artifactReviewMode, onComplete = onComplete)
            else updateGlobal(autoExec = autoExec, fileAccess = fileAccess, review = resolved.artifactReviewMode, targetHubUrl = targetHub, onComplete = onComplete)
        }
    }

    // Both settings and composer use the same server-confirmed values.
    private fun updateGlobal(
        autoExec: String? = null, fileAccess: String? = null,
        review: String? = null, sandbox: Boolean? = null,
        targetHubUrl: String = settingsHub ?: AuthPreferences.currentHubUrl,
        onComplete: ((Boolean) -> Unit)? = null
    ) {
        backendScope.launch {
            var applied = false
            try {
                val hubUrl = targetHubUrl.trim()
                if (hubUrl.isBlank() || settingsHub != hubUrl || _globalSecuritySettings.value == null) {
                    _conversationError.value = "AGY Hub 目标运行环境未就绪或已切换"
                    return@launch
                }
                val result = agyHubClient.writeGlobalUserSettings(
                    autoExecutionPolicy = autoExec, nonWorkspaceFileAccessPolicy = fileAccess,
                    artifactReviewMode = review, enableTerminalSandbox = sandbox, hubUrl = hubUrl
                )
                if (AuthPreferences.currentHubUrl != hubUrl) return@launch
                if (result.isFailure) {
                    _conversationError.value = result.exceptionOrNull()?.message ?: "AGY Hub 设置保存失败"
                    return@launch
                }
                val confirmed = agyHubClient.fetchGlobalUserSettings(hubUrl)
                if (AuthPreferences.currentHubUrl != hubUrl) return@launch
                settingsHub = hubUrl
                _globalSettingsError.value = confirmed.exceptionOrNull()?.message
                confirmed.getOrNull()?.let {
                    _globalSecuritySettings.value = it
                    authPrefs.setCommandAutoExecutionPolicy(it.autoExecutionPolicy)
                    authPrefs.setCommandSandboxEnabled(it.enableTerminalSandbox)
                    applied = (review == null || it.artifactReviewMode == review) &&
                        (autoExec == null || it.autoExecutionPolicy == autoExec) &&
                        (fileAccess == null || it.nonWorkspaceFileAccessPolicy == fileAccess) &&
                        (sandbox == null || it.enableTerminalSandbox == sandbox)
                }
                if (!applied) _conversationError.value = confirmed.exceptionOrNull()?.message ?: "AGY Hub 设置未确认"
            } finally {
                onComplete?.invoke(applied)
            }
        }
    }

    fun updateGlobalArtifactReviewMode(mode: String, onComplete: ((Boolean) -> Unit)? = null) =
        updateGlobal(review = mode, onComplete = onComplete)

    fun updateGlobalSecurityPreset(autoExec: String, fileAccess: String) =
        updateGlobal(autoExec = autoExec, fileAccess = fileAccess)

    fun updateGlobalCustomTerminalPolicy(policy: String) = updateGlobal(autoExec = policy)

    fun updateGlobalCustomFileAccessPolicy(policy: String) = updateGlobal(fileAccess = policy)

    fun updateGlobalTerminalSandbox(enabled: Boolean) = updateGlobal(sandbox = enabled)

    fun settingsMatchConversation(conversation: Conversation?, unstarted: Boolean = false): Boolean {
        if (settingsHub != AuthPreferences.currentHubUrl || _globalSecuritySettings.value == null) return false
        if (conversation == null || conversation.isCloud) return true
        val local = ai.antigem.data.local.LocalServerManager
        if (!local.ownsAgyHub()) return true
        val owner = local.agyHubCascadeRuntimeId(context, conversation.id)
        val binding = local.currentAgyHubRpcBinding() ?: return false
        return (owner == binding.runtimeId || (owner == null && unstarted)) &&
            settingsHub == "http://127.0.0.1:${binding.port}"
    }

    fun projectFor(conversation: Conversation?): AgyHubClient.ProjectItem? {
        if (!settingsMatchConversation(conversation, unstarted = true) || conversation == null) return null
        return _projectsList.value.singleOrNull {
            if (conversation.cloudProjectId != null) it.id == conversation.cloudProjectId
            else conversation.id in it.conversationIds
        }
    }

    fun commandPolicy(conversation: Conversation?): String {
        val unspecified = "CASCADE_COMMANDS_AUTO_EXECUTION_UNSPECIFIED"
        if (!settingsMatchConversation(conversation)) return unspecified
        val project = projectFor(conversation)
        // A workspace whose Hub project is not yet known must inherit the daemon's own policy.
        if (project == null && (conversation?.workspaceUri?.isNotBlank() == true || conversation?.cloudProjectId != null))
            return unspecified
        return project?.autoExecutionPolicy ?: _globalSecuritySettings.value?.autoExecutionPolicy ?: unspecified
    }

    fun automaticToolApproval(conversation: Conversation, hubUrl: String): Boolean {
        if (settingsHub != hubUrl || !settingsMatchConversation(conversation)) return false
        val global = _globalSecuritySettings.value ?: return false
        val project = projectFor(conversation)
        if (project == null && (conversation.workspaceUri?.isNotBlank() == true || conversation.cloudProjectId != null)) return false
        val command = project?.autoExecutionPolicy ?: global.autoExecutionPolicy
        val files = project?.fileAccessPolicy ?: global.nonWorkspaceFileAccessPolicy
        return command == "CASCADE_COMMANDS_AUTO_EXECUTION_EAGER" && files == "AGENT_SETTING_POLICY_ALLOW"
    }

    fun updateProjectReview(project: AgyHubClient.ProjectItem, review: String, onComplete: ((Boolean) -> Unit)? = null) =
        patchProject(project, review = review, onComplete = onComplete)

    private fun patchProject(project: AgyHubClient.ProjectItem, autoExec: String? = null,
                             fileAccess: String? = null, review: String? = null, inherit: Boolean = false,
                             onComplete: ((Boolean) -> Unit)? = null) {
        val targetHub = AuthPreferences.currentHubUrl
        backendScope.launch {
            var applied = false
            try {
                val hubUrl = targetHub
                if (AuthPreferences.currentHubUrl != hubUrl || settingsHub != hubUrl ||
                    project !in _projectsList.value) return@launch
                val result = agyHubClient.updateProjectSettings(
                    projectId = project.id, projectName = project.name,
                    autoExecutionPolicy = autoExec, fileAccessPolicy = fileAccess,
                    artifactReviewMode = review, inheritGlobal = inherit, hubUrl = hubUrl
                )
                if (AuthPreferences.currentHubUrl != hubUrl) return@launch
                if (result.isFailure) {
                    _conversationError.value = result.exceptionOrNull()?.message ?: "工作区设置保存失败"
                    return@launch
                }
                val refreshed = agyHubClient.fetchAllProjects(hubUrl)
                if (AuthPreferences.currentHubUrl == hubUrl) {
                    refreshed.getOrNull()?.let { projects ->
                        _projectsList.value = projects
                        applied = projects.any {
                            it.id == project.id &&
                                (!inherit || it.isInheritingGlobal == true) &&
                                (review == null || it.artifactReviewMode == review) &&
                                (autoExec == null || it.autoExecutionPolicy == autoExec) &&
                                (fileAccess == null || it.fileAccessPolicy == fileAccess)
                        }
                    }
                    if (!applied) _conversationError.value = refreshed.exceptionOrNull()?.message ?: "工作区设置未确认"
                }
            } finally {
                onComplete?.invoke(applied)
            }
        }
    }

    fun setProjectInheritGlobal(project: AgyHubClient.ProjectItem) = patchProject(project, inherit = true)

    fun updateProjectPreset(
        project: AgyHubClient.ProjectItem, autoExec: String, fileAccess: String,
        artifactReview: String? = null
    ) = patchProject(project, autoExec, fileAccess, artifactReview)

    fun setCommandAutoExecutionPolicy(policy: String) {
        updateGlobalCustomTerminalPolicy(policy)
    }

    fun setCommandSandboxEnabled(enabled: Boolean) {
        updateGlobalTerminalSandbox(enabled)
    }

}
