package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import android.content.res.Resources
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource

import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsButtonKind

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ai.antigem.ui.designsystem.DsExpandableContent
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import ai.antigem.data.agent.AgentApproval
import ai.antigem.data.agent.AgentConnection
import ai.antigem.data.agent.codex.CodexPending
import ai.antigem.data.agent.codex.codexApprovalReply
import ai.antigem.data.agent.codex.codexElicitationResponse
import kotlinx.serialization.json.JsonObject
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.chatContentColors
import ai.antigem.ui.agents.ApprovalChoice
import ai.antigem.ui.agents.ApprovalItem
import ai.antigem.ui.components.SecretMasking
import ai.antigem.ui.claude.ClaudePickerSheet
import ai.antigem.ui.claude.PickerOption

/** Connection recovery only; model/session options belong to the shared composer model card. */
@Composable
internal fun AgentConnectionStrip(
    agent: AgentKind,
    connection: AgentConnection,
    connectionError: String? = null,
    onConnect: (() -> Unit)?,
    acpProviderName: String? = null,
    onOpenAcpSettings: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val accent = MaterialTheme.colorScheme.primary
    val uriHandler = LocalUriHandler.current
    val resources = LocalResources.current
    val locales = LocalConfiguration.current.locales
    var showInstallSheet by remember { mutableStateOf(false) }
    val missingRuntime = remember(connectionError) { isMissingRuntimeError(connectionError) }
    val missingExecutable = remember(connectionError, missingRuntime) {
        if (missingRuntime) null else extractMissingExecutable(connectionError)
    }
    val installGuide = remember(agent, missingExecutable, acpProviderName, locales) {
        if (!acpProviderName.isNullOrBlank()) {
            AcpInstallGuide(
                binary = missingExecutable ?: acpProviderName,
                title = resources.getString(R.string.agclio_chat_connection_acp_docs),
                description = resources.getString(R.string.agclio_chat_connection_acp_docs_for_provider, acpProviderName),
                url = "https://agentclientprotocol.com",
            )
        } else {
            acpInstallGuide(resources, agent, missingExecutable)
        }
    }
    val looksLikeAuthError = remember(connectionError) {
        val lower = connectionError?.lowercase().orEmpty()
        listOf(
            "auth", "login", "token", "api key", "apikey", "401", "http 403", "403 ",
            "unauthorized", "forbidden", "revoked", "invalid_credential", "登录", "认证"
        ).any { it in lower }
    }
    if (connection == AgentConnection.READY) return
    if (connection == AgentConnection.DISCONNECTED && connectionError.isNullOrBlank()) return
    val noticeModifier = modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 4.dp)
    val customName = acpProviderName?.takeIf { it.isNotBlank() }
    val providerLabel = customName ?: ai.antigem.domain.model.AgentNames.full(agent)
    val runtimeAction = onOpenAcpSettings
    val conciseDetail = remember(connectionError, missingRuntime, missingExecutable, looksLikeAuthError, providerLabel, locales) {
        when {
            missingRuntime -> resources.getString(R.string.onboarding_chat_runtime_missing_detail)
            missingExecutable != null -> null
            looksLikeAuthError -> resources.getString(R.string.onboarding_chat_auth_required_detail, providerLabel)
            connectionError.isNullOrBlank() -> null
            else -> {
                val normalized = connectionError.replace(Regex("\\s+"), " ").trim()
                when {
                    normalized.isEmpty() -> resources.getString(R.string.onboarding_chat_connection_error_summary)
                    normalized.length <= 220 -> normalized
                    else -> normalized.take(217).trimEnd() + "…"
                }
            }
        }
    }
    if (connection == AgentConnection.DISCONNECTED && onConnect == null && !missingRuntime &&
        missingExecutable == null && !looksLikeAuthError
    ) {
        ai.antigem.ui.designsystem.DsHintBanner(
            text = conciseDetail ?: stringResource(R.string.chat_cli_wakes_on_send),
            tone = ai.antigem.ui.designsystem.DsStatusTone.WARNING,
            modifier = noticeModifier
        )
        return
    }
    when (connection) {
        AgentConnection.DISCONNECTED -> ai.antigem.ui.designsystem.DsConnectionNotice(
            title = when {
                missingRuntime ->
                    stringResource(R.string.onboarding_chat_runtime_missing_title)
                missingExecutable != null ->
                    stringResource(R.string.agclio_connection_missing_service, missingExecutable)
                looksLikeAuthError && customName != null ->
                    stringResource(R.string.agclio_chat_connection_provider_auth_required, customName)
                looksLikeAuthError ->
                    stringResource(R.string.onboarding_chat_auth_required_title)
                customName != null ->
                    stringResource(R.string.agclio_chat_connection_provider_connect_failed, customName)
                else ->
                    stringResource(R.string.agclio_connection_disconnected)
            },
            actionLabel = when {
                missingRuntime && runtimeAction != null ->
                    stringResource(R.string.onboarding_chat_open_runtime_settings)
                missingExecutable != null ->
                    stringResource(R.string.agclio_connection_install_guide)
                looksLikeAuthError && onOpenAcpSettings != null ->
                    stringResource(R.string.agclio_chat_connection_login_settings)
                else ->
                    stringResource(R.string.agclio_connection_retry)
            },
            onAction = when {
                missingRuntime && runtimeAction != null -> runtimeAction
                missingExecutable != null -> ({ showInstallSheet = true })
                looksLikeAuthError && onOpenAcpSettings != null -> onOpenAcpSettings
                else -> onConnect ?: runtimeAction ?: {}
            },
            modifier = noticeModifier,
            detail = conciseDetail
        )
        AgentConnection.CONNECTING -> ai.antigem.ui.designsystem.DsLoadingRow(
            androidx.compose.ui.res.stringResource(ai.antigem.core.resources.R.string.agclio_connection_connecting), modifier = noticeModifier
        )
        AgentConnection.READY -> Unit
    }

    if (showInstallSheet) {
        ClaudePickerSheet(
            title = if (customName != null) stringResource(R.string.agclio_chat_connection_provider_missing, customName) else stringResource(R.string.agclio_chat_connection_acp_missing),
            detail = stringResource(R.string.agclio_chat_connection_provider_missing_details, missingExecutable ?: installGuide.binary),
            onDismiss = { showInstallSheet = false },
            agent = agent,
        ) {
            if (onOpenAcpSettings != null) {
                PickerOption(
                    title = stringResource(R.string.agclio_chat_connection_open_acp_settings),
                    description = stringResource(R.string.agclio_chat_connection_open_acp_settings_details),
                    color = accent,
                    selected = false,
                    icon = DsRoundedIcons.Settings,
                    onClick = {
                        showInstallSheet = false
                        onOpenAcpSettings()
                    },
                )
            }
            PickerOption(
                title = installGuide.title,
                description = installGuide.description,
                color = accent,
                selected = false,
                icon = DsRoundedIcons.External,
                onClick = {
                    showInstallSheet = false
                    runCatching { uriHandler.openUri(installGuide.url) }
                },
            )
            PickerOption(
                title = stringResource(R.string.agclio_chat_connection_recheck_connect),
                description = stringResource(R.string.agclio_chat_connection_retry_after_install),
                color = chatContentColors().warning,
                selected = false,
                icon = DsRoundedIcons.Refresh,
                onClick = {
                    showInstallSheet = false
                    onConnect?.invoke()
                },
            )
        }
    }
}

private data class AcpInstallGuide(
    val binary: String,
    val title: String,
    val description: String,
    val url: String,
)

private fun isMissingRuntimeError(error: String?): Boolean {
    if (error.isNullOrBlank()) return false
    val lower = error.lowercase()
    return lower.contains("selected runtime is not installed") ||
        lower.contains("independent linux environment is missing") ||
        lower.contains("linux environment not installed") ||
        lower.contains("未安装本地 linux 运行环境") ||
        lower.contains("缺少独立 linux 环境")
}

private fun extractMissingExecutable(error: String?): String? {
    if (error.isNullOrBlank()) return null
    val marker = "Executable not found:"
    val idx = error.indexOf(marker, ignoreCase = true)
    if (idx >= 0) {
        return error.substring(idx + marker.length).trim().lineSequence().firstOrNull()?.trim()?.takeIf { it.isNotBlank() }
    }
    val accessMarker = "Executable not accessible:"
    val idx2 = error.indexOf(accessMarker, ignoreCase = true)
    if (idx2 >= 0) {
        return error.substring(idx2 + accessMarker.length).trim().substringAfterLast('/').takeIf { it.isNotBlank() }
    }
    if (error.contains("ENOENT", ignoreCase = true)) {
        val candidate = Regex("""(?:spawn|exec|open|stat)\s+([^\s'"]+)""", RegexOption.IGNORE_CASE)
            .find(error)?.groupValues?.getOrNull(1)?.substringAfterLast('/')
            ?.takeIf { it.isNotBlank() }
        return candidate ?: "acp"
    }
    return null
}

private fun acpInstallGuide(resources: Resources, agent: AgentKind, missingBinary: String?): AcpInstallGuide {
    val bin = (missingBinary ?: "").lowercase()
    return when {
        bin.contains("codex") || agent == AgentKind.CODEX -> AcpInstallGuide(
            binary = "codex-acp",
            title = resources.getString(R.string.agclio_chat_connection_install_codex_acp),
            description = resources.getString(R.string.agclio_chat_connection_install_codex_acp_details),
            url = "https://github.com/agentclientprotocol/codex-acp",
        )
        bin.contains("opencode") || agent == AgentKind.OPENCODE -> AcpInstallGuide(
            binary = "opencode",
            title = resources.getString(R.string.agclio_chat_connection_install_opencode),
            description = resources.getString(R.string.agclio_chat_connection_install_opencode_details),
            url = "https://opencode.ai/docs/cli/",
        )
        bin.contains("agy") || agent == AgentKind.AGY -> AcpInstallGuide(
            binary = "agy",
            title = resources.getString(R.string.agclio_chat_connection_install_agy),
            description = resources.getString(R.string.agclio_chat_connection_install_agy_details),
            url = "https://antigravity.google",
        )
        else -> AcpInstallGuide(
            binary = missingBinary ?: "acp",
            title = resources.getString(R.string.agclio_chat_connection_install_acp_other),
            description = resources.getString(R.string.agclio_chat_connection_install_acp_other_details),
            url = "https://agentclientprotocol.com",
        )
    }
}

internal fun AgentApproval.toApprovalItem(agent: AgentKind, cancelLabel: String, answer: (String, String?) -> Unit): ApprovalItem {
    val actions = choices.filterNot { it.id == denyId }
        .map { choice -> ApprovalChoice(choice.label, choice.description.ifBlank { null }) { answer(id, choice.id) } }
    val nativeActions = if (choices.any { it.approvalKind != null }) buildList<Pair<ApprovalChoice, DsButtonKind>> {
        choices.forEach { choice ->
            val kind = when (choice.approvalKind) {
                "allow_once" -> DsButtonKind.PRIMARY
                "reject_once", "reject_always" -> DsButtonKind.DANGER
                else -> DsButtonKind.SECONDARY
            }
            add(ApprovalChoice(choice.label, choice.description.ifBlank { null }) { answer(id, choice.id) } to kind)
        }
        if (denyId == null) add(ApprovalChoice(cancelLabel) { answer(id, null) } to DsButtonKind.TEXT)
    } else null
    return ApprovalItem(
        key = id,
        agent = agent,
        icon = DsRoundedIcons.Security,
        title = SecretMasking.mask(title).maskedText,
        preview = preview?.let { SecretMasking.mask(it).maskedText },
        primary = actions.firstOrNull() ?: ApprovalChoice(cancelLabel) { answer(id, null) },
        secondary = actions.drop(1),
        denyLabel = choices.firstOrNull { it.id == denyId }?.label ?: cancelLabel,
        nativeActions = nativeActions,
        onDeny = { answer(id, denyId) },
    )
}

/** Request docking and its waiting phase share the same native approval/question projection. */
@Composable
internal fun AgentComposerRequests(
    viewModel: ChatViewModel,
    state: ChatComposerUiState,
    activeControls: ai.antigem.data.agent.AgentChatControls?,
    onDockedQuestionChanged: (String?) -> Unit,
): ai.antigem.domain.model.AgentRunPhase? {
    val context = androidx.compose.ui.platform.LocalContext.current
    val resources = LocalResources.current
    val locales = LocalConfiguration.current.locales
    val currentConv = state.currentConv
    val paseoQuestion = state.paseoPermission?.takeIf { state.isPaseoChat && it.isQuestion }
    val codex = if (state.isCodexChat && activeControls == null && !state.isPaseoChat)
        viewModel.codexRequestBackend(currentConv) else null
    val codexThread = currentConv?.id?.takeIf { codex != null }
    val codexPending = remember(codexThread, state.codexPending) {
        codexThread?.let { thread -> state.codexPending.mapNotNull { it.forCodexThread(thread) } }.orEmpty()
    }
    val codexElicitation = codexPending.firstOrNull { it.isElicitation }
    val codexQuestion = codexPending.firstOrNull { it.isQuestion }
    val codexApprovals = codexPending.filterNot { it.isElicitation || it.isQuestion }
    var codexAnswering by remember(state.activeConversationKey, codex) { mutableStateOf(emptySet<String>()) }
    LaunchedEffect(codexPending) { codexAnswering = codexAnswering.intersect(codexPending.map { it.key }.toSet()) }
    fun submitCodex(request: CodexPending, result: JsonObject, feedback: String? = null): Boolean {
        val backend = codex ?: return false
        val thread = codexThread ?: return false
        val approval = state.codexPending.firstOrNull { it.requestId == request.key && it.forCodexThread(thread) == request }
            ?: return false
        if (request.key in codexAnswering) return false
        codexAnswering += request.key
        val note = request.denialNote(feedback)
        return backend.respondCurrentApproval(thread, approval, result,
            onAccepted = { if (note != null) backend.dispatchNativeAction(thread, "turn/steer", note) },
            onFailure = { error ->
                codexAnswering -= request.key
                viewModel.agentUiHooks.onErrorMessage(error)
            },
        ).also { if (!it) codexAnswering -= request.key }
    }
    val currentCodexReply by rememberUpdatedState<(CodexPending, JsonObject, String?) -> Boolean>(::submitCodex)
    val pendingApprovals = if (state.isAgyChat && activeControls == null && !state.isPaseoChat)
        viewModel.pendingApprovals.collectAsStateWithLifecycle().value else emptyList()
    val approvalItems = when {
        state.isPaseoChat -> remember(state.activeConversationKey, currentConv?.agent, state.paseoPermission, viewModel, locales) {
            listOfNotNull(state.paseoPermission?.takeUnless { it.isQuestion }?.let { pending ->
                pending.toApprovalItem(currentConv?.agent ?: AgentKind.AGY, resources) { action ->
                    viewModel.answerPaseoPermission(pending, action)
                }
            })
        }
        activeControls != null && currentConv != null ->
            remember(state.activeConversationKey, activeControls.approval, currentConv.agent, viewModel, locales) {
                listOfNotNull(activeControls.approval?.toApprovalItem(currentConv.agent, resources.getString(android.R.string.cancel)) { request, choice ->
                    viewModel.answerChatApproval(activeControls.conversationId, request, choice)
                })
            }
        state.isCodexChat -> {
            val approvalMessages = if (codexApprovals.isNotEmpty()) state.messages else emptyList()
            remember(state.activeConversationKey, state.codexPending, codexApprovals, approvalMessages, context, viewModel, locales) {
                ai.antigem.ui.codex.codexApprovalItems(context, codexApprovals, approvalMessages) { request, result, feedback ->
                    currentCodexReply(request, result, feedback)
                }
            }
        }
        state.isOpenCodeChat -> remember(state.activeConversationKey, state.openCodePending, viewModel, locales) {
            ai.antigem.ui.opencode.openCodeApprovalItems(
                resources,
                state.openCodePending,
                onReply = viewModel::replyOpenCodePermission,
            )
        }
        state.isClaudeChat -> remember(state.activeConversationKey, state.claudePending, context, viewModel, locales) {
            ai.antigem.ui.claude.claudeApprovalItems(
                context,
                state.claudePending,
                onApprovePlan = viewModel::approveClaudePlan,
                onKeepPlanning = viewModel::keepClaudePlanning,
                onApproveTool = viewModel::approveClaudeToolAlways,
                onRejectTool = viewModel::rejectClaudeToolById,
            )
        }
        state.isDshChat -> {
            val dshApprovals = remember(state.dshPendingApprovals, currentConv?.id) {
                val sid = currentConv?.id
                state.dshPendingApprovals.filter { sid.isNullOrBlank() || it.sessionId.isBlank() || it.sessionId == sid }
            }
            remember(state.activeConversationKey, dshApprovals, viewModel, locales) {
                ai.antigem.ui.dsh.dshApprovalItems(
                    resources,
                    dshApprovals,
                    activePermissionPreset = viewModel.dshActivePermissionPreset(),
                    hasAutoPreset = viewModel.dshHasAutoPermissionPreset(),
                    onApproveAndEnableAuto = viewModel::approveDshAndEnableAutoPreset,
                    onRespond = viewModel::respondDshApproval,
                )
            }
        }
        else -> remember(state.activeConversationKey, pendingApprovals, context, viewModel, locales) {
            ai.antigem.ui.agents.agyApprovalItems(
                context,
                pendingApprovals,
                onApprove = { toolCall, msgId, scope -> viewModel.approveAndExecuteTerminalTool(toolCall, msgId, scope) },
                onReject = { toolCall, msgId, reason -> viewModel.rejectTerminalTool(toolCall, msgId, reason) }
            )
        }
    }
    val pendingQuestion = if (codex != null) remember(codexQuestion) { codexQuestion?.dockedQuestion() }
    else remember(state.activeConversationKey, state.messages, currentConv?.agent) {
        ai.antigem.ui.agents.findPendingQuestion(
            currentConv?.agent ?: ai.antigem.domain.model.AgentKind.AGY,
            state.messages
        )
    }
    val openCodeFormsState by viewModel.focusedOpenCodeFormsState.collectAsStateWithLifecycle()
    val openCodeSubmittingForms = if (state.isOpenCodeChat) openCodeFormsState.submittingForms else emptySet()
    val openCodeForm = if (state.isOpenCodeChat && activeControls == null && !state.isPaseoChat) {
        openCodeFormsState.activeForm?.takeIf { it.sessionId == currentConv?.id }
    } else null
    val dshQuestion = if (state.isDshChat && activeControls == null && !state.isPaseoChat) {
        val sid = currentConv?.id
        state.dshPendingQuestions.firstOrNull { sid.isNullOrBlank() || it.sessionId.isBlank() || it.sessionId == sid }
    } else null
    val nativeClaudeQuestion = remember(state.isClaudeChat, state.claudePending, state.isReadOnlyChat, approvalItems.isEmpty()) {
        if (!state.isClaudeChat || state.isReadOnlyChat || approvalItems.isNotEmpty()) null
        else state.claudePending.firstNotNullOfOrNull { pending -> pending.questionnaire()?.let { pending to it } }
    }
    val dockedQuestion = pendingQuestion?.takeIf {
        !state.isReadOnlyChat && nativeClaudeQuestion == null && paseoQuestion == null &&
            codexElicitation == null && openCodeForm == null && dshQuestion == null && approvalItems.isEmpty()
    }
    val unifiedPending by viewModel.unifiedPendingRequests.collectAsStateWithLifecycle()
    // Native view models below are presentation variants over the same Rust receipts, not a second manager.
    // Use exact request IDs: a native approval must not hide another independent Rust question.
    val presentedIds = buildSet<String> {
        when {
            state.isPaseoChat -> state.paseoPermission?.requestId?.let(::add)
            activeControls != null -> activeControls.approval?.id?.let(::add)
            state.isCodexChat -> codexPending.forEach { add(it.key) }
            state.isOpenCodeChat -> {
                state.openCodePending.forEach { add(it.id) }
                openCodeForm?.id?.let(::add)
            }
            state.isClaudeChat -> state.claudePending.forEach { add(it.requestId) }
            state.isDshChat -> {
                val sid=currentConv?.id
                state.dshPendingApprovals.filter { sid.isNullOrBlank()||it.sessionId.isBlank()||it.sessionId==sid }.forEach { add(it.eventId) }
                state.dshPendingQuestions.filter { sid.isNullOrBlank()||it.sessionId.isBlank()||it.sessionId==sid }.forEach { add(it.eventId) }
            }
            else -> pendingApprovals.forEach { add(it.toolCall.id) }
        }
        // The message-derived question can be pending without having a rendered
        // legacy panel. Only a real docked presentation suppresses its exact ID.
        dockedQuestion?.toolCall?.id?.let(::add)
    }
    val unifiedRequests = remember(state.isReadOnlyChat, presentedIds, unifiedPending, currentConv?.id) {
        val convId = currentConv?.id
        if (state.isReadOnlyChat || convId == null || unifiedPending?.first != convId) emptyList()
        else unifiedPending?.second.orEmpty().filterNot { it.requestId in presentedIds }.map(UnifiedChatRequestMapper::classify)
    }
    var unifiedSubmitting by remember(state.activeConversationKey) { mutableStateOf(emptySet<String>()) }
    LaunchedEffect(unifiedRequests) {
        unifiedSubmitting = unifiedSubmitting.intersect(unifiedRequests.map { it.requestId }.toSet())
    }
    fun submitUnified(
        req: UnifiedChatRequest,
        result: kotlinx.serialization.json.JsonElement? = null,
        error: kotlinx.serialization.json.JsonElement? = null,
    ): Boolean {
        val convId = currentConv?.id ?: return false
        if (req.requestId in unifiedSubmitting) return false
        unifiedSubmitting += req.requestId
        return viewModel.respondUnifiedChatRequest(
            conversationId = convId,
            approval = req.raw,
            result = result,
            error = error,
            onFailure = { err ->
                unifiedSubmitting -= req.requestId
                viewModel.agentUiHooks.onErrorMessage(err)
            },
        ).also { accepted ->
            if (!accepted) unifiedSubmitting -= req.requestId
        }
    }
    val genericApprovals=unifiedRequests.filterIsInstance<UnifiedChatRequest.Approval>()
    val genericRows=genericApprovals.map { req ->
        req.approval.toApprovalItem(currentConv?.agent ?: AgentKind.AGY, resources.getString(android.R.string.cancel)) { _, choiceId ->
            if(choiceId!=null) submitUnified(req,result=UnifiedChatRequestPayloads.approvalResult(choiceId))
            else submitUnified(req,error=UnifiedChatRequestPayloads.approvalCancelError())
            Unit
        }
    }
    val allApprovalItems=approvalItems+genericRows
    // keep the last requests on screen while the panel animates away
    val lastApprovalItems = remember(state.activeConversationKey) { arrayOf(emptyList<ai.antigem.ui.agents.ApprovalItem>()) }
    SideEffect { if (allApprovalItems.isNotEmpty()) lastApprovalItems[0] = allApprovalItems }
    DsExpandableContent(
        expanded = allApprovalItems.isNotEmpty()
    ) {
        val canBatch = allApprovalItems.isNotEmpty() && allApprovalItems.none { it.nativeActions != null } &&
            activeControls == null && !state.isPaseoChat && genericRows.isEmpty()
        ai.antigem.ui.agents.AgentApprovalPanel(
            items = allApprovalItems.ifEmpty { lastApprovalItems[0] },
            submissionPending = { key ->
                if (genericApprovals.any { it.requestId == key }) key in unifiedSubmitting else when {
                    activeControls != null -> null
                    state.isPaseoChat -> state.paseoPermission?.let { "${it.serverId}:${it.key}" == key && it.responding } == true
                    state.isCodexChat -> key in codexAnswering
                    state.isClaudeChat -> false
                    else -> null
                }
            },
            onAllowAll = if (approvalItems.isEmpty()&&genericApprovals.size>1&&genericRows.none { it.nativeActions!=null }) {{ genericApprovals.forEach { req -> req.approval.choices.firstOrNull { it.approvalKind=="allow_once" || it.id=="allow" }?.let { submitUnified(req,result=UnifiedChatRequestPayloads.approvalResult(it.id)) } } }} else if (!canBatch) null else if (state.isCodexChat) {
                { codexApprovals.forEach { request -> codexApprovalReply(request, allow = true)?.let { submitCodex(request, it) } } }
            } else if (state.isOpenCodeChat) {
                { state.openCodePending.forEach { viewModel.replyOpenCodePermission(it.id, "once") } }
            } else if (state.isClaudeChat) {
                { state.claudePending.filterNot { it.toolName == "ExitPlanMode" || it.toolName == "AskUserQuestion" }
                    .forEach { viewModel.approveClaudeToolAlways(it, -1) } }
            } else if (state.isDshChat) {
                {
                    val sid = currentConv?.id
                    state.dshPendingApprovals
                        .filter { sid.isNullOrBlank() || it.sessionId.isBlank() || it.sessionId == sid }
                        .forEach { viewModel.respondDshApproval(it.eventId, allow = true) }
                }
            } else {
                { viewModel.approveAllPendingTools(pendingApprovals) }
            },
            onDenyAll = if (approvalItems.isEmpty()&&genericApprovals.size>1&&genericRows.none { it.nativeActions!=null }) {{ genericApprovals.forEach { req -> req.approval.denyId?.let { submitUnified(req,result=UnifiedChatRequestPayloads.approvalResult(it)) } ?: submitUnified(req,error=UnifiedChatRequestPayloads.approvalCancelError()) } }} else if (!canBatch) null else if (state.isCodexChat) {
                { codexApprovals.forEach { request -> codexApprovalReply(request, allow = false)?.let { submitCodex(request, it) } } }
            } else if (state.isOpenCodeChat) {
                { state.openCodePending.forEach { viewModel.replyOpenCodePermission(it.id, "reject") } }
            } else if (state.isClaudeChat) {
                { state.claudePending.filterNot { it.toolName == "AskUserQuestion" }
                    .forEach { viewModel.rejectClaudeToolById(it, null) } }
            } else if (state.isDshChat) {
                {
                    val sid = currentConv?.id
                    state.dshPendingApprovals
                        .filter { sid.isNullOrBlank() || it.sessionId.isBlank() || it.sessionId == sid }
                        .forEach { viewModel.respondDshApproval(it.eventId, allow = false) }
                }
            } else {
                { viewModel.rejectAllPendingTools(pendingApprovals) }
            }
        )
    }

    SideEffect { onDockedQuestionChanged(nativeClaudeQuestion?.first?.toolUseId ?: dockedQuestion?.toolCall?.id ?:
        openCodeForm?.takeIf { allApprovalItems.isEmpty() && !state.isReadOnlyChat }
            ?.let { ai.antigem.data.agent.opencode.OpenCodeTranscript.formToolId(it.id) }) }
    DsExpandableContent(
        expanded = allApprovalItems.isEmpty() && (dockedQuestion != null || nativeClaudeQuestion != null)
    ) {
        nativeClaudeQuestion?.let { (pending, questionnaire) ->
            var claudeSubmitting by remember(pending.requestId) { mutableStateOf(false) }
            ai.antigem.ui.agents.AgentQuestionPanel(
                requestId = pending.requestId,
                questionnaire = questionnaire,
                onSubmit = { responses, _ ->
                    if (!claudeSubmitting) {
                        claudeSubmitting = true
                        viewModel.submitClaudeChoices(pending, responses)
                    }
                },
                onDismiss = {
                    if (!claudeSubmitting) {
                        claudeSubmitting = true
                        viewModel.skipClaudeChoices(pending)
                    }
                },
                submitting = claudeSubmitting,
            )
        }
        dockedQuestion?.let { q ->
            ai.antigem.ui.agents.AgentQuestionPanel(
                question = q,
                onSubmit = { responses, summary ->
                    if (codexQuestion != null) codexQuestion.questionReply(responses)?.let { submitCodex(codexQuestion, it) }
                    else viewModel.submitUserChoices(q.toolCall, q.messageId, responses, summary)
                },
                onSkip = { responses ->
                    if (codexQuestion != null) codexQuestion.questionReply(responses)?.let { submitCodex(codexQuestion, it) }
                    else viewModel.skipUserChoices(q.toolCall, q.messageId, responses)
                },
                onCancel = {
                    if (codexQuestion != null) codexQuestion.questionReply(null)?.let { submitCodex(codexQuestion, it) }
                    else viewModel.cancelUserChoices(q.toolCall, q.messageId)
                },
                submissionPending = when {
                    state.isOpenCodeChat -> currentConv?.id?.let { (it to q.toolCall.id) in openCodeSubmittingForms } == true
                    state.isCodexChat -> codexAnswering.any { ai.antigem.data.agent.codex.CodexTranscript.questionToolId(it) == q.toolCall.id }
                    state.isClaudeChat || (state.isAgyChat && activeControls == null) -> false
                    else -> null
                },
            )
        }
    }

    if (allApprovalItems.isEmpty() && !state.isReadOnlyChat) {
        openCodeForm?.let { request ->
            val form = remember(request) {
                ai.antigem.data.agent.acp.AcpElicitationForm.fromOpenCode(request.title, request.fields)
            }
            val key = ai.antigem.data.agent.opencode.OpenCodeTranscript.formToolId(request.id)
            val submitting = (request.sessionId to key) in openCodeSubmittingForms
            if (form != null) {
                NativeElicitationFormPanel(key, form, submissionPending = submitting, nativeCancelOnly = true) { action, content ->
                    viewModel.replyOpenCodeNativeForm(request, if (action == "accept") content else null)
                    true
                }
            } else {
                ai.antigem.ui.components.AgentRequestFrame(
                    title = request.title, subtitle = stringResource(R.string.agclio_chat_native_form_unsupported),
                    actions = {
                        ai.antigem.ui.designsystem.DsButton(text = stringResource(R.string.accounts_ui_cancel), enabled = !submitting,
                            onClick = { viewModel.replyOpenCodeNativeForm(request, null) })
                    }
                ) {}
            }
        }
        paseoQuestion?.let { pending ->
            val form = pending.questionForm
            if (form != null) {
                ai.antigem.ui.agents.AgentQuestionPanel(
                    requestId = "${pending.serverId}:${pending.key}",
                    questionnaire = form.questionnaire,
                    onSubmit = { responses, _ ->
                        val answers = form.questionnaire.questions.zip(responses).associate { (q, r) ->
                            q.id to (r.selectedOptionIds.orEmpty() + listOfNotNull(r.writeInResponse?.takeIf { it.isNotBlank() }))
                        }
                        viewModel.answerPaseoQuestion(pending, answers)
                    },
                    onDismiss = { viewModel.answerPaseoQuestion(pending, null) },
                    submitting = pending.responding,
                    dismissLabel = form.dismissLabel,
                )
            } else {
                ai.antigem.ui.components.AgentRequestFrame(
                    title = pending.request.optString("title").ifBlank { stringResource(R.string.agclio_chat_paseo_question_title) },
                    subtitle = stringResource(R.string.agclio_chat_native_question_unsupported),
                    actions = {
                        ai.antigem.ui.designsystem.DsButton(text = stringResource(R.string.accounts_ui_cancel), enabled = !pending.responding,
                            onClick = { viewModel.answerPaseoQuestion(pending, null) })
                    }
                ) {}
            }
        }
        codexElicitation?.let { request ->
            val form = remember(request.key, request.params) { ai.antigem.data.agent.acp.AcpElicitationForm.parse(request.params) }
            val submitting = request.key in codexAnswering
            val source = request.params["serverName"]?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }
            if (form != null) {
                NativeElicitationFormPanel(request.key, form, attribution = source, submissionPending = submitting) { action, content ->
                    codexElicitationResponse(request.params, action, content)?.let { submitCodex(request, it) } == true
                }
            } else {
                // Do not send an empty acceptance for an unsupported native request schema.
                ai.antigem.ui.components.AgentRequestFrame(
                    title = source ?: stringResource(R.string.agclio_chat_codex_mcp_request_title),
                    subtitle = stringResource(R.string.agclio_chat_codex_mcp_request_unsupported),
                    actions = {
                        ai.antigem.ui.designsystem.DsActionPair(
                            secondaryLabel = stringResource(R.string.accounts_ui_cancel), primaryLabel = stringResource(R.string.agclio_chat_approval_decline),
                            onSecondary = { codexElicitationResponse(request.params, "cancel", null)?.let { submitCodex(request, it) } },
                            onPrimary = { codexElicitationResponse(request.params, "decline", null)?.let { submitCodex(request, it) } },
                            secondaryEnabled = !submitting, primaryEnabled = !submitting,
                        )
                    }
                ) {}
            }
        }
        dshQuestion?.let { question ->
            val questionnaire = remember(question, locales) {
                ai.antigem.ui.dsh.dshQuestionToQuestionnaire(resources, question)
            }
            var dshSubmitting by remember(question.eventId) { mutableStateOf(false) }
            ai.antigem.ui.agents.AgentQuestionPanel(
                requestId = question.eventId,
                questionnaire = questionnaire,
                onSubmit = { responses, _ ->
                    if (!dshSubmitting) {
                        dshSubmitting = true
                        val answers = questionnaire.questions.zip(responses).map { (q, r) ->
                            ai.antigem.protocol.dsh.DshQuestionAnswer(
                                id = q.id,
                                selected = r.selectedOptionIds.orEmpty(),
                                custom = r.writeInResponse?.takeIf { it.isNotBlank() }
                            )
                        }
                        viewModel.answerDshQuestion(question, answers)
                    }
                },
                onDismiss = {
                    if (!dshSubmitting) {
                        dshSubmitting = true
                        viewModel.rejectDshQuestion(question)
                    }
                },
                submitting = dshSubmitting,
            )
        }

    }
    if (allApprovalItems.isEmpty() && !state.isReadOnlyChat && nativeClaudeQuestion==null && dockedQuestion==null && openCodeForm==null && dshQuestion==null && paseoQuestion==null && codexElicitation==null) {
        UnifiedChatRequestContent(
            requests = unifiedRequests,
            submittingIds = unifiedSubmitting,
            onRespondQuestion = { req, responses ->
                if (responses != null) submitUnified(req,result=UnifiedChatRequestPayloads.questionResult(req.questionnaire,responses))
                else submitUnified(req,error=UnifiedChatRequestPayloads.questionCancelError())
                Unit
            },
            onRespondElicitation = { req, action, content ->
                if(req is UnifiedChatRequest.Unsupported)submitUnified(req,error=UnifiedChatRequestPayloads.questionCancelError())
                else submitUnified(req,result=UnifiedChatRequestPayloads.elicitationResult(action,content))
            },
        )
    }
    return when {
        allApprovalItems.isNotEmpty() -> ai.antigem.domain.model.AgentRunPhase.WAITING_APPROVAL
        nativeClaudeQuestion != null || pendingQuestion?.toolCall?.questionnaire?.isBlocking == true || openCodeForm != null || (dshQuestion != null && dshQuestion.rawPayload["state"] != kotlinx.serialization.json.JsonPrimitive("continued")) || paseoQuestion != null || codexElicitation != null || unifiedRequests.any { it !is UnifiedChatRequest.Question || it.questionnaire.isBlocking } -> ai.antigem.domain.model.AgentRunPhase.WAITING_INPUT
        else -> null
    }
}
