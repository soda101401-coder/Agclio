package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.data.agent.BackgroundChatTurn
import ai.antigem.data.agent.BackgroundTurnPhase
import ai.antigem.data.agent.BackgroundTurnReceipt
import ai.antigem.data.agent.LiveBackgroundTurn
import ai.antigem.data.agent.acp.captureBackgroundTurn as captureAcpTurn
import ai.antigem.data.agent.codex.captureBackgroundTurn as captureCodexTurn
import ai.antigem.data.agent.codex.readBackgroundTurn
import ai.antigem.data.local.RustCodexRuntime
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.Conversation
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsStatusTone
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private fun Conversation.canUseBackgroundTurn(visible: Boolean): Boolean =
    visible && !isCloud && !readOnly && !paseo && !AuthPreferences.currentRemoteMode &&
        !AuthPreferences.isRemoteEndpoint() && (agent == AgentKind.CODEX || acpProvider != null)

internal fun backgroundReceiptVisible(receipt: BackgroundTurnReceipt?, dismissed: Boolean): Boolean =
    receipt != null && !dismissed

internal fun backgroundReceiptCanStop(receipt: BackgroundTurnReceipt?): Boolean =
    receipt?.phase == BackgroundTurnPhase.RETAINING

/** A failed read can invalidate an observation of ongoing work, but not a verified outcome. */
internal fun backgroundReceiptDisplayPhase(phase: BackgroundTurnPhase, readbackUnavailable: Boolean): BackgroundTurnPhase =
    if (readbackUnavailable && (phase == BackgroundTurnPhase.NATIVE_RUNNING || phase == BackgroundTurnPhase.NATIVE_WAITING))
        BackgroundTurnPhase.CHECK_STATUS else phase

internal fun backgroundRetentionOffered(turn: LiveBackgroundTurn?, receipt: BackgroundTurnReceipt?): Boolean =
    turn != null && receipt?.allowsMenuProposal(turn) != false

internal suspend fun retainOriginalBackgroundTurn(
    offered: LiveBackgroundTurn, stillFocused: () -> Boolean,
    recheck: suspend () -> LiveBackgroundTurn?, retain: suspend (LiveBackgroundTurn) -> Boolean,
): Boolean {
    if (!stillFocused()) return false
    val fresh = recheck()?.takeIf { it.fingerprint == offered.fingerprint && it.readback == offered.readback }
        ?: return false
    return stillFocused() && retain(fresh)
}

/** Resolve the action only while the shortcut panel is open. It remains bound to the original turn. */
@Composable
internal fun rememberChatBackgroundMenuAction(
    viewModel: ChatViewModel,
    conversation: Conversation?,
    modelId: String,
    visible: Boolean,
    menuOpen: Boolean,
): (() -> Unit)? {
    val context = LocalContext.current.applicationContext
    val coroutine = rememberCoroutineScope()
    val latestVisible by rememberUpdatedState(visible)
    val latestModel by rememberUpdatedState(modelId)
    val latestChat by rememberUpdatedState(conversation)
    val chat = conversation ?: return null
    if (!chat.canUseBackgroundTurn(visible) || modelId.isBlank()) return null
    var busy by remember(chat.id) { mutableStateOf(false) }
    if (!menuOpen || busy) return null
    val stored by BackgroundChatTurn.receipt.collectAsStateWithLifecycle()
    if (stored?.phase == BackgroundTurnPhase.RETAINING) return null
    val snapshot by viewModel.activeRunState.collectAsStateWithLifecycle()
    val isAcp = chat.acpProvider != null
    val generation = if (isAcp) viewModel.acpBackend.backgroundReadinessChanges.collectAsStateWithLifecycle().value
        else RustCodexRuntime.bindingRevision.collectAsStateWithLifecycle().value
    val worthChecking = snapshot.conversationId == chat.id && snapshot.isActive && (isAcp ||
        snapshot.phase !in setOf(AgentRunPhase.QUEUED, AgentRunPhase.RECONNECTING, AgentRunPhase.RETRYING))
    val nativeForeground = snapshot.foregroundActive
    var offered by remember(chat.id, chat.sessionId, chat.workspaceUri, modelId, generation,
        snapshot.startedAtMs, nativeForeground, worthChecking) { mutableStateOf<LiveBackgroundTurn?>(null) }

    suspend fun capture(): LiveBackgroundTurn? = if (isAcp) viewModel.acpBackend.captureAcpTurn(chat, modelId)
        else viewModel.codexBackend.captureCodexTurn(chat, modelId)

    fun stillFocused(): Boolean {
        val current = viewModel.currentConversation.value ?: return false
        val focused = latestChat
        return latestModel == modelId && current.canUseBackgroundTurn(latestVisible) &&
            focused?.id == chat.id && current.id == chat.id && current.agent == chat.agent &&
            current.sessionId == chat.sessionId && current.workspaceUri == chat.workspaceUri &&
            current.acpProvider == chat.acpProvider
    }

    LaunchedEffect(chat.id, chat.sessionId, chat.workspaceUri, modelId, generation,
        snapshot.startedAtMs, nativeForeground, worthChecking) {
        if (worthChecking && stillFocused()) {
            offered = try {
                capture()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
    }
    val target = offered?.takeIf { backgroundRetentionOffered(it, stored) } ?: return null
    val error = stringResource(R.string.chat_background_unavailable)
    return {
        // Scope outlives the menu's exit animation. Only this target can be retained.
        if (!busy) {
            busy = true
            coroutine.launch {
                try {
                    if (!retainOriginalBackgroundTurn(target, ::stillFocused, ::capture) {
                            BackgroundChatTurn.retain(context, chat.id, it)
                        } && stillFocused()) {
                        AppToastHelper.showToast(error, ChatToastType.ERROR)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    if (stillFocused()) AppToastHelper.showToast(error, ChatToastType.ERROR)
                } finally {
                    busy = false
                }
            }
        }
    }
}

/** Shows a lease only after the user enabled it. A normal send never creates a banner. */
@Composable
internal fun ChatBackgroundAction(
    viewModel: ChatViewModel,
    conversation: Conversation?,
    snapshot: AgentRunSnapshot,
    visible: Boolean,
) {
    val chat = conversation ?: return
    if (!chat.canUseBackgroundTurn(visible)) return

    val context = LocalContext.current.applicationContext
    val stored by BackgroundChatTurn.receipt.collectAsStateWithLifecycle()
    val receipt = stored?.takeIf { it.chat == BackgroundChatTurn.chatKey(context, chat.id) }
    var dismissed by rememberSaveable(chat.id, receipt?.leaseId, receipt?.phase) { mutableStateOf(false) }
    if (!backgroundReceiptVisible(receipt, dismissed)) return
    receipt ?: return

    val coroutine = rememberCoroutineScope()
    var checking by remember(chat.id) { mutableStateOf(false) }
    var readbackUnavailable by remember(chat.id, receipt.leaseId) { mutableStateOf(false) }
    val canCheck = chat.acpProvider == null && receipt.canReadBack()
    suspend fun checkOriginal() {
        val original = receipt
        val anchor = original.readback ?: return
        if (!canCheck || checking || viewModel.currentConversation.value?.id != chat.id) return
        checking = true
        try {
            val phase = withTimeoutOrNull(26_000L) { viewModel.codexBackend.readBackgroundTurn(chat, anchor) }
            readbackUnavailable = phase == null
            if (phase != null && viewModel.currentConversation.value?.id == chat.id) {
                BackgroundChatTurn.recordReadback(context, original, phase)
            }
        } finally {
            checking = false
        }
    }
    if (canCheck) {
        val generation by RustCodexRuntime.bindingRevision.collectAsStateWithLifecycle()
        val terminalAt = snapshot.updatedAtMs.takeIf { snapshot.conversationId == chat.id && snapshot.phase.isTerminal }
        LaunchedEffect(chat.id, receipt.leaseId, generation, terminalAt) { checkOriginal() }
    }
    val running = backgroundReceiptCanStop(receipt)
    val phase = backgroundReceiptDisplayPhase(receipt.phase, readbackUnavailable)

    val message = when {
        checking -> R.string.chat_background_checking
        running && snapshot.conversationId == chat.id && snapshot.phase.needsAttention ->
            R.string.chat_background_waiting
        running -> R.string.chat_background_active
        phase == BackgroundTurnPhase.COMPLETED -> R.string.chat_background_completed
        phase == BackgroundTurnPhase.INTERRUPTED -> R.string.chat_background_interrupted
        phase == BackgroundTurnPhase.FAILED -> R.string.chat_background_failed
        phase == BackgroundTurnPhase.NATIVE_RUNNING -> R.string.chat_background_native_running
        phase == BackgroundTurnPhase.NATIVE_WAITING -> R.string.chat_background_native_waiting
        phase == BackgroundTurnPhase.STOP_UNCONFIRMED -> R.string.chat_background_stop_unknown
        phase == BackgroundTurnPhase.STOP_REQUESTED -> R.string.chat_background_stopping
        phase == BackgroundTurnPhase.REVOKED -> R.string.chat_background_revoked
        phase == BackgroundTurnPhase.CHECK_STATUS && chat.acpProvider != null -> R.string.chat_background_acp_check
        phase == BackgroundTurnPhase.CHECK_STATUS && (!canCheck || readbackUnavailable) -> R.string.chat_background_check_unavailable
        phase == BackgroundTurnPhase.CHECK_STATUS -> R.string.chat_background_check
        phase == BackgroundTurnPhase.WINDOW_ELAPSED -> R.string.chat_background_expired
        else -> R.string.chat_background_ended
    }
    DsHintBanner(
        text = stringResource(message, BackgroundChatTurn.MAX_RETENTION_MINUTES),
        tone = if (phase == BackgroundTurnPhase.CHECK_STATUS) DsStatusTone.WARNING else DsStatusTone.NEUTRAL,
        modifier = Modifier.padding(horizontal = AgclioDesign.spacing.md),
        actionLabel = when {
            running -> stringResource(R.string.chat_background_stop)
            checking || receipt.phase == BackgroundTurnPhase.STOP_REQUESTED -> null
            canCheck && !readbackUnavailable -> stringResource(R.string.chat_background_check_action)
            else -> stringResource(R.string.accounts_ui_close)
        },
        onAction = {
            if (running) BackgroundChatTurn.stop(context, receipt)
            else if (!checking && receipt.phase != BackgroundTurnPhase.STOP_REQUESTED) {
                if (canCheck && !readbackUnavailable) coroutine.launch { checkOriginal() }
                else dismissed = true
            }
        }
    )
}
