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
import kotlinx.coroutines.CoroutineScope

/** Antigravity global security settings, permission grants and project presets. Moved out of ChatViewModel unchanged. */
class AgySecuritySettingsManager(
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

    fun loadSecurityAndProjectSettings() {
        backendScope.launch {
            _isGlobalSettingsLoading.value = true
            _isProjectsLoading.value = true
            _globalSettingsError.value = null
            val hubUrl = AuthPreferences.currentHubUrl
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

    fun addGlobalPermissionGrant(action: String, pattern: String, decision: String) {
        backendScope.launch {
            val hubUrl = AuthPreferences.currentHubUrl
            val cur = _globalSecuritySettings.value ?: ai.antigem.data.remote.AgyHubClient.GlobalUserSettings()
            val curGrants = cur.globalPermissionGrants

            val cleanAction = action.trim().lowercase()
            val cleanPattern = pattern.trim()
            if (cleanPattern.isBlank()) return@launch
            val ruleStr = "${cleanAction}($cleanPattern)"

            val newAllow = curGrants.allow.filterNot { it.equals(ruleStr, ignoreCase = true) }.toMutableList()
            val newDeny = curGrants.deny.filterNot { it.equals(ruleStr, ignoreCase = true) }.toMutableList()
            val newAsk = curGrants.ask.filterNot { it.equals(ruleStr, ignoreCase = true) }.toMutableList()

            when (decision.uppercase()) {
                "ALLOW" -> newAllow.add(ruleStr)
                "DENY" -> newDeny.add(ruleStr)
                "ASK" -> newAsk.add(ruleStr)
                else -> newAllow.add(ruleStr)
            }

            val updatedGrants = ai.antigem.data.remote.AgyHubClient.GlobalPermissionGrants(
                allow = newAllow,
                deny = newDeny,
                ask = newAsk
            )
            _globalSecuritySettings.value = cur.copy(globalPermissionGrants = updatedGrants)

            val res = agyHubClient.writeGlobalUserSettings(
                globalPermissionGrants = updatedGrants,
                hubUrl = hubUrl
            )
            if (res.isFailure) {
                _conversationError.value = "保存权限授权失败：${res.exceptionOrNull()?.message}"
                loadSecurityAndProjectSettings()
            }
        }
    }

    fun removeGlobalPermissionGrant(rawRule: String) {
        backendScope.launch {
            val hubUrl = AuthPreferences.currentHubUrl
            val cur = _globalSecuritySettings.value ?: return@launch
            val curGrants = cur.globalPermissionGrants

            val newAllow = curGrants.allow.filterNot { it.equals(rawRule, ignoreCase = true) }
            val newDeny = curGrants.deny.filterNot { it.equals(rawRule, ignoreCase = true) }
            val newAsk = curGrants.ask.filterNot { it.equals(rawRule, ignoreCase = true) }

            val updatedGrants = ai.antigem.data.remote.AgyHubClient.GlobalPermissionGrants(
                allow = newAllow,
                deny = newDeny,
                ask = newAsk
            )
            _globalSecuritySettings.value = cur.copy(globalPermissionGrants = updatedGrants)

            val res = agyHubClient.writeGlobalUserSettings(
                globalPermissionGrants = updatedGrants,
                hubUrl = hubUrl
            )
            if (res.isFailure) {
                _conversationError.value = "移除权限授权失败：${res.exceptionOrNull()?.message}"
                loadSecurityAndProjectSettings()
            }
        }
    }

    fun changeGlobalPermissionGrantDecision(rawRule: String, newDecision: String) {
        backendScope.launch {
            val hubUrl = AuthPreferences.currentHubUrl
            val cur = _globalSecuritySettings.value ?: return@launch
            val curGrants = cur.globalPermissionGrants

            val newAllow = curGrants.allow.filterNot { it.equals(rawRule, ignoreCase = true) }.toMutableList()
            val newDeny = curGrants.deny.filterNot { it.equals(rawRule, ignoreCase = true) }.toMutableList()
            val newAsk = curGrants.ask.filterNot { it.equals(rawRule, ignoreCase = true) }.toMutableList()

            when (newDecision.uppercase()) {
                "ALLOW" -> newAllow.add(rawRule)
                "DENY" -> newDeny.add(rawRule)
                "ASK" -> newAsk.add(rawRule)
            }

            val updatedGrants = ai.antigem.data.remote.AgyHubClient.GlobalPermissionGrants(
                allow = newAllow,
                deny = newDeny,
                ask = newAsk
            )
            _globalSecuritySettings.value = cur.copy(globalPermissionGrants = updatedGrants)

            val res = agyHubClient.writeGlobalUserSettings(
                globalPermissionGrants = updatedGrants,
                hubUrl = hubUrl
            )
            if (res.isFailure) {
                _conversationError.value = "更新权限授权失败：${res.exceptionOrNull()?.message}"
                loadSecurityAndProjectSettings()
            }
        }
    }

    // Both settings and composer use the same server-confirmed values.
    private fun updateGlobal(
        autoExec: String? = null, fileAccess: String? = null,
        review: String? = null, sandbox: Boolean? = null
    ) {
        backendScope.launch {
            val hubUrl = AuthPreferences.currentHubUrl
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
            _globalSecuritySettings.value = confirmed.getOrNull()
            _globalSettingsError.value = confirmed.exceptionOrNull()?.message
            confirmed.getOrNull()?.let {
                authPrefs.setCommandAutoExecutionPolicy(it.autoExecutionPolicy)
                authPrefs.setCommandSandboxEnabled(it.enableTerminalSandbox)
            }
        }
    }

    fun updateGlobalArtifactReviewMode(mode: String) = updateGlobal(review = mode)

    fun updateGlobalSecurityPreset(autoExec: String, fileAccess: String) =
        updateGlobal(autoExec = autoExec, fileAccess = fileAccess)

    fun updateGlobalCustomTerminalPolicy(policy: String) = updateGlobal(autoExec = policy)

    fun updateGlobalCustomFileAccessPolicy(policy: String) = updateGlobal(fileAccess = policy)

    fun updateGlobalTerminalSandbox(enabled: Boolean) = updateGlobal(sandbox = enabled)

    fun projectFor(conversation: Conversation?): AgyHubClient.ProjectItem? {
        if (settingsHub != AuthPreferences.currentHubUrl || conversation == null) return null
        return _projectsList.value.singleOrNull {
            if (conversation.cloudProjectId != null) it.id == conversation.cloudProjectId
            else conversation.id in it.conversationIds
        }
    }

    fun commandPolicy(conversation: Conversation?): String {
        val unspecified = "CASCADE_COMMANDS_AUTO_EXECUTION_UNSPECIFIED"
        if (settingsHub != AuthPreferences.currentHubUrl) return unspecified
        val project = projectFor(conversation)
        // A workspace whose Hub project is not yet known must inherit the daemon's own policy.
        if (project == null && (conversation?.workspaceUri?.isNotBlank() == true || conversation?.cloudProjectId != null))
            return unspecified
        return project?.autoExecutionPolicy ?: _globalSecuritySettings.value?.autoExecutionPolicy ?: unspecified
    }

    fun updateProjectReview(project: AgyHubClient.ProjectItem, review: String) =
        patchProject(project, review = review)

    private fun patchProject(project: AgyHubClient.ProjectItem, autoExec: String? = null,
                             fileAccess: String? = null, review: String? = null, inherit: Boolean = false) {
        backendScope.launch {
            val hubUrl = AuthPreferences.currentHubUrl
            if (settingsHub != hubUrl || _projectsList.value.none { it.id == project.id }) return@launch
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
                _projectsList.value = refreshed.getOrNull().orEmpty()
                refreshed.exceptionOrNull()?.message?.let { _conversationError.value = it }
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
