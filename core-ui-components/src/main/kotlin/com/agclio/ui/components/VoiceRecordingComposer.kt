package com.agclio.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.agclio.core.resources.R
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsActivityIndicator
import com.agclio.ui.designsystem.DsCircleIconButton
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.dsHighContrastFill
import com.agclio.ui.designsystem.dsOnHighContrastFill
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.delay
import kotlin.math.sqrt

/** A view of the existing recorder, never a second recorder or a timer-based fake amplitude. */
class VoiceRecordingControls(
    val amplitude: StateFlow<Float>,
    val finishing: Boolean,
    val cancel: () -> Unit,
    val stop: () -> Unit,
    val stopAndSend: (() -> Unit) -> Unit,
)

@Composable
fun VoiceRecordingWaveform(amplitude: StateFlow<Float>, modifier: Modifier = Modifier) {
    VoiceRecordingWaveform(amplitude = { amplitude.value }, modifier = modifier)
}

/** A separate recording business (e.g. video voiceover) can share only the visual meter. */
@Composable
fun VoiceRecordingWaveform(amplitude: () -> Float, modifier: Modifier = Modifier) {
    val latestAmplitude by rememberUpdatedState(amplitude)
    val bars = remember { mutableStateOf(List(33) { 0f }) }
    LaunchedEffect(Unit) {
        while (true) {
            val sample = latestAmplitude().takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
            bars.value = bars.value.drop(1) + sqrt(sample)
            delay(72)
        }
    }
    val ink = MaterialTheme.colorScheme.onSurface
    Canvas(modifier.height(36.dp)) {
        val values = bars.value // draw-phase read; microphone samples do not recompose the composer.
        val step = size.width / values.size
        val width = minOf(3.dp.toPx(), step * .58f)
        for ((index, level) in values.withIndex()) {
            val h = 3.dp.toPx() + level * 29.dp.toPx()
            drawRoundRect(
                color = ink,
                topLeft = Offset(step * (index + .5f) - width / 2, (size.height - h) / 2),
                size = Size(width, h),
                cornerRadius = CornerRadius(width / 2),
            )
        }
    }
}

@Composable
fun VoiceRecordingComposer(
    controls: VoiceRecordingControls,
    onSend: () -> Unit,
    modifier: Modifier = Modifier,
    canSend: Boolean = true,
    sendVisualSize: Dp = AgclioDesign.sizes.touchTarget,
    sendIconSize: Dp = 28.dp,
) {
    val latestSend by rememberUpdatedState(onSend)
    Row(
        modifier = modifier.fillMaxWidth().height(AgclioDesign.sizes.touchTarget),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        DsCircleIconButton(
            icon = DsRoundedIcons.Close,
            contentDescription = stringResource(R.string.voice_settings_model_cancel),
            onClick = controls.cancel,
            size = AgclioDesign.sizes.touchTarget,
            iconSize = 28.dp,
            containerColor = Color.Transparent, // ui-native: inline recording action
        )
        if (controls.finishing) {
            androidx.compose.foundation.layout.Box(
                modifier = Modifier.weight(1f).height(36.dp),
                contentAlignment = Alignment.Center,
            ) { DsActivityIndicator() }
            Spacer(Modifier.size(AgclioDesign.sizes.touchTarget))
            Spacer(Modifier.size(AgclioDesign.sizes.touchTarget))
        } else {
            VoiceRecordingWaveform(controls.amplitude, Modifier.weight(1f))
            DsCircleIconButton(
                icon = DsRoundedIcons.Stop,
                contentDescription = stringResource(R.string.voice_dictation_stop),
                onClick = controls.stop,
                size = AgclioDesign.sizes.touchTarget,
                iconSize = 28.dp,
                containerColor = Color.Transparent, // ui-native: inline recording action
            )
            if (canSend) DsCircleIconButton(
                icon = DsRoundedIcons.Send,
                contentDescription = stringResource(R.string.chat_input_bar_send),
                onClick = { controls.stopAndSend { latestSend() } },
                size = AgclioDesign.sizes.touchTarget,
                visualSize = sendVisualSize,
                iconSize = sendIconSize,
                containerColor = dsHighContrastFill(),
                contentColor = dsOnHighContrastFill(),
            ) else Spacer(Modifier.size(AgclioDesign.sizes.touchTarget))
        }
    }
}
