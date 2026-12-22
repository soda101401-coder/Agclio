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
import ai.antigem.data.remote.services.AgyHubPinnedOperation
import ai.antigem.data.remote.services.AgyProjectService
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
import ai.antigem.data.local.LocalCliSandboxPrefs
import ai.antigem.data.local.LocalCliSandboxAgent
import ai.antigem.data.local.LocalServerManager
import kotlinx.coroutines.CoroutineScope

private const val SANDBOX_POLICY = "CASCADE_COMMANDS_AUTO_EXECUTION_PROCEED_IN_SANDBOX"
private const val REVIEW_POLICY = "CASCADE_COMMANDS_AUTO_EXECUTION_OFF"
private const val PLANNING_MODE_UNSPECIFIED = "PLANNING_MODE_UNSPECIFIED"
private const val PLANNING_MODE_OFF = "PLANNING_MODE_OFF"
private const val PLANNING_MODE_ON = "PLANNING_MODE_ON"

internal fun commandPolicyWithoutLocalSandbox(policy: String, sandboxDisabled: Boolean): String =
    if (sandboxDisabled && policy == SANDBOX_POLICY) REVIEW_POLICY else policy

internal fun AgyHubClient.GlobalUserSettings.confirmsTerminalSandbox(enabled: Boolean): Boolean =
    enableTerminalSandbox == enabled && (enabled || autoExecutionPolicy != SANDBOX_POLICY)

/** Antigravity global security settings, planning mode, permission grants, and project presets. */
class AgySecuritySettingsManager(
    private val context: Context,
    private val backendScope: CoroutineScope,
    private val agyHubClient: AgyHubClient,
    private val store: ChatSessionStore
) {

    /**
     * Metadata describing Antigravity CLI 1.6.0 Auto-mode MCP read-only auto-approval behavior:
     * on consumer accounts in Auto mode, MCP tools advertising `readOnlyHint: true` and not
     * `destructiveHint: true` are auto-approved while continuing to enforce explicit `Deny`/`Ask` rules.
     */
    data class McpReadOnlyAutoApprovalInfo(
        val eligibleInCurrentMode: Boolean,
        val autoExecutionPolicy: String,
        val respectsExplicitDenyAndAskRules: Boolean = true,
        val requiresReadOnlyHint: Boolean = true,
        val excludesDestructiveHint: Boolean = true
    )

    private val _conversationError = store.conversationError
    @Volatile private var settingsHub: String? = null
    @Volatile private var settingsOrigin: AgyHubPinnedOperation? = null
    private var settingsRead: Job? = null
    private var settingsReadOrigin: AgyHubPinnedOperation? = null
    // Guarded by this manager's lock; a pre-write refresh cannot overwrite a confirmed mode.
    private var planningConfirmationRevision = 0L

    private fun currentSettingsOrigin(): AgyHubPinnedOperation? =
        settingsOrigin?.takeIf { settingsHub == AuthPreferences.currentHubUrl &&
            runCatching { it.verify() }.isSuccess }

    private val _globalSecuritySettings = MutableStateFlow<AgyHubClient.GlobalUserSettings?>(null)
    val globalSecuritySettings: StateFlow<AgyHubClient.GlobalUserSettings?> = _globalSecuritySettings.asStateFlow()

    private val _planningMode = MutableStateFlow(PLANNING_MODE_UNSPECIFIED)
    val planningMode: StateFlow<String> = _planningMode.asStateFlow()

    val isPlanModeActive: StateFlow<Boolean> = _planningMode
        .map { it == PLANNING_MODE_ON }
        .stateIn(backendScope, SharingStarted.Eagerly, false)

    private val _globalSettingsError = MutableStateFlow<String?>(null)
    val globalSettingsError: StateFlow<String?> = _globalSettingsError.asStateFlow()

    private val _isGlobalSettingsLoading = MutableStateFlow(false)
    val isGlobalSettingsLoading: StateFlow<Boolean> = _isGlobalSettingsLoading.asStateFlow()

    private val _projectsList = MutableStateFlow<List<AgyHubClient.ProjectItem>>(emptyList())
    val projectsList: StateFlow<List<AgyHubClient.ProjectItem>> = _projectsList.asStateFlow()

    private val _isProjectsLoading = MutableStateFlow(false)
    val isProjectsLoading: StateFlow<Boolean> = _isProjectsLoading.asStateFlow()

    private fun AgyHubPinnedOperation.verifyReadTarget() {
        verify()
        check(runtimeId == AgyHubPinnedOperation.capture().runtimeId) { "AGY Hub 运行环境已切换。" }
    }

    @Synchronized
    fun loadSecurityAndProjectSettings(targetHubUrl: String = AuthPreferences.currentHubUrl): Job {
        val hubUrl = targetHubUrl.trim()
        if (hubUrl != AuthPreferences.currentHubUrl) return Job().apply { complete() }
        val origin = runCatching {
            check(hubUrl.isNotBlank()) { "AGY Hub 尚未连接。" }
            AgyHubPinnedOperation.capture()
        }
        val pinned = origin.getOrNull()
        val runningOrigin = settingsReadOrigin
        val running = settingsRead
        if (running?.isActive == true && pinned != null && runningOrigin != null &&
            runningOrigin.runtimeId == pinned.runtimeId && runCatching { runningOrigin.verify() }.isSuccess
        ) return running

        running?.cancel()
        settingsReadOrigin = pinned
        return backendScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            val owner = currentCoroutineContext()[Job]
            var planningAtReadStart = -1L
            try {
                synchronized(this@AgySecuritySettingsManager) {
                    if (settingsRead != owner || hubUrl != AuthPreferences.currentHubUrl) return@launch
                    pinned?.verifyReadTarget()
                    val current = currentSettingsOrigin()
                    if (current == null || current.runtimeId != pinned?.runtimeId) {
                        settingsOrigin = null
                        _globalSecuritySettings.value = null
                        _planningMode.value = PLANNING_MODE_UNSPECIFIED
                        _projectsList.value = emptyList()
                    }
                    _isGlobalSettingsLoading.value = true
                    _isProjectsLoading.value = true
                    _globalSettingsError.value = null
                    planningAtReadStart = planningConfirmationRevision
                }
                val verified = origin.getOrThrow()
                withContext(verified) {
                    val globalRes = agyHubClient.fetchGlobalUserSettings(hubUrl)
                    val projectRes = agyHubClient.fetchAllProjects(hubUrl)
                    synchronized(this@AgySecuritySettingsManager) {
                        if (settingsRead != owner) return@withContext
                        verified.verifyReadTarget()
                        settingsHub = hubUrl
                        settingsOrigin = verified.takeIf { globalRes.isSuccess }
                        _projectsList.value = projectRes.getOrNull().orEmpty()
                        _globalSecuritySettings.value = globalRes.getOrNull()
                        if (planningConfirmationRevision == planningAtReadStart) {
                            _planningMode.value = globalRes.getOrNull()?.planningMode ?: PLANNING_MODE_UNSPECIFIED
                        }
                        _globalSettingsError.value = globalRes.exceptionOrNull()?.message
                    }
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                synchronized(this@AgySecuritySettingsManager) {
                    if (settingsRead == owner && hubUrl == AuthPreferences.currentHubUrl &&
                        (pinned == null || runCatching { pinned.verifyReadTarget() }.isSuccess)
                    ) {
                        settingsOrigin = null
                        _globalSecuritySettings.value = null
                        if (planningConfirmationRevision == planningAtReadStart) {
                            _planningMode.value = PLANNING_MODE_UNSPECIFIED
                        }
                        _projectsList.value = emptyList()
                        _globalSettingsError.value = failure.message
                    }
                }
            } finally {
                synchronized(this@AgySecuritySettingsManager) {
                    if (settingsRead == owner) {
                        _isGlobalSettingsLoading.value = false
                        _isProjectsLoading.value = false
                    }
                }
            }
        }.also { settingsRead = it; it.start() }
    }

    private fun normalizePlanningMode(mode: String): String =
        when (mode.trim().uppercase()) {
            PLANNING_MODE_ON, "ON", "PLAN", "TRUE" -> PLANNING_MODE_ON
            PLANNING_MODE_OFF, "OFF", "BUILD", "FALSE" -> PLANNING_MODE_OFF
            else -> PLANNING_MODE_UNSPECIFIED
        }

    fun effectivePlanningMode(): Boolean = _planningMode.value == PLANNING_MODE_ON

    fun setPlanningMode(enabled: Boolean, onComplete: ((Boolean) -> Unit)? = null) =
        updateGlobalPlanningMode(if (enabled) PLANNING_MODE_ON else PLANNING_MODE_OFF, onComplete)

    fun updateGlobalPlanningMode(mode: String, onComplete: ((Boolean) -> Unit)? = null) {
        val normalized = normalizePlanningMode(mode)
        val pinned = currentSettingsOrigin()
        val targetHubUrl = settingsHub ?: AuthPreferences.currentHubUrl
        if (pinned == null) {
            val msg = "AGY Hub 目标运行环境未就绪或已切换"
            _globalSettingsError.value = msg
            _conversationError.value = msg
            onComplete?.invoke(false)
            return
        }
        backendScope.launch(pinned) {
            var applied = false
            try {
                _globalSettingsError.value = null
                val hubUrl = targetHubUrl.trim()
                if (hubUrl.isBlank() || settingsHub != hubUrl || _globalSecuritySettings.value == null ||
                    runCatching { pinned.verify() }.isFailure) {
                    val msg = "AGY Hub 目标运行环境未就绪或已切换"
                    _globalSettingsError.value = msg
                    _conversationError.value = msg
                    return@launch
                }
                val result = AgyProjectService.instance.writeGlobalUserSettings(
                    hubUrl = hubUrl,
                    planningMode = normalized
                )
                if (AuthPreferences.currentHubUrl != hubUrl || runCatching { pinned.verify() }.isFailure) return@launch
                if (result.isFailure) {
                    val msg = result.exceptionOrNull()?.message ?: "AGY Hub 规划模式保存失败"
                    _globalSettingsError.value = msg
                    _conversationError.value = msg
                    return@launch
                }
                val confirmed = AgyProjectService.instance.fetchPlanningMode(
                    hubUrl = hubUrl,
                    waitUntil = { it == normalized },
                    timeoutMs = 1500L
                )
                if (AuthPreferences.currentHubUrl != hubUrl || runCatching { pinned.verify() }.isFailure) return@launch
                settingsHub = hubUrl
                _globalSettingsError.value = confirmed.exceptionOrNull()?.message
                val observedMode = confirmed.getOrNull()
                if (observedMode != null) synchronized(this@AgySecuritySettingsManager) {
                    if (AuthPreferences.currentHubUrl != hubUrl || runCatching { pinned.verify() }.isFailure) return@launch
                    planningConfirmationRevision++
                    _planningMode.value = observedMode
                    applied = observedMode == normalized
                }
                if (!applied) {
                    val msg = confirmed.exceptionOrNull()?.message ?: "AGY Hub 未确认规划模式变更"
                    _globalSettingsError.value = msg
                    _conversationError.value = msg
                }
            } finally {
                onComplete?.invoke(applied)
            }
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
        val pinned = currentSettingsOrigin() ?: run {
            _conversationError.value = "$errorPrefix：目标运行环境未就绪或已切换"
            return
        }
        backendScope.launch(pinned) {
            val hubUrl = targetHubUrl.trim()
            if (hubUrl.isBlank() || settingsHub != hubUrl || runCatching { pinned.verify() }.isFailure) {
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
            if (AuthPreferences.currentHubUrl != hubUrl || runCatching { pinned.verify() }.isFailure) return@launch
            val updatedGrants = AgyHubClient.GlobalPermissionGrants(
                allow = mutated.allow,
                deny = mutated.deny,
                ask = mutated.ask
            )
            val res = agyHubClient.writeGlobalUserSettings(
                globalPermissionGrants = updatedGrants,
                hubUrl = hubUrl
            )
            if (AuthPreferences.currentHubUrl != hubUrl || runCatching { pinned.verify() }.isFailure) return@launch
            if (res.isFailure) {
                _conversationError.value = "$errorPrefix：${res.exceptionOrNull()?.message}"
                return@launch
            }
            val confirmed = agyHubClient.fetchGlobalUserSettings(hubUrl)
            if (AuthPreferences.currentHubUrl != hubUrl || runCatching { pinned.verify() }.isFailure) return@launch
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
        val pinned = currentSettingsOrigin()
        if (pinned == null || settingsHub != targetHub || _globalSecuritySettings.value == null ||
            (project != null && project !in _projectsList.value)) {
            onComplete?.invoke(false)
            return
        }
        backendScope.launch(pinned) {
            val resolved = RustPermissionManager.agyHubPreset(context, presetId).getOrElse { err ->
                _conversationError.value = err.message ?: "无法解析 AGY Hub 权限预设"
                onComplete?.invoke(false)
                return@launch
            }
            if (AuthPreferences.currentHubUrl != targetHub || runCatching { pinned.verify() }.isFailure) {
                onComplete?.invoke(false)
                return@launch
            }
            if (resolved.inheritGlobal) {
                if (project != null) patchProject(
                    project,
                    autoExec = "CASCADE_COMMANDS_AUTO_EXECUTION_UNSPECIFIED",
                    fileAccess = "AGENT_SETTING_POLICY_UNSPECIFIED",
                    onComplete = onComplete, pinned = pinned
                )
                else onComplete?.invoke(false)
                return@launch
            }
            val autoExec = resolved.autoExecutionPolicy
            val fileAccess = resolved.nonWorkspaceFileAccessPolicy
            if (autoExec == null || fileAccess == null) {
                onComplete?.invoke(false)
                return@launch
            }
            if (project != null) patchProject(project, autoExec, fileAccess, onComplete = onComplete, pinned = pinned)
            else updateGlobal(autoExec = autoExec, fileAccess = fileAccess, targetHubUrl = targetHub, onComplete = onComplete, pinned = pinned)
        }.invokeOnCompletion { cause ->
            if (cause != null) onComplete?.invoke(false)
        }
    }

    // Both settings and composer use the same server-confirmed values.
    private fun updateGlobal(
        autoExec: String? = null, fileAccess: String? = null,
        review: String? = null, sandbox: Boolean? = null,
        targetHubUrl: String = settingsHub ?: AuthPreferences.currentHubUrl,
        onComplete: ((Boolean) -> Unit)? = null,
        pinned: AgyHubPinnedOperation? = currentSettingsOrigin()
    ) {
        if (pinned == null) {
            val msg = "AGY Hub 目标运行环境未就绪或已切换"
            _globalSettingsError.value = msg
            _conversationError.value = msg
            onComplete?.invoke(false)
            return
        }
        backendScope.launch(pinned) {
            var applied = false
            try {
                _globalSettingsError.value = null
                val hubUrl = targetHubUrl.trim()
                if (hubUrl.isBlank() || settingsHub != hubUrl || _globalSecuritySettings.value == null ||
                    runCatching { pinned.verify() }.isFailure) {
                    val msg = "AGY Hub 目标运行环境未就绪或已切换"
                    _globalSettingsError.value = msg
                    _conversationError.value = msg
                    return@launch
                }
                val result = agyHubClient.writeGlobalUserSettings(
                    autoExecutionPolicy = autoExec, nonWorkspaceFileAccessPolicy = fileAccess,
                    artifactReviewMode = review, enableTerminalSandbox = sandbox, hubUrl = hubUrl
                )
                if (AuthPreferences.currentHubUrl != hubUrl || runCatching { pinned.verify() }.isFailure) return@launch
                if (result.isFailure) {
                    val msg = result.exceptionOrNull()?.message ?: "AGY Hub 设置保存失败"
                    _globalSettingsError.value = msg
                    _conversationError.value = msg
                    return@launch
                }
                val matchesExpected: (AgyHubClient.GlobalUserSettings) -> Boolean = { candidate ->
                    (review == null || candidate.artifactReviewMode == review) &&
                        (autoExec == null || candidate.autoExecutionPolicy == autoExec) &&
                        (fileAccess == null || candidate.nonWorkspaceFileAccessPolicy == fileAccess) &&
                        (sandbox == null || candidate.confirmsTerminalSandbox(sandbox))
                }
                val confirmed = agyHubClient.fetchGlobalUserSettings(
                    hubUrl = hubUrl,
                    waitUntil = matchesExpected,
                    timeoutMs = 1500L
                )
                if (AuthPreferences.currentHubUrl != hubUrl || runCatching { pinned.verify() }.isFailure) return@launch
                settingsHub = hubUrl
                _globalSettingsError.value = confirmed.exceptionOrNull()?.message
                val observedSettings = confirmed.getOrNull()
                observedSettings?.let {
                    _globalSecuritySettings.value = it
                    applied = matchesExpected(it)
                }
                if (applied && sandbox != null && ai.antigem.data.local.LocalServerManager.ownsAgyHub()) {
                    ai.antigem.data.local.LocalCliSandboxPrefs.setEnabled(
                        context,
                        ai.antigem.data.local.LocalCliSandboxAgent.AGY,
                        sandbox
                    )
                    if (!sandbox) {
                        val localProjects = _projectsList.value.filter {
                            it.localExecution && (it.sandboxMode == true || it.autoExecutionPolicy == SANDBOX_POLICY)
                        }
                        if (localProjects.isNotEmpty()) {
                            for (project in localProjects) {
                                if (runCatching { pinned.verify() }.isFailure) break
                                agyHubClient.updateProjectSettings(
                                    projectId = project.id,
                                    projectName = project.name,
                                    sandboxMode = false,
                                    autoExecutionPolicy = REVIEW_POLICY.takeIf { project.autoExecutionPolicy == SANDBOX_POLICY },
                                    hubUrl = hubUrl
                                )
                            }
                            agyHubClient.fetchAllProjects(hubUrl).getOrNull()?.let { refreshed ->
                                if (AuthPreferences.currentHubUrl == hubUrl && runCatching { pinned.verify() }.isSuccess) {
                                    _projectsList.value = refreshed
                                }
                            }
                        }
                    }
                }
                if (!applied) {
                    val detail = observedSettings?.let {
                        "（Hub 返回：sandbox=${it.enableTerminalSandbox}, policy=${it.autoExecutionPolicy}）"
                    } ?: "（可能被当前预设或服务端策略锁定）"
                    val msg = confirmed.exceptionOrNull()?.message ?: "AGY Hub 未应用该设置$detail"
                    _globalSettingsError.value = msg
                    _conversationError.value = msg
                }
            } finally {
                onComplete?.invoke(applied)
            }
        }
    }

    fun updateGlobalArtifactReviewMode(mode: String, onComplete: ((Boolean) -> Unit)? = null) =
        updateGlobal(review = mode, onComplete = onComplete)

    fun updateGlobalCustomTerminalPolicy(policy: String) = updateGlobal(autoExec = policy)

    fun updateGlobalCustomFileAccessPolicy(policy: String) = updateGlobal(fileAccess = policy)

    fun updateGlobalTerminalSandbox(enabled: Boolean, onComplete: ((Boolean) -> Unit)? = null) =
        updateGlobal(sandbox = enabled, onComplete = onComplete)

    fun settingsMatchConversation(conversation: Conversation?, unstarted: Boolean = false): Boolean {
        if (currentSettingsOrigin() == null || _globalSecuritySettings.value == null) return false
        if (conversation == null || conversation.isCloud) return true
        val local = ai.antigem.data.local.LocalServerManager
        if (!local.ownsAgyHub()) return true
        val owner = local.agyHubCascadeRuntimeId(context, conversation.id)
        val binding = local.currentAgyHubRpcBinding() ?: return false
        return (owner == null || owner == binding.runtimeId) &&
            currentSettingsOrigin()?.runtimeId == binding.runtimeId
    }

    fun projectFor(conversation: Conversation?, unstarted: Boolean = false): AgyHubClient.ProjectItem? {
        if (!settingsMatchConversation(conversation, unstarted = unstarted) || conversation == null) return null
        val projects = _projectsList.value
        val registered = projects.singleOrNull {
            if (conversation.cloudProjectId != null) it.id == conversation.cloudProjectId
            else conversation.id in it.conversationIds
        }
        if (registered != null) return registered
        // The existing Hub creation path registers local workspaces in default-cli-project.
        // A draft has no daemon conversation ID yet; use only the returned native project.
        return if (unstarted && !conversation.isCloud && !conversation.workspaceUri.isNullOrBlank())
            projects.singleOrNull { it.id == "default-cli-project" }
        else null
    }

    private fun localSandboxDisabled(): Boolean = LocalServerManager.ownsAgyHub() &&
        !LocalCliSandboxPrefs.isEnabled(context, LocalCliSandboxAgent.AGY)

    fun commandPolicy(conversation: Conversation?): String {
        val unspecified = "CASCADE_COMMANDS_AUTO_EXECUTION_UNSPECIFIED"
        if (!settingsMatchConversation(conversation)) return unspecified
        val project = projectFor(conversation)
        // A workspace whose Hub project is not yet known must inherit the daemon's own policy.
        if (project == null && (conversation?.workspaceUri?.isNotBlank() == true || conversation?.cloudProjectId != null))
            return unspecified
        val policy = project?.autoExecutionPolicy ?: _globalSecuritySettings.value?.autoExecutionPolicy ?: unspecified
        return commandPolicyWithoutLocalSandbox(policy, localSandboxDisabled() && conversation?.isCloud != true)
    }

    fun effectiveArtifactReviewMode(conversation: Conversation?, unstarted: Boolean = false): String {
        val project = projectFor(conversation, unstarted = unstarted)
        return project?.artifactReviewMode
            ?: _globalSecuritySettings.value?.artifactReviewMode
            ?: "ARTIFACT_REVIEW_MODE_UNSPECIFIED"
    }

    fun isProjectInheritingGlobal(conversation: Conversation?, unstarted: Boolean = false): Boolean =
        projectFor(conversation, unstarted = unstarted)?.isInheritingGlobal == true

    fun updateConversationReviewMode(
        conversation: Conversation?,
        mode: String,
        unstarted: Boolean = false,
        onComplete: ((Boolean) -> Unit)? = null
    ) {
        val project = projectFor(conversation, unstarted = unstarted)
        if (project != null) updateProjectReview(project, mode, onComplete)
        else updateGlobalArtifactReviewMode(mode, onComplete)
    }

    fun setConversationInheritGlobal(
        conversation: Conversation?,
        unstarted: Boolean = false,
        onComplete: ((Boolean) -> Unit)? = null
    ) {
        val project = projectFor(conversation, unstarted = unstarted)
        if (project != null) setProjectInheritGlobal(project, onComplete)
        else onComplete?.invoke(false)
    }

    fun mcpReadOnlyAutoApprovalInfo(
        conversation: Conversation?,
        isConsumerAccount: Boolean = true
    ): McpReadOnlyAutoApprovalInfo {
        val policy = commandPolicy(conversation)
        val isAutoMode = policy == "CASCADE_COMMANDS_AUTO_EXECUTION_AUTO" ||
            policy == "CASCADE_COMMANDS_AUTO_EXECUTION_EAGER" ||
            policy == SANDBOX_POLICY
        return McpReadOnlyAutoApprovalInfo(
            eligibleInCurrentMode = isConsumerAccount && isAutoMode,
            autoExecutionPolicy = policy
        )
    }

    fun shouldAutoApproveMcpTool(
        conversation: Conversation?,
        readOnlyHint: Boolean,
        destructiveHint: Boolean,
        hasExplicitDenyOrAskRule: Boolean = false,
        isConsumerAccount: Boolean = true
    ): Boolean {
        if (hasExplicitDenyOrAskRule || !readOnlyHint || destructiveHint) return false
        return mcpReadOnlyAutoApprovalInfo(conversation, isConsumerAccount).eligibleInCurrentMode
    }

    fun updateProjectReview(project: AgyHubClient.ProjectItem, review: String, onComplete: ((Boolean) -> Unit)? = null) =
        patchProject(project, review = review, onComplete = onComplete)

    private fun patchProject(project: AgyHubClient.ProjectItem, autoExec: String? = null,
                             fileAccess: String? = null, review: String? = null, inherit: Boolean = false,
                             onComplete: ((Boolean) -> Unit)? = null,
                             pinned: AgyHubPinnedOperation? = currentSettingsOrigin()) {
        val targetHub = AuthPreferences.currentHubUrl
        if (pinned == null) { onComplete?.invoke(false); return }
        backendScope.launch(pinned) {
            var applied = false
            try {
                val hubUrl = targetHub
                if (AuthPreferences.currentHubUrl != hubUrl || settingsHub != hubUrl ||
                    project !in _projectsList.value || runCatching { pinned.verify() }.isFailure) return@launch
                val result = agyHubClient.updateProjectSettings(
                    projectId = project.id, projectName = project.name,
                    autoExecutionPolicy = autoExec, fileAccessPolicy = fileAccess,
                    artifactReviewMode = review, inheritGlobal = inherit, hubUrl = hubUrl
                )
                if (AuthPreferences.currentHubUrl != hubUrl || runCatching { pinned.verify() }.isFailure) return@launch
                if (result.isFailure) {
                    _conversationError.value = result.exceptionOrNull()?.message ?: "工作区设置保存失败"
                    return@launch
                }
                val refreshed = agyHubClient.fetchAllProjects(hubUrl)
                if (AuthPreferences.currentHubUrl == hubUrl && runCatching { pinned.verify() }.isSuccess) {
                    refreshed.getOrNull()?.let { projects ->
                        _projectsList.value = projects
                        applied = projects.any {
                            it.id == project.id &&
                                (!inherit || it.isInheritingGlobal == true) &&
                                (review == null || it.artifactReviewMode == review.takeUnless { value -> value == "ARTIFACT_REVIEW_MODE_UNSPECIFIED" }) &&
                                (autoExec == null || it.autoExecutionPolicy == autoExec.takeUnless { value -> value == "CASCADE_COMMANDS_AUTO_EXECUTION_UNSPECIFIED" }) &&
                                (fileAccess == null || it.fileAccessPolicy == fileAccess.takeUnless { value -> value == "AGENT_SETTING_POLICY_UNSPECIFIED" })
                        }
                    }
                    if (!applied) _conversationError.value = refreshed.exceptionOrNull()?.message ?: "工作区设置未确认"
                }
            } finally {
                onComplete?.invoke(applied)
            }
        }
    }

    fun setProjectInheritGlobal(
        project: AgyHubClient.ProjectItem,
        onComplete: ((Boolean) -> Unit)? = null
    ) = patchProject(project, inherit = true, onComplete = onComplete)

}
