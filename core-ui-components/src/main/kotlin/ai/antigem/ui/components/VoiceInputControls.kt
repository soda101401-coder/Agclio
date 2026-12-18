package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.ThemeTokens
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.designsystem.DsRoundedIcons
import androidx.compose.animation.animateColorAsState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

/** Relinquish Media3 ownership, including any pending fallback, before activating voice. */
fun pauseChatMediaForVoice() {
    ActiveAudio.pauseCurrent()
    ActiveVideo.pauseCurrent()
}

@Composable
internal fun VoiceInputControl(
    recording: Boolean,
    fill: Color,
    accent: Color,
    onClick: () -> Unit
) {
    val reducedMotion = AgclioDesign.reducedMotion
    val containerColor by animateColorAsState(
        targetValue = if (recording) accent else fill,
        animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion),
        label = "voice_input_bg"
    )
    val contentColor by animateColorAsState(
        targetValue = if (recording) ThemeTokens.on(accent) else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f),
        animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion),
        label = "voice_input_fg"
    )
    DsCircleIconButton(
        icon = if (recording) DsRoundedIcons.Stop else DsRoundedIcons.Mic,
        contentDescription = stringResource(if (recording) R.string.voice_dictation_stop else R.string.voice_dictation_start),
        onClick = onClick,
        size = AgclioDesign.sizes.composerActionButton,
        iconSize = 18.dp,
        containerColor = containerColor,
        contentColor = contentColor,
        shadowElevation = 0.dp,
        border = null
    )
}
