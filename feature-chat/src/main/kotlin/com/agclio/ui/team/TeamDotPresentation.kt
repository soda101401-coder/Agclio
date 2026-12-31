package com.agclio.ui.team

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.sp

@Composable
internal fun TeamDotScreen(
    controller: TeamDotController,
    onBackToChat: () -> Unit,
    onStartVoiceCall: (() -> Unit)?,
    onOpenVideoStudio: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    isBrowserSurfaceVisible: Boolean = true,
    dictation: com.agclio.ui.chat.DotDictationBinding? = null,
) {
    TeamDotConversation(controller, onBackToChat, onStartVoiceCall, onOpenVideoStudio, modifier, isBrowserSurfaceVisible, dictation)
}

@Composable
internal fun teamDotMessageTextStyle(): TextStyle =
    MaterialTheme.typography.bodyLarge.copy(lineHeight = 24.sp)
