package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.data.agent.AgentControlMutation
import ai.antigem.data.agent.AgentControlTransition
import ai.antigem.data.agent.AgentControlWriteState
import ai.antigem.data.agent.AgentChatControls
import ai.antigem.data.agent.AgentConnection
import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentControlCategory
import ai.antigem.data.agent.AgentControlType
import ai.antigem.data.agent.AgentControlPlacement
import ai.antigem.data.agent.claude.ClaudeStatus
import ai.antigem.data.agent.codex.CodexState
import ai.antigem.data.agent.opencode.OpenCodeState
import ai.antigem.ui.components.AgentControlText
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.agyReasoningVariants
import ai.antigem.data.session.AuthPhase
import ai.antigem.data.session.ProviderId
import android.content.Context

/**
 * Single presentation-side resolver for composer availability and control-group projection.
 *
 * Strictly preserves backend authority: never invents, mutates, or overrides native
 * `selectedId`, `confirmedWrite`, or pending confirmation state.
 */
/** Exact provider and conversation, independent of the display route. */
internal data class ComposerControlRoute(val provider: ProviderId, val conversationId: String)
internal fun selectUnifiedComposerControls(route: ComposerControlRoute?, catalogs: Map<ProviderId, AgentChatControls?>): AgentChatControls? =
    route?.let { owner ->
        catalogs[owner.provider]?.takeIf { controls ->
            controls.conversationId == owner.conversationId && (
                controls.options.any { option -> option.isChatControl } ||
                    controls.commands.isNotEmpty() ||
                    controls.canSteer ||
                    controls.canQueue ||
                    controls.queuedCount > 0 ||
                    controls.approval != null
                )
        }
    }

internal data class ComposerAvailability(
    val isOnline: Boolean,
    val isAuth: Boolean,
    val controlsReady: Boolean,
    val offlineMessageRes: Int? = null,
    val offlineMessageOverride: String? = null,
) {
    fun offlineMessage(context: Context): String =
        offlineMessageOverride ?: context.getString(offlineMessageRes ?: R.string.chat_screen_server_is_offline_start_the_server_to)
}

internal val CodexState.isComposerOnline: Boolean
    get() = this != CodexState.OFFLINE &&
        this != CodexState.NOT_INSTALLED &&
        this != CodexState.DISABLED &&
        this != CodexState.OUTDATED

internal fun resolveComposerAvailability(
    state: ChatComposerUiState,
    activeControls: AgentChatControls?,
    hasBackendControls: Boolean,
): ComposerAvailability {
    val codexState = state.codexState
    val openCodeState = state.openCodeState
    val claudeState = state.claudeState
    val claudeChatState = state.claudeChatState
    val systemState = state.systemConnectionState
    val preflight = state.rustPreflightProvider
    // Preflight is inventory, not the authentication result of the focused native owner.
    val authBlock = state.rustAuthStatus.authBlock()
    val rustSignedIn = state.rustAuthStatus?.phase == AuthPhase.SIGNED_IN
    val rustBinaryMissing = preflight?.binaryInstalled == false
    val rustBinaryInstalled = preflight?.binaryInstalled == true
    // Preflight binaryInstalled is informational only; never lock isOnline, canWake, or controlsReady.
    val agyMissing = state.agyNotInstalled
    val isOnline = when {
        hasBackendControls -> activeControls?.connection == AgentConnection.READY
        rustSignedIn && !agyMissing -> true
        state.isCodexChat -> codexState.isComposerOnline
        state.isOpenCodeChat -> !openCodeState.isBlocking
        state.isClaudeChat -> !claudeState.isBlocking
        state.isDshChat -> state.dshConnected
        else -> systemState.canSend
    }
    val canWake = state.canWakeLocalCli && !state.isReadOnlyChat && !state.isActivelyRunning &&
        !state.serverRestarting && authBlock == null &&
        (!hasBackendControls || activeControls?.approval == null)
    val isAuth = when {
        state.currentConv?.acpProvider != null || state.isOpenCodeChat -> true
        authBlock != null || (state.isDshChat && state.dshAccountState.signingIn) -> false
        rustSignedIn -> true
        hasBackendControls -> true
        state.isCodexChat -> codexState != CodexState.SIGNED_OUT
        state.isClaudeChat -> claudeChatState != ClaudeStatus.SIGNED_OUT && claudeChatState != ClaudeStatus.SIGNING_IN
        // Unknown means the backend can check at admission. Only an actual
        // native sign-out blocks the first attempt; disconnected is not signed out.
        state.isDshChat -> state.dshAccountState.phase != ai.antigem.data.agent.dsh.DshAccountManager.Phase.SIGNED_OUT
        else -> systemState.status != ai.antigem.data.remote.SystemStatus.UNAUTHENTICATED
    }
    val controlsReady = !state.serverRestarting && isAuth && when {
        hasBackendControls -> activeControls?.connection == AgentConnection.READY || canWake
        rustSignedIn && !agyMissing -> true
        state.isClaudeChat -> (claudeChatState == ClaudeStatus.READY && isAuth) || (canWake && isAuth)
        state.isCodexChat -> (codexState.isComposerOnline || canWake) && isAuth
        state.isOpenCodeChat -> !openCodeState.isBlocking || canWake
        state.isDshChat -> (state.dshConnected && isAuth) || (canWake && isAuth)
        else -> !agyMissing && ((systemState.canSend && isAuth) || (canWake && isAuth))
    }
    val offlineOverride = state.setupEntry?.takeUnless { isAuth && it.isSignedOut && !it.needsInstall }
        ?.let { it.detail ?: it.label }
    val isRemoteEndpoint = ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint()
    val offlineRes = when {
        hasBackendControls -> R.string.composer_agent_not_connected
        state.isDshChat -> when (state.dshRuntimeStatus.phase) {
            ai.antigem.data.local.DshLocalRuntime.Phase.INSTALLING -> R.string.agclio_settings_dsh_installing
            ai.antigem.data.local.DshLocalRuntime.Phase.STARTING -> R.string.agclio_settings_dsh_starting
            else -> R.string.agclio_settings_not_connected
        }
        state.isCodexChat -> resolveCliOfflineMessage(
            rustBinaryMissing = rustBinaryMissing,
            rustBinaryInstalled = rustBinaryInstalled,
            isRemoteEndpoint = isRemoteEndpoint,
            legacyNotInstalled = codexState == CodexState.NOT_INSTALLED,
            needsRestart = codexState == CodexState.DISABLED || codexState == CodexState.OUTDATED,
            notInstalledRes = R.string.chat_screen_codex_is_not_installed_on_the_server,
            restartRes = R.string.chat_screen_restart_the_server_to_use_codex,
            offlineRes = R.string.chat_screen_the_server_is_offline_start_it_to,
        )
        state.isOpenCodeChat -> resolveCliOfflineMessage(
            rustBinaryMissing = rustBinaryMissing,
            rustBinaryInstalled = rustBinaryInstalled,
            isRemoteEndpoint = isRemoteEndpoint,
            legacyNotInstalled = openCodeState == OpenCodeState.NOT_INSTALLED,
            needsRestart = openCodeState == OpenCodeState.DISABLED || openCodeState == OpenCodeState.OUTDATED,
            notInstalledRes = R.string.chat_screen_opencode_is_not_installed_on_the_server,
            restartRes = R.string.chat_screen_restart_the_server_to_use_opencode,
            offlineRes = R.string.chat_screen_the_server_is_offline_start_it_to,
        )
        state.isClaudeChat -> resolveCliOfflineMessage(
            rustBinaryMissing = rustBinaryMissing,
            rustBinaryInstalled = rustBinaryInstalled,
            isRemoteEndpoint = isRemoteEndpoint,
            legacyNotInstalled = claudeState == ClaudeStatus.NOT_INSTALLED,
            needsRestart = claudeState == ClaudeStatus.BRIDGE_OUTDATED,
            notInstalledRes = R.string.chat_screen_claude_code_is_not_installed_set_it,
            restartRes = R.string.chat_screen_restart_the_local_server_to_use_claude,
            offlineRes = R.string.chat_screen_the_local_server_is_offline_start_it,
        )
        agyMissing -> R.string.upgrade_201_chat_antigravity_not_installed
        !isRemoteEndpoint -> R.string.composer_agent_not_connected
        else -> R.string.chat_screen_server_is_offline_start_the_server_to
    }
    return ComposerAvailability(
        isOnline = isOnline || canWake,
        isAuth = isAuth,
        controlsReady = controlsReady,
        offlineMessageRes = offlineRes,
        offlineMessageOverride = offlineOverride,
    )
}

internal fun resolveCliOfflineMessage(
    rustBinaryMissing: Boolean,
    rustBinaryInstalled: Boolean,
    isRemoteEndpoint: Boolean,
    legacyNotInstalled: Boolean,
    needsRestart: Boolean,
    notInstalledRes: Int,
    restartRes: Int,
    offlineRes: Int,
): Int = when {
    rustBinaryMissing || (!rustBinaryInstalled && legacyNotInstalled) -> notInstalledRes
    !isRemoteEndpoint -> R.string.composer_agent_not_connected
    needsRestart -> restartRes
    else -> offlineRes
}

internal fun cardCategoryOrder(category: AgentControlCategory): Int = when (category) {
    AgentControlCategory.MODE -> 0
    AgentControlCategory.REASONING -> 1
    AgentControlCategory.PERMISSION -> 2
    AgentControlCategory.SPEED -> 3
    AgentControlCategory.REVIEW -> 4
    AgentControlCategory.MODEL_CONFIG -> 5
    AgentControlCategory.MODEL -> 6
    AgentControlCategory.OTHER -> 7
}

private const val MAX_QUICK_SLIDER_CHOICES = 6

private val QUICK_PRIMARY_CATEGORIES = setOf(
    AgentControlCategory.MODE,
    AgentControlCategory.REASONING,
    AgentControlCategory.PERMISSION,
)

private val QUICK_RUNTIME_CONTROL_IDS = setOf(
    "execution-mode",
    "busy-delivery-mode",
)

private val QUICK_DISTINCT_MODE_IDS = setOf(
    "agentpreset",
    "agent_preset",
)

private val SECONDARY_PERMISSION_IDS = setOf(
    "sandbox",
    "sandboxmode",
    "sandbox_mode",
    "fileaccesspolicy",
    "file_access_policy",
    "artifactreviewmode",
    "artifact_review_mode",
)

private fun isSecondaryPermissionControl(group: ComposerOptionGroup): Boolean =
    group.category == AgentControlCategory.PERMISSION &&
        group.id.trim().lowercase() in SECONDARY_PERMISSION_IDS

private fun isEligibleForQuickCard(group: ComposerOptionGroup): Boolean {
    if (group.advanced) return false
    if (group.options.isEmpty() && group.type != AgentControlType.READ_ONLY) return false
    if (group.id in QUICK_RUNTIME_CONTROL_IDS) return true
    if (group.category !in QUICK_PRIMARY_CATEGORIES) return false
    if (isSecondaryPermissionControl(group)) return false
    if (group.category != AgentControlCategory.REASONING && group.options.size > MAX_QUICK_SLIDER_CHOICES) return false
    return true
}

internal fun projectQuickComposerControlGroups(groups: List<ComposerOptionGroup>): List<ComposerOptionGroup> {
    val seenAxes = mutableSetOf<AgentControlCategory>()
    return groups
        .filter(::isEligibleForQuickCard)
        .sortedBy { cardCategoryOrder(it.category) }
        .filter { group ->
            group.category == AgentControlCategory.REASONING ||
                group.id in QUICK_RUNTIME_CONTROL_IDS ||
                group.id.trim().lowercase() in QUICK_DISTINCT_MODE_IDS ||
                seenAxes.add(group.category)
        }
}

internal fun projectMoreComposerControlGroups(groups: List<ComposerOptionGroup>): List<ComposerOptionGroup> {
    val quickIds = projectQuickComposerControlGroups(groups).mapTo(mutableSetOf()) { it.id }
    return groups
        .filter { (it.options.isNotEmpty() || it.type == AgentControlType.READ_ONLY) && it.id !in quickIds }
        .sortedBy { cardCategoryOrder(it.category) }
}

internal data class ComposerControlOption(
    val id: String,
    val label: String,
    val selected: Boolean,
    val requested: Boolean = false,
    val confirmedWrite: Boolean = false,
    val confirming: Boolean = false,
    val prepared: Boolean = false,
    val description: String = "",
    val onSelect: () -> Unit = {},
)

internal data class ComposerBalanceUi(
    val totalText: String?,
    val topUpUrl: String? = null,
    val usageUrl: String? = null,
    val isLow: Boolean = false,
)

internal data class ComposerOptionGroup(
    val category: AgentControlCategory,
    val title: String,
    val options: List<ComposerControlOption>,
    val advanced: Boolean,
    val id: String = title,
    val type: AgentControlType = AgentControlType.SELECT,
    val sessionKey: String? = null,
    val transition: AgentControlTransition? = null,
    val unmatchedSelection: Boolean = false,
) {
    val acp: Boolean get() = sessionKey != null
}

/**
 * Projects raw backend [AgentControl]s into [ComposerOptionGroup]s using one shared rule
 * across both routed (ACP) and native-options (AGY Hub/Codex/Claude/OpenCode) paths.
 */
private fun composerControlOrder(category: AgentControlCategory): Int = when (category) {
    AgentControlCategory.MODE -> 0
    AgentControlCategory.SPEED -> 1
    AgentControlCategory.MODEL -> 2
    AgentControlCategory.REASONING -> 3
    AgentControlCategory.PERMISSION -> 4
    AgentControlCategory.REVIEW -> 5
    AgentControlCategory.MODEL_CONFIG -> 6
    AgentControlCategory.OTHER -> 7
}

private fun AgentControl.withModelTiers(): AgentControl {
    if (semantic != AgentControlCategory.MODEL) return this
    val modelId = selectedId ?: return this
    val tiers = agyReasoningVariants(choices.mapNotNull { it.modelVariant }, modelId)
    if (tiers.isEmpty()) return this
    return copy(
        category = "thought_level", label = "Reasoning", placement = AgentControlPlacement.QUICK,
        choices = tiers.map { tier ->
            choices.first { it.id == tier.model.id }.copy(label = tier.tierLabel, groupLabel = null)
        },
    )
}

internal fun projectComposerControlGroups(
    controls: List<AgentControl>,
    localize: (AgentControl) -> AgentControl,
    acpSessionKey: String? = null,
    pendingOf: (AgentControl) -> AgentControlMutation? = { null },
    onSelect: (AgentControl, String) -> Unit,
): List<ComposerOptionGroup> = controls.filter { it.isChatControl }
    .sortedBy { composerControlOrder(it.semantic) }
    .map { raw ->
    // A tier can be a native model selection. Keep the original control for binding and writes.
    val display = localize(raw.withModelTiers())
    val pending = pendingOf(raw)
    val transition = pending?.transition?.takeUnless { it.state == AgentControlWriteState.Accepted } ?: raw.transition
    ComposerOptionGroup(
        category = display.semantic,
        sessionKey = acpSessionKey,
        title = display.label,
        options = display.composerChoices(transition?.targetId, pending?.inFlight?.choiceId).map { choice ->
            val requestState = transition?.takeIf { it.targetId == choice.id }?.state
            ComposerControlOption(
                id = choice.id,
                label = choice.displayLabel,
                selected = choice.id == raw.selectedId,
                requested = requestState != null,
                confirmedWrite = raw.confirmedWrite,
                confirming = requestState == AgentControlWriteState.AwaitingNative,
                prepared = requestState == AgentControlWriteState.PreparedForNextTurn,
                description = choice.description.ifBlank { display.description },
                onSelect = { onSelect(raw, choice.id) },
            )
        },
        advanced = display.placement == AgentControlPlacement.MORE,
        id = raw.id,
        type = raw.type,
        transition = transition,
        unmatchedSelection = raw.selectedId != null && raw.choices.none { it.id == raw.selectedId },
    )
}

internal fun projectComposerControlGroups(
    context: Context,
    controls: List<AgentControl>,
    pendingOf: (AgentControl) -> AgentControlMutation? = { null },
    onSelect: (AgentControl, String) -> Unit,
): List<ComposerOptionGroup> = projectComposerControlGroups(
    controls = controls,
    localize = { AgentControlText.localize(context, it) },
    pendingOf = pendingOf,
    onSelect = onSelect,
)

internal data class AcpSessionSettingsTarget(
    val conversationId: String,
    val providerId: String,
    val sessionId: String,
) {
    fun matches(conversationId: String?, providerId: String?, sessionId: String?): Boolean =
        this.conversationId == conversationId && this.providerId == providerId && this.sessionId == sessionId
}

internal fun resolveAcpSessionSettingsTarget(
    conversation: Conversation?,
    controls: AgentChatControls?,
    advancedOnly: Boolean = false,
): AcpSessionSettingsTarget? {
    val chat = conversation?.takeUnless { it.readOnly } ?: return null
    val provider = chat.acpProvider ?: return null
    val session = chat.sessionId.takeIf(String::isNotBlank) ?: return null
    val live = controls?.takeIf { it.conversationId == chat.id && it.connection == AgentConnection.READY }
        ?: return null
    if (live.options.none {
            it.isChatControl && (!advancedOnly || it.placement == AgentControlPlacement.MORE)
        }
    ) return null
    return AcpSessionSettingsTarget(chat.id, provider, session)
}

internal fun List<ComposerOptionGroup>.acpSessionGroups(): List<ComposerOptionGroup> =
    filter { it.acp && it.options.isNotEmpty() }
