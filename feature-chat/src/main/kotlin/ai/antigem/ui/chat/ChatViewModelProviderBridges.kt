package ai.antigem.ui.chat

import ai.antigem.data.agent.BackgroundReadback
import ai.antigem.data.agent.acp.AgyAcpAccount
import ai.antigem.data.agent.agy.AgyMcpManager
import ai.antigem.data.agent.claude.ClaudeAccountManager
import ai.antigem.data.agent.claude.ClaudeSessionFacade
import ai.antigem.data.agent.claude.ClaudeTranscript
import ai.antigem.data.agent.codex.CodexSessionFacade
import ai.antigem.data.agent.codex.captureBackgroundTurn
import ai.antigem.data.agent.codex.ensureThreadReadyForVoice
import ai.antigem.data.agent.codex.readBackgroundTurn
import ai.antigem.data.agent.codex.readSessionMcpStatus
import ai.antigem.data.agent.dsh.DshChatBackend
import ai.antigem.data.agent.opencode.OpenCodeSessionFacade
import ai.antigem.data.agent.opencode.OpenCodeTranscript
import ai.antigem.data.agent.paseo.PaseoAgentSettings
import ai.antigem.data.agent.paseo.PaseoPermission
import ai.antigem.data.agent.paseo.PaseoPermissionAction
import ai.antigem.data.agent.paseo.PaseoV2Controller
import ai.antigem.data.remote.dto.AskQuestionResponseItemDto
import ai.antigem.data.session.ProviderId
import ai.antigem.data.session.RustBridgeControlStore
import ai.antigem.domain.model.Conversation
import ai.antigem.protocol.dsh.DshQuestionAnswer
import ai.antigem.protocol.dsh.DshUserQuestionRequest
import ai.antigem.ui.claude.ClaudeSettingsDeps
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.JsonObject

/**
 * Provider-specific UI bridge extensions for [ChatViewModel] (screens, overlays, banners, dialogs
 * inside `ai.antigem.ui.chat`). Keeps [ChatViewModel] focused on provider-agnostic orchestration.
 */

// ==================== AGY ====================

internal val ChatViewModel.agyIsServerOnline get() = agyBackend.isServerOnline
internal val ChatViewModel.agyIsBridgeOnline get() = agyBackend.isBridgeOnline
internal val ChatViewModel.agyHubAuthInfo get() = agyBackend.agyAuthInfo
internal val ChatViewModel.agyEnabledModels get() = agyBackend.enabledModels

internal fun ChatViewModel.clearPendingAgyLoginUrl() = agyBackend.clearPendingLoginUrl()
internal fun ChatViewModel.clearAgyLoginIssue() = agyBackend.clearAgyLoginIssue()
internal fun ChatViewModel.dismissSideQuestion() = agyBackend.dismissSideQuestion()
internal fun ChatViewModel.forkAgyConversation(hubConversationId: String, targetStepIndex: Int) =
    agyBackend.forkConversation(hubConversationId, targetStepIndex)
internal fun ChatViewModel.setNewAgyChatCloudProject(projectId: String?) =
    RustBridgeControlStore.selectAgyCloudProject(projectId)
internal fun ChatViewModel.activeAgyHubUrl(conversationId: String) = agyBackend.activeHubUrl(conversationId)
internal fun ChatViewModel.setAgyConversationPinned(id: String, pinned: Boolean) = agyBackend.setPinned(id, pinned)
internal fun ChatViewModel.cancelAgyLogin() = agyBackend.cancelAgyLogin()
internal fun ChatViewModel.logoutFromAgyHub() = agyBackend.logoutFromAgyHub()
internal suspend fun ChatViewModel.ensureAgyHubReadyForDictation(conversationId: String) =
    agyBackend.ensureAgyHubReadyForDictation(conversationId)
internal suspend fun ChatViewModel.ensureAgyCascadeStartedForVoice(conversationId: String) =
    agyBackend.ensureCascadeStartedForVoice(conversationId)
internal fun ChatViewModel.agyModelOfChat(conversationId: String) = agyBackend.modelOfChat(conversationId)
internal fun ChatViewModel.startAgyPersistentStream(cascadeId: String) = agyBackend.startPersistentStream(cascadeId)
internal suspend fun ChatViewModel.resolveReadyAgyHubForPrewarm(conversationId: String) =
    agyBackend.resolveReadyAgyHubForPrewarm(conversationId)
internal fun ChatViewModel.clearAgyCsrfToken() = agyHubClient.clearCsrfToken()

// ==================== PASEO & ACP ====================

internal val ChatViewModel.acpBackgroundReadinessChanges: StateFlow<Long> get() = acpBackend.backgroundReadinessChanges
internal val ChatViewModel.observedAgyAcpAccount get() = acpBackend.agyAcpAccount
internal val ChatViewModel.observedAgyAcpLoginUrl get() = acpBackend.agyLoginUrl

internal fun ChatViewModel.ensureAcpConnected(conversationId: String) = acpBackend.ensureConnected(conversationId)
internal fun ChatViewModel.acpControls(conversationId: String) = acpBackend.controls(conversationId)
internal suspend fun ChatViewModel.signInAgyAcp(conversationId: String?): AgyAcpAccount {
    val account = acpBackend.signInAgy()
    if (account.state == "authenticated") {
        conversationId?.let(acpBackend::ensureConnected)
    }
    return account
}

internal fun ChatViewModel.answerPaseoPermission(
    pending: PaseoPermission,
    action: PaseoPermissionAction,
) = paseoBackend.answerPermission(pending, action)

internal fun ChatViewModel.answerPaseoQuestion(
    pending: PaseoPermission,
    answers: Map<String, List<String>>?,
) = paseoBackend.answerQuestion(pending, answers)

internal fun ChatViewModel.refreshPaseoTeams() = paseoBackend.refresh()

internal suspend fun ChatViewModel.createPaseoAgent(
    title: String,
    cwd: String,
    prompt: String,
    settings: PaseoAgentSettings,
    parentId: String,
    requestedWorkspaceId: String,
    idempotencyKey: String?,
    openConversation: Boolean,
) = paseoBackend.createAgent(
    title = title,
    cwd = cwd,
    prompt = prompt,
    settings = settings,
    parentId = parentId,
    requestedWorkspaceId = requestedWorkspaceId,
    idempotencyKey = idempotencyKey,
    openConversation = openConversation,
)

internal fun ChatViewModel.selectPaseoProvider(providerId: String, modelId: String?) =
    paseoBackend.selectPaseoProvider(providerId, modelId)

internal fun ChatViewModel.setDefaultPaseoSelection(provider: String, model: String?, profileId: String?) =
    paseoBackend.setDefaultPaseoSelection(provider, model, profileId)

internal fun ChatViewModel.refreshPaseoProviders() = paseoBackend.refreshProviders()

// ==================== OPENCODE ====================

internal val ChatViewModel.openCodeConnectedProviders: StateFlow<List<String>> get() = openCodeBackend.connectedProviders
internal val ChatViewModel.openCodeChildInteractions get() = openCodeBackend.childInteractions
internal val ChatViewModel.openCodeNativeRevert get() = openCodeBackend.nativeRevert
internal val ChatViewModel.openCodeNativeCompactionRequest get() = openCodeBackend.nativeCompactionRequest
internal val ChatViewModel.openCodeIsStreaming
    get() = backendRegistry.rustBackend(ProviderId.OPENCODE)?.isStreaming ?: openCodeBackend.isStreaming
internal val ChatViewModel.openCodePendingPermissions get() = openCodeBackend.pendingPermissions
internal val ChatViewModel.openCodeState get() = openCodeBackend.state
internal val ChatViewModel.openCodeStatus get() = openCodeBackend.status
internal val ChatViewModel.openCodeChatModelsError get() = openCodeBackend.chatModelsError

internal fun ChatViewModel.observeOpenCodeSpeedBaseIds() = openCodeBackend.observeSpeedBaseIds()
internal fun ChatViewModel.replyOpenCodePermission(permissionId: String, reply: String) =
    openCodeBackend.replyPermission(permissionId, reply)
internal fun ChatViewModel.replyOpenCodePermission(
    permission: OpenCodeTranscript.Permission,
    reply: String,
    message: String? = null,
) = openCodeBackend.replyPermission(permission, reply, message)
internal fun ChatViewModel.settleOpenCodeNativeRevert(sessionId: String, messageId: String, reviewId: String, commit: Boolean) =
    openCodeBackend.settleNativeRevert(sessionId, messageId, reviewId, commit)
internal suspend fun ChatViewModel.readOpenCodeNativeContext(sessionId: String) =
    openCodeBackend.readNativeContext(sessionId)
internal fun ChatViewModel.requestOpenCodeNativeCompaction(
    snapshot: OpenCodeSessionFacade.NativeContextSnapshot,
) = openCodeBackend.requestNativeCompaction(snapshot)
internal suspend fun ChatViewModel.prepareOpenCodeNativeMove(id: String) = openCodeBackend.prepareNativeMove(id)
internal suspend fun ChatViewModel.confirmOpenCodeNativeMove(
    review: OpenCodeSessionFacade.NativeMoveReview,
) = openCodeBackend.confirmNativeMove(review)
internal fun ChatViewModel.refreshOpenCodeSlashCommands() = openCodeBackend.refreshSlashCommands()
internal fun ChatViewModel.replyOpenCodeNativeForm(
    request: OpenCodeTranscript.Form,
    content: JsonObject?,
) = openCodeBackend.replyNativeForm(request, content)
internal suspend fun ChatViewModel.exportOpenCodeNativeSession(id: String, sanitize: Boolean) =
    openCodeBackend.exportNativeSession(id, sanitize)
internal fun ChatViewModel.openCodeNativeRuntimeId(sessionId: String) = openCodeBackend.nativeRuntimeId(sessionId)

// ==================== CLAUDE ====================

internal val ChatViewModel.claudeControlMessages get() = claudeBackend.controlMessages
internal val ChatViewModel.claudePendingPermissions get() = claudeBackend.pendingPermissions
internal val ChatViewModel.claudeModelsError get() = claudeBackend.modelsError
internal val ChatViewModel.claudeAccountStatus get() = claudeAccount.status
internal val ChatViewModel.claudeAccountState get() = claudeAccount.state
internal val ChatViewModel.claudeSessionAccount get() = claudeAccount.sessionAccount
internal val ChatViewModel.claudeStatusError get() = claudeAccount.statusError

internal fun ChatViewModel.refreshClaudeAccountStatus() = claudeAccount.refreshStatus()
internal fun ChatViewModel.refreshClaudeInfoForChat() = claudeBackend.refreshInfoForChat()
internal fun ChatViewModel.claudeAppCommand(text: String) = claudeBackend.appCommand(text)
internal fun ChatViewModel.approveClaudePlan(
    pending: ClaudeTranscript.PendingPermission,
    nextMode: String,
) = claudeBackend.approvePlan(pending, nextMode)
internal fun ChatViewModel.keepClaudePlanning(
    pending: ClaudeTranscript.PendingPermission,
    feedback: String,
) = claudeBackend.keepPlanning(pending, feedback)
internal fun ChatViewModel.approveClaudeToolAlways(
    pending: ClaudeTranscript.PendingPermission,
    optionIndex: Int,
) = claudeBackend.approveToolAlways(pending, optionIndex)
internal fun ChatViewModel.rejectClaudeToolById(
    pending: ClaudeTranscript.PendingPermission,
    reason: String?,
) = claudeBackend.rejectToolById(pending, reason)
internal fun ChatViewModel.submitClaudeChoices(
    pending: ClaudeTranscript.PendingPermission,
    responses: List<AskQuestionResponseItemDto>,
) = claudeBackend.submitChoices(pending, responses)
internal fun ChatViewModel.skipClaudeChoices(
    pending: ClaudeTranscript.PendingPermission,
) = claudeBackend.skipChoices(pending)
internal fun ChatViewModel.refreshClaudeContextUsage() = claudeBackend.refreshContextUsage()
internal fun ChatViewModel.restartClaudeChat(id: String, onDone: (String) -> Unit) = claudeBackend.restartChat(id, onDone)
internal fun ChatViewModel.claudeNativeRuntimeId(id: String) = claudeBackend.nativeRuntimeId(id)
internal fun ChatViewModel.claudeRequiresNativeAccount(id: String) = claudeBackend.requiresNativeAccount(id)

// ==================== CODEX ====================

internal val ChatViewModel.codexState get() = codexBackend.state
internal val ChatViewModel.codexStatus get() = codexBackend.status
internal val ChatViewModel.codexAccount get() = codexBackend.account
internal val ChatViewModel.codexModelsError get() = codexBackend.modelsError
internal val ChatViewModel.codexFocusedNativeAccount get() = codexBackend.focusedNativeAccount
internal val ChatViewModel.codexGoal get() = codexBackend.goal
internal val ChatViewModel.codexGoalBusy get() = codexBackend.goalBusy
internal val ChatViewModel.codexGoalLoaded get() = codexBackend.goalLoaded
internal val ChatViewModel.codexGoalError get() = codexBackend.goalError
internal val ChatViewModel.codexNativeChildrenRevision get() = codexBackend.nativeChildrenRevision

internal fun ChatViewModel.refreshCodexSkills(includeExtensions: Boolean = true) =
    codexBackend.refreshSkills(includeExtensions = includeExtensions)
internal fun ChatViewModel.codexAppCommand(text: String) = codexBackend.appCommand(text)
internal fun ChatViewModel.codexNativeRuntimeId(conversationId: String) = codexBackend.nativeRuntimeId(conversationId)
internal suspend fun ChatViewModel.readCodexSessionMcpStatus(threadId: String) = codexBackend.readSessionMcpStatus(threadId)
internal suspend fun ChatViewModel.captureCodexTurn(chat: Conversation, modelId: String) =
    codexBackend.captureBackgroundTurn(chat, modelId)
internal suspend fun ChatViewModel.readCodexBackgroundTurn(
    chat: Conversation,
    anchor: BackgroundReadback,
) = codexBackend.readBackgroundTurn(chat, anchor)
internal suspend fun ChatViewModel.ensureCodexThreadReadyForVoice(id: String, onThreadReady: (String) -> Unit) =
    codexBackend.ensureThreadReadyForVoice(id, onThreadReady)
internal fun ChatViewModel.codexGoalAction(
    argument: String,
    objective: Boolean = false,
    tokenBudget: Long? = null,
    quiet: Boolean = false,
) = codexBackend.goalAction(argument, objective, tokenBudget, quiet)
internal suspend fun ChatViewModel.codexNativeBackgroundTerminals(threadId: String) =
    codexBackend.nativeBackgroundTerminals(threadId)
internal suspend fun ChatViewModel.terminateCodexNativeBackgroundTerminal(
    threadId: String,
    terminal: CodexSessionFacade.NativeBackgroundTerminal,
) = codexBackend.terminateNativeBackgroundTerminal(threadId, terminal)
internal suspend fun ChatViewModel.cleanCodexNativeBackgroundTerminals(threadId: String) =
    codexBackend.cleanNativeBackgroundTerminals(threadId)
internal suspend fun ChatViewModel.codexNativeChildren(parentId: String) = codexBackend.nativeChildren(parentId)
internal suspend fun ChatViewModel.codexNativeChildHistory(parentId: String, childId: String) =
    codexBackend.nativeChildHistory(parentId, childId)

// ==================== DSH ====================

internal val ChatViewModel.dshSignInAccountManager get() = dshBackend.accountManager
internal val ChatViewModel.dshRemoteBaseUrl get() = dshBackend.remoteBaseUrl
internal val ChatViewModel.dshRuntimeStatus get() = dshBackend.runtimeStatus
internal val ChatViewModel.dshChatAccountState get() = dshBackend.chatAccountState
internal val ChatViewModel.dshChatConnected get() = dshBackend.chatConnected
internal val ChatViewModel.dshConversationError get() = dshBackend.conversationError
internal val ChatViewModel.dshPendingInteractions get() = dshBackend.pendingInteractions
internal val ChatViewModel.dshGoalState get() = dshBackend.goalState

internal fun ChatViewModel.dshActivePermissionPreset(): String = dshBackend.activePermissionPreset.value
internal fun ChatViewModel.dshHasAutoPermissionPreset(): Boolean =
    dshBackend.permissionPresets.value.any { it.id.equals("auto", ignoreCase = true) }
internal fun ChatViewModel.approveDshAndEnableAutoPreset(eventId: String, sessionId: String, preset: String) =
    dshBackend.approveAndEnableAutoPreset(eventId, sessionId, preset = preset)
internal fun ChatViewModel.respondDshApproval(eventId: String, allow: Boolean, reason: String? = null) =
    dshBackend.respondApproval(eventId, allow = allow, reason = reason)
internal suspend fun ChatViewModel.killDshJob(jobId: String) = dshBackend.killJob(jobId)
internal suspend fun ChatViewModel.setDshAgentTeamEnabled(enabled: Boolean) = dshBackend.setAgentTeamEnabled(enabled)
internal fun ChatViewModel.answerDshQuestion(
    question: DshUserQuestionRequest,
    answers: List<DshQuestionAnswer>,
) = dshBackend.answerQuestion(question, answers)
internal fun ChatViewModel.rejectDshQuestion(question: DshUserQuestionRequest) =
    dshBackend.rejectQuestion(question)
internal fun ChatViewModel.startDshOfficialSignIn() = dshBackend.startOfficialSignIn()
internal fun ChatViewModel.dismissDshAccountAlert() = dshBackend.dismissAccountAlert()
internal fun ChatViewModel.actOnDshActionCard(cardId: String, verb: String) = dshBackend.actOnActionCard(cardId, verb)
internal fun ChatViewModel.dshFileLinkOrigin(conversationId: String, messageId: String) =
    dshBackend.fileLinkOrigin(conversationId, messageId)
internal fun ChatViewModel.refreshDshSlashCommands() = dshBackend.refreshSlashCommands()
internal suspend fun ChatViewModel.dshSessionRefCandidates(query: String) = dshBackend.sessionRefCandidates(query)
internal suspend fun ChatViewModel.markDshSessionUnread(sessionId: String) = dshBackend.markSessionUnread(sessionId)
internal suspend fun ChatViewModel.refreshDshGoal() = dshBackend.refreshGoal()
internal suspend fun ChatViewModel.editDshGoal(objective: String) = dshBackend.editGoal(objective)
internal suspend fun ChatViewModel.pauseDshGoal() = dshBackend.pauseGoal()
internal suspend fun ChatViewModel.resumeDshGoal() = dshBackend.resumeGoal()
internal suspend fun ChatViewModel.clearDshGoal() = dshBackend.clearGoal()

// ==================== OVERLAY / SHEET DEPENDENCY BUNDLES ====================

internal data class ExternalSheetDeps(
    val claudeBackend: ClaudeSessionFacade,
    val claudeAccount: ClaudeAccountManager,
    val codexBackend: CodexSessionFacade,
    val openCodeBackend: OpenCodeSessionFacade,
    val dshBackend: DshChatBackend,
)

internal fun ChatViewModel.externalSheetDeps(): ExternalSheetDeps = ExternalSheetDeps(
    claudeBackend = claudeBackend,
    claudeAccount = claudeAccount,
    codexBackend = codexBackend,
    openCodeBackend = openCodeBackend,
    dshBackend = dshBackend,
)

internal data class SettingsOverlayDeps(
    val claude: ClaudeSettingsDeps,
    val openCode: OpenCodeSessionFacade,
    val codex: CodexSessionFacade,
    val dsh: DshChatBackend,
    val paseo: PaseoV2Controller,
    val mcpManager: AgyMcpManager,
)

internal fun ChatViewModel.settingsOverlayDeps(): SettingsOverlayDeps = SettingsOverlayDeps(
    claude = ClaudeSettingsDeps(claudeAccount, claudeConfig, claudeBackend, claudePrefs),
    openCode = openCodeBackend,
    codex = codexBackend,
    dsh = dshBackend,
    paseo = paseoBackend,
    mcpManager = mcpManager,
)
