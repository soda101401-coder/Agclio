package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.data.agent.BackgroundChatTurn
import ai.antigem.data.agent.BackgroundTurnPhase
import ai.antigem.data.agent.acp.captureBackgroundTurn as captureAcpTurn
import ai.antigem.data.agent.codex.captureBackgroundTurn as captureCodexTurn
import ai.antigem.data.agent.codex.readBackgroundTurn
import ai.antigem.data.local.RustCodexRuntime
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunSnapshot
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** One entry in the shared composer. Retains an existing turn, never sends or repeats a prompt. */
@Composable
internal fun ChatBackgroundAction(
    viewModel: ChatViewModel,
    conversation: Conversation?,
    snapshot: AgentRunSnapshot,
    modelId: String,
    visible: Boolean,
) {
    val chat = conversation ?: return
    if (!visible || chat.isCloud || chat.readOnly || chat.paseo ||
        AuthPreferences.currentRemoteMode || AuthPreferences.isRemoteEndpoint()) return
    if (chat.agent != AgentKind.CODEX && chat.acpProvider == null) return

    val context = LocalContext.current.applicationContext
    val stored by BackgroundChatTurn.receipt.collectAsStateWithLifecycle()
    val receipt = stored?.takeIf { it.chat == BackgroundChatTurn.chatKey(context, chat.id) }
    val coroutine = rememberCoroutineScope()
    var busy by remember(chat.id) { mutableStateOf(false) }
    var checking by remember(chat.id) { mutableStateOf(false) }
    var readbackUnavailable by remember(chat.id, receipt?.leaseId) { mutableStateOf(false) }
    val canCheck = chat.acpProvider == null && receipt?.canReadBack() == true
    suspend fun checkOriginal() {
        val original = receipt ?: return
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
        LaunchedEffect(chat.id, receipt?.leaseId, generation, terminalAt) { checkOriginal() }
    }
    val active = snapshot.conversationId == chat.id && snapshot.isActive
    val running = receipt?.phase == BackgroundTurnPhase.RETAINING
    val canRetain = active && modelId.isNotBlank() && !running && !busy &&
        stored?.phase != BackgroundTurnPhase.RETAINING
    if (!running && !canRetain && receipt == null && !busy) return

    val message = when {
        checking -> R.string.chat_background_checking
        running && snapshot.conversationId == chat.id && snapshot.phase.needsAttention ->
            R.string.chat_background_waiting
        running -> R.string.chat_background_active
        receipt?.phase == BackgroundTurnPhase.COMPLETED -> R.string.chat_background_completed
        receipt?.phase == BackgroundTurnPhase.INTERRUPTED -> R.string.chat_background_interrupted
        receipt?.phase == BackgroundTurnPhase.FAILED -> R.string.chat_background_failed
        receipt?.phase == BackgroundTurnPhase.NATIVE_RUNNING -> R.string.chat_background_native_running
        receipt?.phase == BackgroundTurnPhase.NATIVE_WAITING -> R.string.chat_background_native_waiting
        receipt?.phase == BackgroundTurnPhase.STOP_UNCONFIRMED -> R.string.chat_background_stop_unknown
        receipt?.phase == BackgroundTurnPhase.STOP_REQUESTED -> R.string.chat_background_stopping
        receipt?.phase == BackgroundTurnPhase.REVOKED -> R.string.chat_background_revoked
        receipt?.phase == BackgroundTurnPhase.CHECK_STATUS && chat.acpProvider != null -> R.string.chat_background_acp_check
        receipt?.phase == BackgroundTurnPhase.CHECK_STATUS && (!canCheck || readbackUnavailable) -> R.string.chat_background_check_unavailable
        receipt?.phase == BackgroundTurnPhase.CHECK_STATUS -> R.string.chat_background_check
        receipt?.phase == BackgroundTurnPhase.WINDOW_ELAPSED -> R.string.chat_background_expired
        receipt?.phase == BackgroundTurnPhase.ENDED && !active -> R.string.chat_background_ended
        else -> R.string.chat_background_available
    }
    val error = stringResource(R.string.chat_background_unavailable)
    DsHintBanner(
        text = stringResource(message, BackgroundChatTurn.WINDOW_MINUTES),
        tone = if (receipt?.phase == BackgroundTurnPhase.CHECK_STATUS) DsStatusTone.WARNING else DsStatusTone.NEUTRAL,
        modifier = Modifier.padding(horizontal = AgclioDesign.spacing.md),
        actionLabel = when {
            running -> stringResource(R.string.chat_background_stop)
            canRetain && !checking -> stringResource(R.string.chat_background_start)
            canCheck && !checking -> stringResource(R.string.chat_background_check_action)
            else -> null
        },
        onAction = {
            if (running) BackgroundChatTurn.stop(context, checkNotNull(receipt))
            else if (canRetain && !busy && !checking && viewModel.currentConversation.value?.id == chat.id) {
                busy = true
                coroutine.launch {
                    try {
                        val turn = if (chat.acpProvider != null) viewModel.acpBackend.captureAcpTurn(chat, modelId)
                        else viewModel.codexBackend.captureCodexTurn(chat, modelId)
                        if (turn == null || viewModel.currentConversation.value?.id != chat.id ||
                            !BackgroundChatTurn.retain(context, chat.id, turn)) {
                            AppToastHelper.showToast(error, ChatToastType.ERROR)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        AppToastHelper.showToast(error, ChatToastType.ERROR)
                    } finally {
                        busy = false
                    }
                }
            } else if (canCheck && !checking) coroutine.launch { checkOriginal() }
        }
    )
}
