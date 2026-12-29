package com.agclio.ui.chat


import com.agclio.core.voice.VoiceSessionPhase
import com.agclio.domain.model.AgentKind
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.foundation.layout.BoxScope

@Composable
internal fun ChatBtwSideQuestionOverlayHost(
    viewModel: ChatViewModel,
    currentConvId: String?,
    visibleBase: Boolean,
    modifier: Modifier = Modifier,
) {
    val activeSideQuestion by viewModel.focusedSideQuestion.collectAsStateWithLifecycle()
    ChatBtwSideQuestionCard(
        sideQuestion = activeSideQuestion,
        visible = visibleBase && activeSideQuestion?.parentConversationId == currentConvId,
        onDismiss = viewModel::dismissSideQuestion,
        modifier = modifier,
    )
}

@Composable
private fun ChatVoiceOverlayBridge(
    voice: ChatVoiceBinding,
    teamDotController: com.agclio.ui.team.TeamDotController,
    isTeamDotPage: Boolean,
    fallbackAgent: AgentKind,
    onOpenVoiceSettings: () -> Unit,
) {
    val teamDotState = if (isTeamDotPage) teamDotController.uiState.collectAsStateWithLifecycle().value else null
    val previewingVoice by voice.controller.previewingAgyVoice.collectAsStateWithLifecycle()
    ChatVoiceOverlayHost(
        visible = voice.session.phase != VoiceSessionPhase.IDLE && !voice.minimized,
        state = voice.session,
        onToggleMute = voice.controller::toggleMute,
        onInterrupt = voice.controller::interrupt,
        onSubmit = voice.controller::submitTranscript,
        onEnd = voice.controller::stop,
        onRetry = voice.startSession,
        activeVoiceName = voice.activeVoiceName,
        availableVoices = voice.availableVoices,
        captionsVisible = voice.captionsVisible,
        onSelectVoice = voice.selectVoice,
        previewingVoice = previewingVoice,
        onPreviewVoice = if (voice.session.engine == com.agclio.core.voice.VoiceModeEngine.AGY_NATIVE) {
            { name -> voice.controller.previewAgyVoice(name) { message ->
                com.agclio.ui.components.AppToastHelper.showToast(message, com.agclio.ui.components.ChatToastType.ERROR)
            } }
        } else null,
        onStopVoicePreview = voice.controller::stopVoicePreview,
        onToggleCaptions = voice.toggleCaptions,
        onToggleDiscussOnly = voice.toggleDiscussOnly,
        onMinimize = { voice.setMinimized(true) },
        onOpenVoiceSettings = onOpenVoiceSettings,
        activeAgent = teamDotState?.coordinatorAgent ?: fallbackAgent,
        callTitle = teamDotState?.coordinatorDisplayName?.ifBlank { "Dot" },
        onSendTextInCall = voice.controller::submitTextTurn,
    )
}

@Composable
internal fun BoxScope.ChatScreenVoiceHost(
    voice: ChatVoiceBinding,
    teamDotController: com.agclio.ui.team.TeamDotController,
    isTeamDotPage: Boolean,
    fallbackAgent: AgentKind,
    onOpenVoiceSettings: () -> Unit,
) {
    ChatVoiceOverlayBridge(voice, teamDotController, isTeamDotPage, fallbackAgent, onOpenVoiceSettings)

    VoiceModelSetupGuideDialog(
        visible = voice.needsVoiceModelSetup,
        reason = voice.voiceModelSetupReason,
        onOpenVoiceSettings = {
            voice.dismissVoiceModelGuide()
            onOpenVoiceSettings()
        },
        onDismiss = voice.dismissVoiceModelGuide
    )

    if (voice.session.phase != VoiceSessionPhase.IDLE && voice.minimized) {
        MinimizedVoiceBar(
            state = voice.session,
            activeVoiceName = voice.activeVoiceName,
            onExpand = { voice.setMinimized(false) },
            onToggleMute = voice.controller::toggleMute,
            onEnd = voice.controller::stop,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(top = 64.dp, start = 16.dp, end = 16.dp)
                .zIndex(29f)
        )
    }
}
